"""Generic single-session routing for Worker-owned JADX MCP tools with crash diagnostic retention."""

from __future__ import annotations

import secrets
import time
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Any, Protocol

import anyio
import mcp.types as types

from schema import INTERNAL_METHOD_NAMES
from sessions import (
    PathReservationError,
    PathReservations,
    Session,
    SessionManager,
    TerminatedSessionRecord,
)
from worker import (
    WorkerMethodError,
    WorkerProtocolError,
    WorkerRpcClient,
    WorkerRpcError,
    WorkerTransportError,
)


class AbortCallback(Protocol):
    async def __call__(
        self,
        sid: str,
        *,
        record_crash: bool = False,
        reason: str = "aborted",
        last_operation: str | None = None,
        operation_timeout_sec: float | None = None,
    ) -> TerminatedSessionRecord | None: ...


def _proxy_error(
    message: str,
    error_type: str,
    extra: dict[str, Any] | None = None,
) -> types.CallToolResult:
    bounded = message[:1000]
    structured: dict[str, Any] = {"error": error_type, "message": bounded}
    if extra:
        structured.update(extra)
    return types.CallToolResult(
        content=[types.TextContent(type="text", text=bounded)],
        structuredContent=structured,
        isError=True,
    )


def terminated_session_error(record: TerminatedSessionRecord) -> types.CallToolResult:
    """Format a rich, machine-readable error envelope from a retained Worker crash tombstone."""
    error_code = "worker_oom" if record.oom_detected else "worker_terminated"
    parts = [f"JADX Worker session {record.sid} ({record.input_path.name}) terminated unexpectedly"]
    if record.oom_detected:
        parts.append(
            "due to JVM OutOfMemoryError (increase JADX_WORKER_MAX_HEAP_MB or narrow query scope)"
        )
    elif record.exit_code is not None:
        parts.append(f"(exit_code={record.exit_code}, reason={record.termination_reason})")
    else:
        parts.append(f"(reason={record.termination_reason})")
    if record.last_operation:
        parts.append(f"during '{record.last_operation}'")
    summary = " ".join(parts) + "."
    if record.recovery_checkpoint_path is not None:
        summary += (
            f" All prior in-memory edits were preserved in {record.recovery_checkpoint_path}; "
            "pass that .jadx path to jadx_open to resume without data loss."
        )
    else:
        summary += " Reopen the target with jadx_open to start a new Worker."
    return _proxy_error(summary, error_code, record.to_public_dict())


_REQUIRED_OUTPUT_PATH_TOOLS = frozenset({"export_sources"})
_OPTIONAL_OUTPUT_PATH_TOOLS = frozenset({"export_mappings"})

# Synchronized with Java McpRequestHandler.timeoutSeconds + 15s transport headroom.
_WORKER_TOOL_TIMEOUTS_SEC: dict[str, float] = {
    "workspace_info": 30.0,
    "list_packages": 30.0,
    "list_classes": 30.0,
    "get_class_info": 30.0,
    "list_resources": 30.0,
    "decompile_class": 90.0,
    "decompile_method": 90.0,
    "get_method_cfg": 90.0,
    "get_class_smali": 90.0,
    "get_manifest": 90.0,
    "read_resource": 90.0,
    "resolve_resource": 90.0,
    "inspect_archive": 90.0,
    "search_classes_and_members": 90.0,
    "rename_symbol": 90.0,
    "comment_node": 90.0,
    "export_mappings": 90.0,
    "get_xrefs": 180.0,
    "search_resources": 180.0,
    "search_code": 300.0,
    "apply_mappings": 300.0,
    "export_sources": 1800.0,
}


def worker_operation_timeout_sec(tool_name: str) -> float:
    return _WORKER_TOOL_TIMEOUTS_SEC.get(tool_name, 60.0)


def _did_mutate_workspace(name: str, result: types.CallToolResult) -> bool:
    """Return True when a Worker tool call mutated session code-data in memory."""
    if result.isError:
        return False
    structured = (
        result.structuredContent
        if isinstance(result.structuredContent, dict)
        else {}
    )
    if name == "rename_symbol":
        return structured.get("workspace_mutated_in_memory") is True
    if name in {"comment_node", "apply_mappings"}:
        return structured.get("applied") is True
    return False


