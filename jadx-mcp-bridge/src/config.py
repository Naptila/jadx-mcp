"""Validated Bridge process and headless JADX Worker launch configuration."""

from __future__ import annotations

import os
import shutil
import sys
import tempfile
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Mapping


WORKER_MAIN_CLASS = "me.naptila.jadxmcp.JadxMcpWorkerMain"
RESPONSE_PROFILES = frozenset({"compact", "legacy"})


def response_profile_from_env(environment: Mapping[str, str]) -> str:
    """Return the validated process-wide MCP response profile."""
    profile = environment.get("JADX_RESPONSE_PROFILE", "compact").strip().lower()
    if profile not in RESPONSE_PROFILES:
        choices = ", ".join(sorted(RESPONSE_PROFILES))
        raise ValueError(f"JADX_RESPONSE_PROFILE must be one of: {choices}")
    return profile


def _default_worker_dir(environment: Mapping[str, str]) -> Path:
    """Return the platform-specific user data directory for jadx-mcp-worker JARs."""
    override = environment.get("JADX_WORKER_DIR")
    if override:
        return Path(override).expanduser()

    home = Path(environment.get("HOME", str(Path.home()))).expanduser()
    if sys.platform == "win32":  # pragma: no cover - exercised on Windows hosts
        local_appdata = environment.get("LOCALAPPDATA") or environment.get("APPDATA")
        if not local_appdata:
            raise ValueError(
                "LOCALAPPDATA is required to locate jadx-mcp-worker; set JADX_WORKER_DIR"
            )
        base = Path(local_appdata)
    elif sys.platform == "darwin":  # pragma: no cover - exercised on macOS hosts
        base = home / "Library" / "Application Support"
    else:
        xdg_data = environment.get("XDG_DATA_HOME")
        base = Path(xdg_data).expanduser() if xdg_data else home / ".local" / "share"
    return base / "jadx-mcp"


def _installed_worker_jar(environment: Mapping[str, str]) -> Path:
    """Resolve one explicit or conventionally installed jadx-mcp-worker JAR."""
    explicit = environment.get("JADX_WORKER_JAR")
    if explicit:
        return Path(explicit).expanduser().resolve(strict=True)

    worker_dir = _default_worker_dir(environment).resolve(strict=False)
    matches = sorted(
        path.resolve(strict=True)
        for path in worker_dir.glob("jadx-mcp-worker*.jar")
        if path.is_file()
    )
    if len(matches) != 1:
        raise ValueError(
            f"{worker_dir} must contain exactly one jadx-mcp-worker*.jar; "
            "set JADX_WORKER_JAR or JADX_WORKER_DIR to override discovery"
        )
    return matches[0]


def _single_jadx_all_jar(lib_dir: Path, source_label: str) -> Path:
    matches = sorted(
        path.resolve(strict=True)
        for path in lib_dir.glob("jadx-*-all.jar")
        if path.is_file()
    )
    if len(matches) != 1:
        raise ValueError(
            f"{source_label} ({lib_dir}) must contain exactly one jadx-*-all.jar; "
            "set JADX_JAR explicitly"
        )
    return matches[0]


def _discover_jadx_jar(environment: Mapping[str, str]) -> Path:
    """Resolve jadx-*-all.jar from JADX_JAR, JADX_HOME, or jadx on PATH."""
    explicit_jar = environment.get("JADX_JAR")
    if explicit_jar:
        return Path(explicit_jar).expanduser().resolve(strict=True)

    jadx_home = environment.get("JADX_HOME")
    if jadx_home:
        lib_dir = (Path(jadx_home).expanduser() / "lib").resolve(strict=True)
        return _single_jadx_all_jar(lib_dir, "JADX_HOME/lib")

    jadx_executable = shutil.which("jadx", path=environment.get("PATH"))
    if jadx_executable:
        resolved_bin = Path(jadx_executable).resolve(strict=True)
        candidate_lib = resolved_bin.parent.parent / "lib"
        if candidate_lib.is_dir():
            return _single_jadx_all_jar(candidate_lib, "PATH jadx installation")

    raise ValueError(
        "JADX runtime could not be located; set JADX_JAR, set JADX_HOME, or add jadx to PATH"
    )


