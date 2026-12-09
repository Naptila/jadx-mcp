"""Async-safe session capacity, crash tombstones, and filesystem path reservations."""

from __future__ import annotations

from collections import OrderedDict
from collections.abc import Sequence
import os
import re
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Literal

import anyio
from anyio.abc import Process


_MAX_TERMINATED_RECORDS = 64
_AUTOSAVE_SUFFIX_RE = re.compile(
    r"(?:\.(?:jadx-autosave|checkpoint)-[0-9a-f]{6,32})+$",
    re.IGNORECASE,
)


def clean_autosave_stem(input_path: Path) -> str:
    """Strip stacked autosave/checkpoint suffixes when deriving a new default .jadx stem."""
    stem = _AUTOSAVE_SUFFIX_RE.sub("", input_path.stem)
    while stem.lower().endswith(".jadx") and len(stem) > 5:
        stem = _AUTOSAVE_SUFFIX_RE.sub("", stem[:-5])
    return stem or input_path.stem


class SessionCapacityError(RuntimeError):
    """Raised when all configured Worker slots are active or starting."""


class PathReservationError(ValueError):
    """Raised when an input or autosave path is unsafe or already owned."""


class SessionStateError(RuntimeError):
    """Raised when a lifecycle transition conflicts with current session state."""


@dataclass(frozen=True, slots=True)
class ReservedPaths:
    input_path: Path
    autosave_path: Path


@dataclass(frozen=True, slots=True)
class TerminatedSessionRecord:
    """Retained diagnostic tombstone for an abnormally exited or expired Worker."""

    sid: str
    input_path: Path
    exit_code: int | None
    oom_detected: bool
    termination_reason: str
    last_operation: str | None
    operation_timeout_sec: float | None
    launch_timeout_sec: float | None
    last_memory: dict[str, Any] | None
    log_tail: str | None
    was_dirty: bool
    terminated_at_epoch: float
    recovery_checkpoint_path: Path | None = None

    def to_public_dict(self) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "database": self.sid,
            "state": "terminated",
            "input_path": str(self.input_path),
            "exit_code": self.exit_code,
            "oom_detected": self.oom_detected,
            "termination_reason": self.termination_reason,
            "last_operation": self.last_operation,
            "operation_timeout_sec": self.operation_timeout_sec,
            "launch_timeout_sec": self.launch_timeout_sec,
            "was_dirty": self.was_dirty,
            "terminated_at_epoch": round(self.terminated_at_epoch, 3),
        }
        if self.recovery_checkpoint_path is not None:
            payload["recovery_checkpoint_path"] = str(self.recovery_checkpoint_path)
        if self.last_memory is not None:
            payload["last_memory"] = self.last_memory
        if self.log_tail:
            payload["log_tail"] = self.log_tail
        return payload


@dataclass(slots=True)
class Session:
    sid: str
    process: Process
    port: int
    token: str
    input_path: Path
    autosave_path: Path | None
    session_dir: Path
    data_dir: Path
    log_path: Path
    last_touched: float
    idle_ttl_sec: int
    operation_lock: anyio.Lock = field(default_factory=anyio.Lock)
    busy_count: int = 0
    save_error: str | None = None
    save_failure_count: int = 0
    retry_after: float = 0.0
    closing: bool = False
    state: Literal["starting", "ready", "closing", "dead"] = "starting"
    output_format: str | None = "jadx"
    dirty: bool = False
    worker_pid: int | None = None
    worker_create_time: int | None = None
    last_memory: dict[str, Any] | None = None
    last_operation: str | None = None
    checkpoint_path: Path | None = None
    loaded_inputs: tuple[str, ...] = ()
    additional_inputs: tuple[str, ...] = ()
    nested_archive_paths: tuple[str, ...] = ()
    verify_dex_checksum: bool = False

    @property
    def effective_pid(self) -> int:
        """Return the reported Worker JVM PID, falling back to the spawned handle PID."""
        return self.worker_pid if self.worker_pid is not None else self.process.pid