class WorkerToolProxy:
    """Route only discovered tool names to their selected ready Worker."""

    def __init__(
        self,
        sessions: SessionManager,
        rpc_client: WorkerRpcClient,
        allowed_names: set[str],
        abort_session: AbortCallback | Callable[[str], Awaitable[Any]] | None = None,
        reservations: PathReservations | None = None,
        drain_timeout_sec: float = 30.0,
    ) -> None:
        forbidden = INTERNAL_METHOD_NAMES.intersection(allowed_names)
        if forbidden:
            raise ValueError(f"proxy allowlist contains internal methods: {forbidden}")
        self._sessions = sessions
        self._rpc_client = rpc_client
        self._allowed_names = frozenset(allowed_names)
        self._abort_session = abort_session
        self._reservations = reservations
        if drain_timeout_sec <= 0:
            raise ValueError("drain_timeout_sec must be positive")
        self._drain_timeout_sec = drain_timeout_sec

    async def call(
        self,
        name: str,
        arguments: dict[str, Any],
    ) -> types.CallToolResult:
        if name in INTERNAL_METHOD_NAMES or name not in self._allowed_names:
            return _proxy_error("Worker tool is not allowed", "unknown_tool")
        forwarded = dict(arguments)
        database = forwarded.pop("database", None)
        if not isinstance(database, str) or not database:
            return _proxy_error("database is required", "invalid_params")

        worker_deadline = worker_operation_timeout_sec(name)
        http_timeout = worker_deadline + 15.0

        session = await self._sessions.get(database)
        if session is None:
            tombstone = await self._sessions.get_terminated(database)
            if tombstone is not None:
                return terminated_session_error(tombstone)
            return _proxy_error("unknown JADX session", "unknown_database")

        if not self._is_ready(session):
            if not session.closing and (
                session.state == "dead" or session.process.returncode is not None
            ):
                tombstone = await self._abort_unresponsive(
                    session,
                    reason="unexpected_exit",
                    last_operation=name,
                    operation_timeout_sec=worker_deadline,
                )
                if tombstone is not None:
                    return terminated_session_error(tombstone)
            tombstone = await self._sessions.get_terminated(database)
            if tombstone is not None:
                return terminated_session_error(tombstone)
            return _proxy_error("JADX session is not ready", "session_not_ready")

        session.busy_count += 1
        session.last_touched = time.monotonic()
        operation_id = secrets.token_hex(16)
        reserved_output: Path | None = None
        try:
            async with session.operation_lock:
                if not self._is_ready(session):
                    tombstone = await self._sessions.get_terminated(database)
                    if tombstone is not None:
                        return terminated_session_error(tombstone)
                    if not session.closing and (
                        session.state == "dead" or session.process.returncode is not None
                    ):
                        tombstone = await self._abort_unresponsive(
                            session,
                            reason="unexpected_exit",
                            last_operation=name,
                            operation_timeout_sec=worker_deadline,
                        )
                        if tombstone is not None:
                            return terminated_session_error(tombstone)
                    return _proxy_error(
                        "JADX session is not ready",
                        "session_not_ready",
                    )

                session.last_operation = name
                if name in _REQUIRED_OUTPUT_PATH_TOOLS or (
                    name in _OPTIONAL_OUTPUT_PATH_TOOLS
                    and forwarded.get("output_path") is not None
                ):
                    requested_output = forwarded.get("output_path")
                    if not isinstance(requested_output, str) or not requested_output:
                        return _proxy_error(
                            "output_path must be a non-empty string",
                            "invalid_params",
                        )
                    if self._reservations is None:
                        return _proxy_error(
                            "output path reservations are unavailable",
                            "bridge_configuration_error",
                        )
                    canonical_output = await self._reservations.reserve_output(
                        session.sid,
                        requested_output,
                    )
                    if canonical_output == session.autosave_path:
                        await self._reservations.release_output(
                            session.sid,
                            canonical_output,
                        )
                        return _proxy_error(
                            "output path aliases the session autosave path",
                            "invalid_output_path",
                        )
                    reserved_output = canonical_output
                    forwarded["output_path"] = str(reserved_output)
                try:
                    started_at = time.monotonic()
                    telemetry: dict[str, Any] = {}
                    result = await self._rpc_client.call_tool(
                        session.port,
                        session.token,
                        name,
                        forwarded,
                        operation_id=operation_id,
                        timeout_sec=http_timeout,
                        telemetry_sink=telemetry,
                    )
                    elapsed_ms = round((time.monotonic() - started_at) * 1000.0, 2)
                    if isinstance(result.structuredContent, dict):
                        result.structuredContent.setdefault("elapsed_ms", elapsed_ms)
                    if telemetry:
                        session.last_memory = telemetry
                    elif isinstance(result.structuredContent, dict) and isinstance(
                        result.structuredContent.get("memory"), dict
                    ):
                        session.last_memory = result.structuredContent["memory"]
                    if _did_mutate_workspace(name, result):
                        session.dirty = True
                        await self._checkpoint_dirty_session(session)
                    return result
                finally:
                    if reserved_output is not None and self._reservations is not None:
                        with anyio.CancelScope(shield=True):
                            await self._reservations.release_output(
                                session.sid,
                                reserved_output,
                            )
        except PathReservationError as error:
            return _proxy_error(str(error), "invalid_output_path")
        except WorkerMethodError as error:
            if error.code == -32602:
                msg = str(error)
                if msg.startswith("Invalid params: "):
                    msg = msg[len("Invalid params: ") :]
                return _proxy_error(msg, "invalid_params")
            if error.code in {-32004, -32005}:
                with anyio.CancelScope(shield=True):
                    await self._wait_until_worker_idle(session, name, worker_deadline)
                error_type = (
                    "worker_timeout" if error.code == -32004 else "worker_cancelled"
                )
                return _proxy_error(
                    f"{error} (operation_timeout_sec={worker_deadline:g})",
                    error_type,
                    {
                        "database": session.sid,
                        "tool": name,
                        "operation_timeout_sec": worker_deadline,
                    },
                )
            return _proxy_error(str(error), "worker_tool_error")
        except WorkerProtocolError as error:
            tombstone = await self._abort_unresponsive(
                session,
                reason="protocol_failure",
                last_operation=name,
                operation_timeout_sec=worker_deadline,
            )
            if tombstone is not None:
                return terminated_session_error(tombstone)
            return _proxy_error(str(error), "worker_protocol_error")
        except WorkerTransportError as error:
            tombstone = await self._abort_unresponsive(
                session,
                reason="transport_failure",
                last_operation=name,
                operation_timeout_sec=worker_deadline,
            )
            if tombstone is not None:
                return terminated_session_error(tombstone)
            return _proxy_error(str(error), "worker_transport_error")
        except WorkerRpcError as error:
            return _proxy_error(str(error), "worker_error")
        except anyio.get_cancelled_exc_class():
            with anyio.CancelScope(shield=True):
                await self._cancel_and_drain(session, operation_id, name, worker_deadline)
            raise
        finally:
            session.busy_count -= 1
            session.last_touched = time.monotonic()

    async def _checkpoint_dirty_session(self, session: Session) -> None:
        """Best-effort crash-recovery .jadx checkpoint after workspace mutations without clearing dirty."""
        checkpoint = session.checkpoint_path
        if checkpoint is None or not self._is_ready(session):
            return
        try:
            checkpoint.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
            await self._rpc_client.request(
                session.port,
                session.token,
                "save_workspace",
                {
                    "destination": str(checkpoint),
                    "overwrite": True,
                    "clear_dirty": False,
                },
                timeout_sec=30.0,
            )
        except (OSError, WorkerRpcError):
            # Best-effort recovery checkpoint; never fail the already-succeeded mutation call.
            pass

    async def _cancel_and_drain(
        self,
        session: Session,
        operation_id: str,
        operation_name: str,
        operation_timeout_sec: float,
    ) -> None:
        try:
            await self._rpc_client.request(
                session.port,
                session.token,
                "cancel_operation",
                {"operation_id": operation_id},
                timeout_sec=5.0,
            )
        except WorkerRpcError:
            if session.process.returncode is not None:
                await self._abort_unresponsive(
                    session,
                    reason="unexpected_exit",
                    last_operation=operation_name,
                    operation_timeout_sec=operation_timeout_sec,
                )
                return
        await self._wait_until_worker_idle(session, operation_name, operation_timeout_sec)

    async def _wait_until_worker_idle(
        self,
        session: Session,
        operation_name: str,
        operation_timeout_sec: float,
    ) -> None:
        failures = 0
        deadline = time.monotonic() + self._drain_timeout_sec
        while session.process.returncode is None:
            try:
                health = await self._rpc_client.request(
                    session.port,
                    session.token,
                    "health",
                    timeout_sec=2.0,
                )
                failures = 0
            except WorkerRpcError:
                failures += 1
                if failures >= 5:
                    await self._abort_unresponsive(
                        session,
                        reason="drain_transport_failure",
                        last_operation=operation_name,
                        operation_timeout_sec=operation_timeout_sec,
                    )
                    return
                await anyio.sleep(0.05)
                continue
            if not isinstance(health, dict) or health.get("ok") is not True:
                await self._abort_unresponsive(
                    session,
                    reason="unhealthy_during_drain",
                    last_operation=operation_name,
                    operation_timeout_sec=operation_timeout_sec,
                )
                return
            if isinstance(health.get("memory"), dict):
                session.last_memory = health["memory"]
            if health.get("busy") is False:
                return
            if time.monotonic() >= deadline:
                await self._abort_unresponsive(
                    session,
                    reason="drain_timeout",
                    last_operation=operation_name,
                    operation_timeout_sec=operation_timeout_sec,
                )
                return
            await anyio.sleep(0.05)
        await self._abort_unresponsive(
            session,
            reason="unexpected_exit",
            last_operation=operation_name,
            operation_timeout_sec=operation_timeout_sec,
        )

    async def _abort_unresponsive(
        self,
        session: Session,
        *,
        reason: str = "unexpected_exit",
        last_operation: str | None = None,
        operation_timeout_sec: float | None = None,
    ) -> TerminatedSessionRecord | None:
        with anyio.CancelScope(shield=True):
            session.state = "dead"
            if self._abort_session is None:
                return None
            try:
                result = await self._abort_session(  # type: ignore[call-arg]
                    session.sid,
                    record_crash=True,
                    reason=reason,
                    last_operation=last_operation,
                    operation_timeout_sec=operation_timeout_sec,
                )
                return result if isinstance(result, TerminatedSessionRecord) else None
            except TypeError:
                await self._abort_session(session.sid)
                return None

    @staticmethod
    def _is_ready(session: Session) -> bool:
        return session.state == "ready" and session.process.returncode is None