def _bounded_int(
    environment: Mapping[str, str],
    name: str,
    default: int,
    minimum: int,
    maximum: int,
) -> int:
    raw = environment.get(name, str(default))
    try:
        value = int(raw)
    except ValueError as error:
        raise ValueError(f"{name} must be an integer") from error
    if not minimum <= value <= maximum:
        raise ValueError(f"{name} must be between {minimum} and {maximum}")
    return value


@dataclass(frozen=True, slots=True)
class BridgeConfig:
    """Configuration needed to launch isolated JADX Worker processes."""

    jadx_jar: Path
    worker_jar: Path
    session_root: Path
    recovery_dir: Path | None = None
    autosave_dir: Path | None = None
    staged_inputs_dir: Path | None = None
    java_command: str = "java"
    max_sessions: int = 4
    worker_max_heap_mb: int | None = None
    default_idle_ttl_sec: int = 600
    response_profile: str = "compact"
    launch_timeout_sec: float = 90.0
    launch_attempts: int = 3
    readiness_poll_sec: float = 0.2

    @property
    def worker_jvm_options(self) -> list[str]:
        """Share 60% of JVM-visible RAM across Worker slots unless overridden."""
        heap_option = (
            f"-Xmx{self.worker_max_heap_mb}m"
            if self.worker_max_heap_mb is not None
            else f"-XX:MaxRAMPercentage={60 / self.max_sessions:g}"
        )
        return [
            heap_option,
            "-Djava.awt.headless=true",
        ]

    @property
    def worker_classpath(self) -> str:
        """Return the unshaded JADX + Worker classpath string."""
        return os.pathsep.join([str(self.jadx_jar), str(self.worker_jar)])

    @property
    def effective_recovery_dir(self) -> Path:
        if self.recovery_dir is not None:
            return self.recovery_dir
        return (self.session_root.parent / "recovery").resolve(strict=False)

    @property
    def effective_autosave_dir(self) -> Path:
        if self.autosave_dir is not None:
            return self.autosave_dir
        return (self.session_root.parent / "autosave").resolve(strict=False)

    @property
    def effective_staged_inputs_dir(self) -> Path:
        if self.staged_inputs_dir is not None:
            return self.staged_inputs_dir
        return (self.session_root.parent / "staged-inputs").resolve(strict=False)

    def validate(self) -> "BridgeConfig":
        """Return this configuration after validating launch-critical JARs and bounds."""
        jadx_jar = self.jadx_jar.resolve(strict=True)
        if jadx_jar != self.jadx_jar:
            raise ValueError("JADX_JAR must be canonical")
        if not jadx_jar.is_file() or jadx_jar.suffix.lower() != ".jar":
            raise ValueError("JADX_JAR must name a regular JAR file")
        try:
            with zipfile.ZipFile(jadx_jar) as archive:
                names = set(archive.namelist())
                if "jadx/api/JadxDecompiler.class" not in names:
                    raise ValueError(
                        "JADX_JAR contains no jadx.api.JadxDecompiler class (use jadx-*-all.jar)"
                    )
                if "com/google/gson/Gson.class" not in names:
                    raise ValueError(
                        "JADX_JAR does not bundle dependencies; point JADX_JAR to jadx-*-all.jar"
                    )
        except zipfile.BadZipFile as error:
            raise ValueError("JADX_JAR is not a valid JAR archive") from error

        worker_jar = self.worker_jar.resolve(strict=True)
        if not worker_jar.is_file() or worker_jar.suffix.lower() != ".jar":
            raise ValueError("JADX_WORKER_JAR must name a regular JAR file")
        if worker_jar != self.worker_jar:
            raise ValueError("JADX_WORKER_JAR must be canonical")
        try:
            with zipfile.ZipFile(worker_jar) as archive:
                manifest = archive.read("META-INF/MANIFEST.MF").decode(
                    "utf-8", errors="replace"
                )
                main_entry = WORKER_MAIN_CLASS.replace(".", "/") + ".class"
                if main_entry not in archive.namelist():
                    raise ValueError("JADX_WORKER_JAR contains no Worker main class")
        except (KeyError, zipfile.BadZipFile) as error:
            raise ValueError("JADX_WORKER_JAR is not a valid Worker JAR") from error
        if not any(
            line.strip() == f"Worker-Main-Class: {WORKER_MAIN_CLASS}"
            for line in manifest.splitlines()
        ):
            raise ValueError("JADX_WORKER_JAR manifest has no valid Worker-Main-Class")

        if not self.effective_recovery_dir.is_absolute():
            raise ValueError("recovery directory must be absolute")
        if not self.effective_autosave_dir.is_absolute():
            raise ValueError("autosave directory must be absolute")
        if not self.effective_staged_inputs_dir.is_absolute():
            raise ValueError("staged inputs directory must be absolute")
        if not self.java_command:
            raise ValueError("JADX_JAVA_COMMAND must not be empty")
        if not 1 <= self.max_sessions <= 32:
            raise ValueError("max_sessions must be between 1 and 32")
        if (
            self.worker_max_heap_mb is not None
            and not 256 <= self.worker_max_heap_mb <= 65536
        ):
            raise ValueError("worker_max_heap_mb must be between 256 and 65536")
        if not 0 <= self.default_idle_ttl_sec <= 604800:
            raise ValueError("default_idle_ttl_sec must be between 0 and 604800")
        if self.response_profile not in RESPONSE_PROFILES:
            choices = ", ".join(sorted(RESPONSE_PROFILES))
            raise ValueError(f"response_profile must be one of: {choices}")
        if not 1 <= self.launch_attempts <= 10:
            raise ValueError("launch_attempts must be between 1 and 10")
        if self.launch_timeout_sec <= 0 or self.readiness_poll_sec <= 0:
            raise ValueError("launch timing values must be positive")
        return self

    @classmethod
    def from_env(
        cls,
        environment: Mapping[str, str] | None = None,
    ) -> "BridgeConfig":
        """Load bounded settings and discover JADX + Worker JARs from the environment."""
        env = os.environ if environment is None else environment
        jadx_jar = _discover_jadx_jar(env)
        worker_jar = _installed_worker_jar(env)

        session_value = env.get("JADX_SESSION_ROOT")
        if session_value:
            session_root = Path(session_value).expanduser().resolve(strict=False)
        else:
            session_root = (
                Path(tempfile.gettempdir())
                / f"jadx-mcp-{getattr(os, 'getuid', lambda: 0)()}"
                / "sessions"
            ).resolve(strict=False)

        state_home = env.get("XDG_STATE_HOME")
        state_root = (
            Path(state_home).expanduser()
            if state_home
            else Path.home() / ".local" / "state"
        )
        recovery_value = env.get("JADX_RECOVERY_DIR")
        if recovery_value:
            recovery_dir = Path(recovery_value).expanduser().resolve(strict=False)
        else:
            recovery_dir = (state_root / "jadx-mcp" / "recovery").resolve(
                strict=False
            )

        autosave_value = env.get("JADX_AUTOSAVE_DIR")
        if autosave_value:
            autosave_dir = Path(autosave_value).expanduser().resolve(strict=False)
        else:
            autosave_dir = (state_root / "jadx-mcp" / "autosave").resolve(
                strict=False
            )

        staged_value = env.get("JADX_STAGED_INPUTS_DIR")
        if staged_value:
            staged_inputs_dir = Path(staged_value).expanduser().resolve(strict=False)
        else:
            staged_inputs_dir = (state_root / "jadx-mcp" / "staged-inputs").resolve(
                strict=False
            )

        config = cls(
            jadx_jar=jadx_jar,
            worker_jar=worker_jar,
            session_root=session_root,
            recovery_dir=recovery_dir,
            autosave_dir=autosave_dir,
            staged_inputs_dir=staged_inputs_dir,
            java_command=env.get("JADX_JAVA_COMMAND", "java"),
            max_sessions=_bounded_int(
                env, "JADX_MAX_SESSIONS", 4, minimum=1, maximum=32
            ),
            worker_max_heap_mb=(
                _bounded_int(
                    env, "JADX_WORKER_MAX_HEAP_MB", 2048, minimum=256, maximum=65536
                )
                if "JADX_WORKER_MAX_HEAP_MB" in env
                else None
            ),
            default_idle_ttl_sec=_bounded_int(
                env, "JADX_IDLE_TTL_SEC", 600, minimum=0, maximum=604800
            ),
            response_profile=response_profile_from_env(env),
            launch_timeout_sec=float(
                _bounded_int(
                    env, "JADX_LAUNCH_TIMEOUT_SEC", 90, minimum=5, maximum=900
                )
            ),
        )
        return config.validate()