@dataclass(frozen=True, slots=True)
class SessionSnapshot:
    """One atomic view of active sessions, startup reservations, and crash tombstones."""

    sessions: tuple[Session, ...]
    pending_ids: tuple[str, ...]
    terminated: tuple[TerminatedSessionRecord, ...]
    max_sessions: int

    @property
    def occupied_slots(self) -> int:
        return len(self.sessions) + len(self.pending_ids)


class SessionManager:
    """Own active sessions, startup capacity, and bounded diagnostic tombstones."""

    def __init__(self, max_sessions: int) -> None:
        if max_sessions < 1:
            raise ValueError("max_sessions must be positive")
        self._max_sessions = max_sessions
        self._sessions: dict[str, Session] = {}
        self._pending: set[str] = set()
        self._terminated: OrderedDict[str, TerminatedSessionRecord] = OrderedDict()
        self._lock = anyio.Lock()

    async def reserve_slot(self) -> str:
        """Atomically reserve one capacity slot and return an opaque session ID."""
        async with self._lock:
            if len(self._sessions) + len(self._pending) >= self._max_sessions:
                raise SessionCapacityError(
                    f"maximum JADX session count ({self._max_sessions}) reached"
                )
            while True:
                sid = uuid.uuid4().hex[:12]
                if (
                    sid not in self._sessions
                    and sid not in self._pending
                    and sid not in self._terminated
                ):
                    self._pending.add(sid)
                    return sid

    async def activate(self, session: Session) -> None:
        """Replace one pending reservation with its ready owned process."""
        async with self._lock:
            if session.sid not in self._pending:
                raise RuntimeError("session slot is not pending")
            self._pending.remove(session.sid)
            self._terminated.pop(session.sid, None)
            session.state = "ready"
            self._sessions[session.sid] = session

    async def adopt(self, session: Session) -> None:
        """Atomically adopt one authenticated Worker from recovery state."""
        async with self._lock:
            if session.sid in self._sessions or session.sid in self._pending:
                raise SessionStateError("recovery session ID is already active")
            if len(self._sessions) + len(self._pending) >= self._max_sessions:
                raise SessionCapacityError(
                    f"maximum JADX session count ({self._max_sessions}) reached"
                )
            self._terminated.pop(session.sid, None)
            session.closing = False
            session.state = "ready"
            self._sessions[session.sid] = session

    async def abandon(self, sid: str) -> None:
        """Release a pending launch slot after failure."""
        async with self._lock:
            self._pending.discard(sid)

    async def remove(
        self,
        sid: str,
        tombstone: TerminatedSessionRecord | None = None,
    ) -> Session | None:
        """Remove an active session, mark it dead, and optionally record a crash tombstone."""
        async with self._lock:
            session = self._sessions.pop(sid, None)
            if session is not None:
                session.state = "dead"
            self._pending.discard(sid)
            if tombstone is not None:
                self._terminated[sid] = tombstone
                self._terminated.move_to_end(sid)
                while len(self._terminated) > _MAX_TERMINATED_RECORDS:
                    self._terminated.popitem(last=False)
            return session

    async def record_terminated(self, record: TerminatedSessionRecord) -> None:
        async with self._lock:
            self._terminated[record.sid] = record
            self._terminated.move_to_end(record.sid)
            while len(self._terminated) > _MAX_TERMINATED_RECORDS:
                self._terminated.popitem(last=False)

    async def get_terminated(self, sid: str) -> TerminatedSessionRecord | None:
        async with self._lock:
            return self._terminated.get(sid)

    async def pop_terminated(self, sid: str) -> TerminatedSessionRecord | None:
        async with self._lock:
            return self._terminated.pop(sid, None)

    async def clear_terminated(self) -> int:
        async with self._lock:
            cleared = len(self._terminated)
            self._terminated.clear()
            return cleared

    async def begin_close(self, sid: str) -> Session | None:
        """Atomically stop new routed calls before the close lock is acquired."""
        async with self._lock:
            session = self._sessions.get(sid)
            if session is None:
                return None
            if session.closing or session.state == "closing":
                raise SessionStateError("JADX session is already closing")
            session.closing = True
            session.state = "closing"
            return session

    async def cancel_close(self, sid: str) -> None:
        """Restore a live session after a save-before-close failure."""
        async with self._lock:
            session = self._sessions.get(sid)
            if session is None:
                return
            session.closing = False
            session.state = (
                "dead"
                if session.state == "dead" or session.process.returncode is not None
                else "ready"
            )

    async def update_idle_ttl(
        self,
        sid: str,
        idle_ttl_sec: int,
        touched_at: float,
    ) -> Session | None:
        """Update one ready session's TTL and reset its retry schedule."""
        async with self._lock:
            session = self._sessions.get(sid)
            if session is None:
                return None
            if (
                session.state != "ready"
                or session.closing
                or session.process.returncode is not None
            ):
                raise SessionStateError("JADX session is not ready")
            session.idle_ttl_sec = idle_ttl_sec
            session.last_touched = touched_at
            session.save_failure_count = 0
            session.retry_after = 0.0
            return session

    async def get(self, sid: str) -> Session | None:
        async with self._lock:
            return self._sessions.get(sid)

    async def snapshot(self) -> list[Session]:
        async with self._lock:
            return list(self._sessions.values())

    async def snapshot_state(self) -> SessionSnapshot:
        """Include starting Workers and retained crash tombstones."""
        async with self._lock:
            return SessionSnapshot(
                tuple(self._sessions.values()),
                tuple(sorted(self._pending)),
                tuple(self._terminated.values()),
                self._max_sessions,
            )

    async def slot_count(self) -> int:
        async with self._lock:
            return len(self._sessions) + len(self._pending)


class PathReservations:
    """Prevent autosaves or exports from overwriting inputs or another session's target."""

    def __init__(self, default_autosave_dir: Path | None = None) -> None:
        self._default_autosave_dir = default_autosave_dir
        self._inputs: dict[str, frozenset[Path]] = {}
        self._targets: dict[Path, str] = {}
        self._managed_targets: dict[str, Path] = {}
        self._lock = anyio.Lock()

    @staticmethod
    def _canonical_input(input_path: str | Path) -> Path:
        raw = Path(input_path).expanduser()
        if not raw.is_absolute():
            raise PathReservationError("input_path must be an absolute path")
        try:
            canonical = raw.resolve(strict=True)
        except (OSError, RuntimeError) as error:
            raise PathReservationError("input path does not exist") from error
        if not canonical.is_file():
            raise PathReservationError("input path must be a regular file")
        if not os.access(canonical, os.R_OK):
            raise PathReservationError("input path is not readable")
        return canonical

    @staticmethod
    def _canonical_output(
        output_path: Path,
        *,
        label: str = "autosave",
        require_jadx_ext: bool = False,
    ) -> Path:
        if require_jadx_ext and output_path.suffix.lower() != ".jadx":
            raise PathReservationError(f"{label} path must end with .jadx")
        try:
            parent = output_path.parent.expanduser().resolve(strict=True)
        except (OSError, RuntimeError) as error:
            raise PathReservationError(f"{label} parent does not exist") from error
        if not parent.is_dir():
            raise PathReservationError(f"{label} parent is not a directory")
        if not os.access(parent, os.W_OK):
            raise PathReservationError(f"{label} parent is not writable")
        candidate = parent / output_path.name
        try:
            return candidate.resolve(strict=candidate.exists())
        except (OSError, RuntimeError) as error:
            raise PathReservationError(f"{label} path cannot be resolved") from error

    async def reserve(
        self,
        sid: str,
        input_path: str | Path,
        autosave_path: str | Path | None = None,
        *,
        default_autosave_dir: Path | None = None,
        extra_inputs: Sequence[str | Path] = (),
    ) -> ReservedPaths:
        """Validate and reserve canonical paths for a pending session."""
        canonical_input = self._canonical_input(input_path)
        input_set: set[Path] = {canonical_input}
        for extra in extra_inputs:
            input_set.add(self._canonical_input(extra))
        frozen_inputs = frozenset(input_set)
        if autosave_path is None:
            base_stem = clean_autosave_stem(canonical_input)
            default_name = f"{base_stem}.jadx-autosave-{sid}.jadx"
            base_dir = default_autosave_dir or self._default_autosave_dir
            if base_dir is not None:
                try:
                    base_dir.expanduser().mkdir(
                        parents=True,
                        mode=0o700,
                        exist_ok=True,
                    )
                except OSError as error:
                    raise PathReservationError(
                        "default autosave directory cannot be created"
                    ) from error
                requested_output = base_dir / default_name
            else:
                requested_output = canonical_input.with_name(default_name)
        else:
            requested_output = Path(autosave_path).expanduser()
            if not requested_output.is_absolute():
                raise PathReservationError("autosave path must be absolute")

        canonical_output = self._canonical_output(
            requested_output,
            label="autosave",
            require_jadx_ext=True,
        )
        if canonical_output in frozen_inputs:
            raise PathReservationError("autosave path aliases an input path")

        async with self._lock:
            for candidate_in in frozen_inputs:
                owner = self._targets.get(candidate_in)
                if owner is not None and owner != sid:
                    raise PathReservationError(
                        "input path is reserved as another session's autosave"
                    )
            if any(canonical_output in paths for paths in self._inputs.values()):
                raise PathReservationError(
                    "autosave path aliases an active session input"
                )
            owner = self._targets.get(canonical_output)
            if owner is not None and owner != sid:
                raise PathReservationError(
                    "autosave path is reserved by another session"
                )
            self._inputs[sid] = frozen_inputs
            self._targets[canonical_output] = sid
            self._managed_targets[sid] = canonical_output
        return ReservedPaths(canonical_input, canonical_output)

    async def reserve_output(
        self,
        sid: str,
        output_path: str | Path,
        *,
        require_jadx_ext: bool = False,
    ) -> Path:
        """Temporarily reserve a canonical save/export target for one active session."""
        requested_output = Path(output_path).expanduser()
        if not requested_output.is_absolute():
            raise PathReservationError("output path must be absolute")
        canonical_output = self._canonical_output(
            requested_output,
            label="output",
            require_jadx_ext=require_jadx_ext,
        )
        async with self._lock:
            input_paths = self._inputs.get(sid)
            if input_paths is None:
                raise PathReservationError("session has no path reservation")
            if canonical_output in input_paths:
                raise PathReservationError("output path aliases the input path")
            if any(canonical_output in paths for paths in self._inputs.values()):
                raise PathReservationError(
                    "output path aliases an active session input"
                )
            owner = self._targets.get(canonical_output)
            if owner is not None and owner != sid:
                raise PathReservationError(
                    "output path is reserved by another session"
                )
            self._targets[canonical_output] = sid
            return canonical_output

    async def release_output(self, sid: str, output_path: Path) -> None:
        """Release a temporary output while retaining the managed autosave."""
        canonical = output_path.expanduser().resolve(strict=False)
        async with self._lock:
            if self._managed_targets.get(sid) == canonical:
                return
            if self._targets.get(canonical) == sid:
                del self._targets[canonical]

    async def release(self, sid: str) -> None:
        """Release every input/target association owned by one session."""
        async with self._lock:
            self._inputs.pop(sid, None)
            self._managed_targets.pop(sid, None)
            owned_targets = [
                path for path, owner in self._targets.items() if owner == sid
            ]
            for path in owned_targets:
                del self._targets[path]


def new_session_timestamp() -> float:
    """Centralize the monotonic clock used for activity tracking."""
    return time.monotonic()
