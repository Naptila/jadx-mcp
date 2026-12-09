"""Safe preflight validation, unrepaired DEX dump detection, and persistent nested-archive staging."""

from __future__ import annotations

import hashlib
import json
import os
import re
import secrets
import struct
import zipfile
import zlib
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
from typing import Any, Sequence


MAX_ADDITIONAL_INPUTS = 64
MAX_NESTED_ARCHIVE_PATHS = 64
MAX_NESTED_ENTRY_BYTES = 512 * 1024 * 1024  # 512 MiB per extracted nested entry
MAX_TOTAL_NESTED_BYTES = 1024 * 1024 * 1024  # 1 GiB cumulative extraction budget per open
_STREAM_CHUNK_BYTES = 65536

_DEX_ENDIAN_LE = b"\x78\x56\x34\x12"  # 0x12345678 in little-endian at offset 0x28
_DEX_ENDIAN_BE = b"\x12\x34\x56\x78"  # 0x78563412 reverse-endian tag at offset 0x28

_STANDARD_JADX_EXTENSIONS = frozenset(
    {
        ".apk",
        ".dex",
        ".jar",
        ".zip",
        ".aar",
        ".aab",
        ".xapk",
        ".apks",
        ".apkm",
        ".class",
        ".smali",
        ".jmod",
        ".arsc",
        ".jadx",
    }
)
_SAFE_STEM_RE = re.compile(r"[^A-Za-z0-9._-]+")
STAGED_RECIPES_PLUGIN_KEY = "jadx-mcp.staged-inputs"
DEX_VERIFY_CHECKSUM_PLUGIN_KEY = "dex-input.verify-checksum"


class UnrepairedDexDumpError(ValueError):
    """Raised when an input has DEX ENDIAN_CONSTANT at 0x28 but zeroed/corrupt DEX magic bytes."""

    def __init__(
        self,
        offending_path: str,
        magic_hex: str,
        endian_tag_hex: str,
    ) -> None:
        self.offending_path = offending_path
        self.magic_hex = magic_hex
        self.endian_tag_hex = endian_tag_hex
        super().__init__(
            f"Unrepaired raw DEX memory dump detected in '{offending_path}': "
            f"found DEX ENDIAN_CONSTANT ({endian_tag_hex}) at offset 0x28 with invalid/zeroed "
            f"magic header 0x{magic_hex} at offset 0x00. Repair the DEX header (magic 'dex\\n035\\0'..'dex\\n039\\0', "
            "file_size, section offsets, and any dumped CodeItems) with an external DEX repair tool first; "
            "once repaired, jadx_open loads it with verify_dex_checksum=false even if the Adler32 checksum is stale."
        )

    def to_structured_extra(self) -> dict[str, Any]:
        return {
            "offending_path": self.offending_path,
            "magic_hex": self.magic_hex,
            "endian_constant_hex": self.endian_tag_hex,
            "endian_constant_offset": "0x28",
        }


class NestedArchiveError(ValueError):
    """Structured preflight error for nested_archive_paths validation or extraction."""

    def __init__(
        self,
        error_code: str,
        message: str,
        extra: dict[str, Any] | None = None,
    ) -> None:
        self.error_code = error_code
        self.extra = dict(extra) if extra else {}
        super().__init__(message)


class DexChecksumMismatchError(ValueError):
    """Raised when verify_dex_checksum=true detects an invalid DEX Adler32 checksum or truncated DEX body."""

    def __init__(
        self,
        offending_path: str,
        message: str,
        *,
        expected_checksum_hex: str | None = None,
        calculated_checksum_hex: str | None = None,
        zip_entry: str | None = None,
        origin: dict[str, str] | None = None,
    ) -> None:
        self.offending_path = offending_path
        self.expected_checksum_hex = expected_checksum_hex
        self.calculated_checksum_hex = calculated_checksum_hex
        self.zip_entry = zip_entry
        self.origin = dict(origin) if origin else None
        super().__init__(message)

    def to_structured_extra(self) -> dict[str, Any]:
        extra: dict[str, Any] = {
            "offending_path": self.offending_path,
            "verify_dex_checksum": True,
        }
        if self.zip_entry is not None:
            extra["zip_entry"] = self.zip_entry
        if self.expected_checksum_hex is not None:
            extra["expected_checksum_hex"] = self.expected_checksum_hex
        if self.calculated_checksum_hex is not None:
            extra["calculated_checksum_hex"] = self.calculated_checksum_hex
        if self.origin is not None:
            extra["staged_origin"] = self.origin
        return extra


@dataclass(frozen=True, slots=True)
class PreparedWorkspaceInputs:
    """Validated primary + extra inputs and staging recipes ready for Worker launch."""

    primary_input: Path
    extra_inputs: tuple[Path, ...]
    all_reserved_inputs: tuple[Path, ...]
    binary_inputs: tuple[Path, ...]
    canonical_additional_inputs: tuple[str, ...]
    normalized_nested_paths: tuple[str, ...]
    staged_recipes: dict[str, dict[str, str]]
    inherited_verify_dex_checksum: bool | None = None


def check_unrepaired_dex_dump_prefix(
    prefix: bytes,
    total_size: int,
    display_path: str,
) -> None:
    """Fast-fail if bytes [0x28:0x2C] hold DEX ENDIAN_CONSTANT while magic [0x00:0x04] is corrupt/zeroed."""
    if total_size < 0x2C or len(prefix) < 0x2C:
        return
    if prefix.startswith(b"dex\n") or prefix.startswith(b"dey\n"):
        return
    endian_slice = prefix[0x28:0x2C]
    if endian_slice == _DEX_ENDIAN_LE:
        raise UnrepairedDexDumpError(
            display_path,
            prefix[:8].hex(),
            "0x12345678",
        )
    if endian_slice == _DEX_ENDIAN_BE:
        raise UnrepairedDexDumpError(
            display_path,
            prefix[:8].hex(),
            "0x78563412",
        )


def check_file_for_unrepaired_dex_dump(path: Path, display_label: str | None = None) -> bytes:
    """Read up to 512 header bytes, reject unrepaired raw DEX dumps, and return the prefix."""
    label = display_label or str(path)
    try:
        size = path.stat().st_size
        with path.open("rb") as handle:
            prefix = handle.read(512)
    except OSError as error:
        raise ValueError(f"input file could not be read: {label}") from error
    if size == 0 or not prefix:
        raise ValueError(f"input file is empty: {label}")
    check_unrepaired_dex_dump_prefix(prefix, size, label)
    return prefix


def normalize_nested_entry_path(raw_entry: str) -> str:
    """Validate an archive-internal relative entry path and reject any traversal segments."""
    if not isinstance(raw_entry, str) or not raw_entry.strip() or "\x00" in raw_entry:
        raise NestedArchiveError(
            "invalid_params",
            "nested_archive_paths entries must be non-empty strings",
        )
    cleaned = raw_entry.strip().replace("\\", "/")
    if cleaned.startswith("/") or re.match(r"^[A-Za-z]:", cleaned):
        raise NestedArchiveError(
            "invalid_nested_archive_path",
            f"nested_archive_paths entry must be archive-relative, not an absolute path: '{raw_entry}'",
            {"entry_path": raw_entry},
        )
    parts = [part for part in PurePosixPath(cleaned).parts if part not in {"", "."}]
    if not parts or any(part == ".." for part in parts):
        raise NestedArchiveError(
            "invalid_nested_archive_path",
            f"nested_archive_paths entry contains illegal path traversal segment '..': '{raw_entry}'",
            {"entry_path": raw_entry},
        )
    return "/".join(parts)


def _sanitize_stem(raw_name: str) -> str:
    base = Path(raw_name).name
    dot = base.rfind(".")
    stem = base[:dot] if dot > 0 else base
    cleaned = _SAFE_STEM_RE.sub("_", stem).strip("._-")
    return (cleaned[:48] if cleaned else "staged")


def _infer_normalized_extension(raw_name: str, prefix: bytes, file_path: Path | None = None) -> str:
    suffix = Path(raw_name).suffix.lower()
    if suffix in _STANDARD_JADX_EXTENSIONS and suffix != ".jadx":
        return suffix
    if prefix.startswith(b"dex\n") or prefix.startswith(b"dey\n"):
        return ".dex"
    if prefix.startswith((b"PK\x03\x04", b"PK\x05\x06", b"PK\x07\x08")):
        if file_path is not None:
            try:
                with zipfile.ZipFile(file_path) as zf:
                    names = zf.namelist()
                    if "AndroidManifest.xml" in names or any(n.endswith(".dex") for n in names):
                        return ".apk"
                    if any(n.endswith(".class") for n in names):
                        return ".jar"
            except zipfile.BadZipFile:
                pass
        return ".zip"
    if prefix.startswith(b"\xca\xfe\xba\xbe"):
        return ".class"
    return suffix or ".bin"


def _ensure_staged_dir(staged_root: Path) -> Path:
    staged_root.mkdir(parents=True, mode=0o700, exist_ok=True)
    try:
        staged_root.chmod(0o700)
    except OSError:
        pass
    return staged_root


def _stage_host_file_if_nonstandard_ext(
    host_file: Path,
    prefix: bytes,
    staged_root: Path,
    recipes_out: dict[str, dict[str, str]],
) -> Path:
    """Normalize valid 'dex\\n' or 'PK' inputs carrying non-standard extensions (e.g. .bin/.dat)."""
    suffix = host_file.suffix.lower()
    if suffix in _STANDARD_JADX_EXTENSIONS:
        return host_file
    if not (
        prefix.startswith((b"dex\n", b"dey\n"))
        or prefix.startswith((b"PK\x03\x04", b"PK\x05\x06", b"PK\x07\x08"))
    ):
        return host_file

    norm_ext = _infer_normalized_extension(host_file.name, prefix, host_file)
    hasher = hashlib.sha256()
    with host_file.open("rb") as src:
        while chunk := src.read(_STREAM_CHUNK_BYTES):
            hasher.update(chunk)
    digest = hasher.hexdigest()

    bucket = _ensure_staged_dir(staged_root) / digest[:2]
    bucket.mkdir(parents=True, mode=0o700, exist_ok=True)
    target = (bucket / f"{_sanitize_stem(host_file.name)}-{digest[:16]}{norm_ext}").resolve(strict=False)

    if not target.is_file():
        tmp = bucket / f".tmp-{os.getpid()}-{secrets.token_hex(6)}"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        try:
            with os.fdopen(fd, "wb", closefd=True) as out_f, host_file.open("rb") as in_f:
                while chunk := in_f.read(_STREAM_CHUNK_BYTES):
                    out_f.write(chunk)
                out_f.flush()
                os.fsync(out_f.fileno())
            os.replace(tmp, target)
            target.chmod(0o600)
        finally:
            tmp.unlink(missing_ok=True)

    resolved_target = target.resolve(strict=True)
    recipes_out[str(resolved_target)] = {
        "kind": "normalized_copy",
        "source": str(host_file),
        "sha256": digest,
    }
    return resolved_target


def _extract_nested_entry_to_cache(
    container_archives: Sequence[Path],
    entry_path: str,
    staged_root: Path,
    budget_state: list[int],
    recipes_out: dict[str, dict[str, str]],
) -> Path:
    matched_container: Path | None = None
    matched_info: zipfile.ZipInfo | None = None
    candidate_suggestions: list[str] = []

    for archive_path in container_archives:
        if not zipfile.is_zipfile(archive_path):
            continue
        try:
            with zipfile.ZipFile(archive_path) as zf:
                try:
                    info = zf.getinfo(entry_path)
                    if not info.is_dir():
                        matched_container = archive_path
                        matched_info = info
                        break
                except KeyError:
                    target_lower = entry_path.lower()
                    target_name = PurePosixPath(entry_path).name.lower()
                    for name in zf.namelist():
                        if name.endswith("/"):
                            continue
                        low = name.lower()
                        if (
                            low == target_lower
                            or low.endswith("/" + target_name)
                            or (
                                target_name in low
                                and low.endswith((".apk", ".dex", ".jar", ".zip", ".bin", ".dat"))
                            )
                        ):
                            if low == target_lower and matched_container is None:
                                matched_container = archive_path
                                matched_info = zf.getinfo(name)
                                break
                            if len(candidate_suggestions) < 10 and name not in candidate_suggestions:
                                candidate_suggestions.append(name)
                if matched_container is not None:
                    break
        except zipfile.BadZipFile:
            continue

    if matched_container is None or matched_info is None:
        if not any(zipfile.is_zipfile(p) for p in container_archives):
            raise NestedArchiveError(
                "nested_archive_no_container",
                f"Cannot extract nested_archive_paths entry '{entry_path}': primary input is not a ZIP/APK/JAR archive.",
                {"entry_path": entry_path},
            )
        extra: dict[str, Any] = {"entry_path": entry_path}
        if candidate_suggestions:
            extra["suggestions"] = candidate_suggestions
        raise NestedArchiveError(
            "nested_archive_not_found",
            f"Nested archive entry '{entry_path}' was not found in {[p.name for p in container_archives]}"
            + (f" (similar entries: {', '.join(candidate_suggestions[:5])})" if candidate_suggestions else ""),
            extra,
        )

    _ensure_staged_dir(staged_root)
    tmp = staged_root / f".extract-{os.getpid()}-{secrets.token_hex(8)}.tmp"
    hasher = hashlib.sha256()
    entry_bytes = 0
    prefix_chunks: list[bytes] = []
    prefix_len = 0

    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with zipfile.ZipFile(matched_container) as zf:
            with zf.open(matched_info, "r") as stream, os.fdopen(fd, "wb", closefd=True) as out_f:
                while True:
                    chunk = stream.read(_STREAM_CHUNK_BYTES)
                    if not chunk:
                        break
                    entry_bytes += len(chunk)
                    budget_state[0] += len(chunk)
                    if entry_bytes > MAX_NESTED_ENTRY_BYTES:
                        raise NestedArchiveError(
                            "nested_archive_size_exceeded",
                            f"Nested entry '{entry_path}' exceeded per-entry uncompressed budget ({MAX_NESTED_ENTRY_BYTES} bytes).",
                            {
                                "entry_path": entry_path,
                                "max_entry_bytes": MAX_NESTED_ENTRY_BYTES,
                            },
                        )
                    if budget_state[0] > MAX_TOTAL_NESTED_BYTES:
                        raise NestedArchiveError(
                            "nested_archive_size_exceeded",
                            f"Cumulative nested_archive_paths extraction exceeded total budget ({MAX_TOTAL_NESTED_BYTES} bytes).",
                            {
                                "entry_path": entry_path,
                                "max_total_bytes": MAX_TOTAL_NESTED_BYTES,
                            },
                        )
                    if prefix_len < 512:
                        take = chunk[: 512 - prefix_len]
                        prefix_chunks.append(take)
                        prefix_len += len(take)
                    hasher.update(chunk)
                    out_f.write(chunk)
                out_f.flush()
                os.fsync(out_f.fileno())

        if entry_bytes == 0:
            raise NestedArchiveError(
                "invalid_nested_archive_path",
                f"Nested archive entry '{entry_path}' is empty (0 bytes).",
                {"entry_path": entry_path},
            )

        prefix = b"".join(prefix_chunks)
        check_unrepaired_dex_dump_prefix(
            prefix,
            entry_bytes,
            f"{matched_container}!/{matched_info.filename}",
        )
        norm_ext = _infer_normalized_extension(matched_info.filename, prefix, tmp)
        digest = hasher.hexdigest()

        bucket = staged_root / digest[:2]
        bucket.mkdir(parents=True, mode=0o700, exist_ok=True)
        final_path = (
            bucket / f"{_sanitize_stem(matched_info.filename)}-{digest[:16]}{norm_ext}"
        ).resolve(strict=False)
        if final_path.is_file():
            tmp.unlink(missing_ok=True)
        else:
            os.replace(tmp, final_path)
            final_path.chmod(0o600)

        resolved_final = final_path.resolve(strict=True)
        recipes_out[str(resolved_final)] = {
            "kind": "nested_archive",
            "container": str(matched_container),
            "entry": matched_info.filename,
            "sha256": digest,
        }
        return resolved_final
    finally:
        tmp.unlink(missing_ok=True)


def _inspect_and_rematerialize_jadx_project(
    project_path: Path,
    staged_root: Path,
) -> tuple[list[Path], dict[str, dict[str, str]], bool | None]:
    """Resolve .jadx project input files, re-materialize missing staged entries if recipes exist, and inspect options."""
    try:
        size = project_path.stat().st_size
    except OSError as error:
        raise ValueError("input .jadx project file could not be read") from error
    if size == 0:
        raise ValueError("input .jadx project file is empty")
    if size > 32 * 1024 * 1024:
        raise ValueError("input .jadx project file is unexpectedly large")

    try:
        payload = json.loads(project_path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as error:
        raise ValueError("input .jadx file is not valid UTF-8 JSON") from error
    if not isinstance(payload, dict):
        raise ValueError("input .jadx file root must be a JSON object")

    raw_files = payload.get("files")
    if not isinstance(raw_files, list) or not raw_files:
        raise ValueError("input .jadx project file contains no input files")

    plugin_opts = payload.get("pluginOptions")
    inherited_verify: bool | None = None
    existing_recipes: dict[str, dict[str, str]] = {}
    if isinstance(plugin_opts, dict):
        raw_verify = plugin_opts.get(DEX_VERIFY_CHECKSUM_PLUGIN_KEY)
        if isinstance(raw_verify, str):
            low = raw_verify.strip().lower()
            if low in {"yes", "true"}:
                inherited_verify = True
            elif low in {"no", "false"}:
                inherited_verify = False
        raw_recipes = plugin_opts.get(STAGED_RECIPES_PLUGIN_KEY)
        if isinstance(raw_recipes, str) and raw_recipes.strip():
            try:
                parsed_recipes = json.loads(raw_recipes)
                if isinstance(parsed_recipes, dict):
                    for key, val in parsed_recipes.items():
                        if isinstance(key, str) and isinstance(val, dict):
                            existing_recipes[key] = {
                                str(rk): str(rv)
                                for rk, rv in val.items()
                                if isinstance(rk, str) and isinstance(rv, str)
                            }
            except json.JSONDecodeError:
                pass

    base_dir = project_path.parent
    resolved_files: list[Path] = []
    budget = [0]

    for item in raw_files:
        if not isinstance(item, str) or not item.strip():
            continue
        candidate = Path(item)
        resolved = candidate if candidate.is_absolute() else (base_dir / candidate)
        normalized_key = str(resolved.resolve(strict=False))
        if not resolved.is_file():
            recipe = existing_recipes.get(normalized_key) or existing_recipes.get(item)
            if recipe is not None:
                _rematerialize_from_recipe(Path(normalized_key), recipe, staged_root, budget)
        if not resolved.is_file():
            raise ValueError(f"Input file referenced by .jadx project does not exist: {resolved}")
        canonical_member = resolved.resolve(strict=True)
        check_file_for_unrepaired_dex_dump(canonical_member)
        resolved_files.append(canonical_member)

    if not resolved_files:
        raise ValueError("input .jadx project file resolved no valid input files")
    return resolved_files, existing_recipes, inherited_verify


def _rematerialize_from_recipe(
    target_path: Path,
    recipe: dict[str, str],
    staged_root: Path,
    budget_state: list[int],
) -> None:
    """Re-create a missing content-addressed staged file if its source container still exists and matches SHA-256."""
    staged_root_resolved = _ensure_staged_dir(staged_root).resolve(strict=False)
    target_resolved = target_path.resolve(strict=False)
    # Only re-materialize inside the managed staged_inputs_dir tree for safety.
    if staged_root_resolved not in target_resolved.parents:
        return

    kind = recipe.get("kind")
    expected_sha = recipe.get("sha256")
    temp_recipes: dict[str, dict[str, str]] = {}

    if kind == "nested_archive":
        container_str = recipe.get("container")
        entry_str = recipe.get("entry")
        if not container_str or not entry_str:
            return
        container = Path(container_str)
        if not container.is_file():
            return
        rebuilt = _extract_nested_entry_to_cache(
            [container.resolve(strict=True)],
            normalize_nested_entry_path(entry_str),
            staged_root_resolved,
            budget_state,
            temp_recipes,
        )
        if expected_sha and temp_recipes.get(str(rebuilt), {}).get("sha256") != expected_sha:
            rebuilt.unlink(missing_ok=True)
    elif kind == "normalized_copy":
        source_str = recipe.get("source")
        if not source_str:
            return
        source = Path(source_str)
        if not source.is_file():
            return
        canonical_src = source.resolve(strict=True)
        prefix = check_file_for_unrepaired_dex_dump(canonical_src)
        rebuilt = _stage_host_file_if_nonstandard_ext(
            canonical_src,
            prefix,
            staged_root_resolved,
            temp_recipes,
        )
        if expected_sha and temp_recipes.get(str(rebuilt), {}).get("sha256") != expected_sha:
            rebuilt.unlink(missing_ok=True)


def prepare_workspace_inputs(
    raw_input_path: str,
    raw_additional_inputs: Sequence[str] | None,
    raw_nested_archive_paths: Sequence[str] | None,
    staged_inputs_dir: Path,
) -> PreparedWorkspaceInputs:
    """Validate primary + additional + nested inputs, detect unrepaired DEX dumps, and stage nested archives."""
    primary_candidate = Path(raw_input_path).expanduser()
    if not primary_candidate.is_absolute():
        raise ValueError("input_path must be an absolute path")
    try:
        canonical_primary = primary_candidate.resolve(strict=True)
    except (OSError, RuntimeError) as error:
        raise ValueError("input path does not exist") from error
    if not canonical_primary.is_file():
        raise ValueError("input path must be a regular file")
    if not os.access(canonical_primary, os.R_OK):
        raise ValueError("input path is not readable")

    is_project = canonical_primary.suffix.lower() == ".jadx"
    recipes: dict[str, dict[str, str]] = {}
    reserved_set: list[Path] = [canonical_primary]
    binary_inputs: list[Path] = []
    container_archives: list[Path] = []
    inherited_verify: bool | None = None

    if is_project:
        project_files, inherited_recipes, inherited_verify = _inspect_and_rematerialize_jadx_project(
            canonical_primary,
            staged_inputs_dir,
        )
        recipes.update(inherited_recipes)
        for member in project_files:
            if member not in reserved_set:
                reserved_set.append(member)
            if member not in binary_inputs:
                binary_inputs.append(member)
            if zipfile.is_zipfile(member) and member not in container_archives:
                container_archives.append(member)
    else:
        check_file_for_unrepaired_dex_dump(canonical_primary)
        binary_inputs.append(canonical_primary)
        if zipfile.is_zipfile(canonical_primary):
            container_archives.append(canonical_primary)

    extra_for_worker: list[Path] = []
    canonical_additional_strs: list[str] = []

    if raw_additional_inputs:
        if len(raw_additional_inputs) > MAX_ADDITIONAL_INPUTS:
            raise ValueError(f"additional_inputs may contain at most {MAX_ADDITIONAL_INPUTS} paths")
        for item in raw_additional_inputs:
            if not isinstance(item, str) or not item.strip() or "\x00" in item:
                raise ValueError("additional_inputs entries must be non-empty absolute paths")
            cand = Path(item).expanduser()
            if not cand.is_absolute():
                raise ValueError(f"additional_inputs entry must be an absolute path: '{item}'")
            try:
                canonical_extra = cand.resolve(strict=True)
            except (OSError, RuntimeError) as error:
                raise ValueError(f"additional_inputs path does not exist: '{item}'") from error
            if not canonical_extra.is_file():
                raise ValueError(f"additional_inputs path must be a regular file: '{item}'")
            if not os.access(canonical_extra, os.R_OK):
                raise ValueError(f"additional_inputs path is not readable: '{item}'")
            if canonical_extra.suffix.lower() == ".jadx":
                raise ValueError(
                    "additional_inputs cannot contain a .jadx project file (pass the .jadx project as input_path and binary inputs in additional_inputs)"
                )
            prefix = check_file_for_unrepaired_dex_dump(canonical_extra)
            if canonical_extra not in reserved_set:
                reserved_set.append(canonical_extra)
            canonical_additional_strs.append(str(canonical_extra))
            if zipfile.is_zipfile(canonical_extra) and canonical_extra not in container_archives:
                container_archives.append(canonical_extra)

            effective_extra = _stage_host_file_if_nonstandard_ext(
                canonical_extra,
                prefix,
                staged_inputs_dir,
                recipes,
            )
            if effective_extra not in reserved_set:
                reserved_set.append(effective_extra)
            if effective_extra not in binary_inputs:
                binary_inputs.append(effective_extra)
            if effective_extra != canonical_primary and effective_extra not in extra_for_worker:
                extra_for_worker.append(effective_extra)

    normalized_nested: list[str] = []
    if raw_nested_archive_paths:
        if len(raw_nested_archive_paths) > MAX_NESTED_ARCHIVE_PATHS:
            raise ValueError(
                f"nested_archive_paths may contain at most {MAX_NESTED_ARCHIVE_PATHS} entries"
            )
        budget = [0]
        for raw_entry in raw_nested_archive_paths:
            norm_entry = normalize_nested_entry_path(raw_entry)
            if norm_entry in normalized_nested:
                continue
            normalized_nested.append(norm_entry)
            staged_nested = _extract_nested_entry_to_cache(
                container_archives,
                norm_entry,
                staged_inputs_dir,
                budget,
                recipes,
            )
            if staged_nested not in reserved_set:
                reserved_set.append(staged_nested)
            if staged_nested not in binary_inputs:
                binary_inputs.append(staged_nested)
            if staged_nested not in extra_for_worker:
                extra_for_worker.append(staged_nested)

    return PreparedWorkspaceInputs(
        primary_input=canonical_primary,
        extra_inputs=tuple(extra_for_worker),
        all_reserved_inputs=tuple(reserved_set),
        binary_inputs=tuple(binary_inputs),
        canonical_additional_inputs=tuple(canonical_additional_strs),
        normalized_nested_paths=tuple(normalized_nested),
        staged_recipes=recipes,
        inherited_verify_dex_checksum=inherited_verify,
    )


_SMALL_ZIP_ENTRY_PROBE_CAP = 256


def _describe_logical_path(path: Path, recipes: dict[str, dict[str, str]]) -> tuple[str, dict[str, str] | None]:
    recipe = recipes.get(str(path))
    if not recipe:
        return str(path), None
    kind = recipe.get("kind")
    if kind == "nested_archive" and recipe.get("container") and recipe.get("entry"):
        return f"{recipe['container']}!/{recipe['entry']}", recipe
    if kind == "normalized_copy" and recipe.get("source"):
        return recipe["source"], recipe
    return str(path), recipe


def _verify_standalone_dex_file(
    dex_path: Path,
    prefix: bytes,
    display_path: str,
    origin: dict[str, str] | None,
) -> None:
    actual_size = dex_path.stat().st_size
    if actual_size < 36 or len(prefix) < 36:
        raise DexChecksumMismatchError(
            display_path,
            f"DEX file '{display_path}' is truncated ({actual_size} bytes < 36-byte DEX header).",
            origin=origin,
        )

    (header_size,) = struct.unpack_from("<I", prefix, 36) if len(prefix) >= 40 else (0,)
    sub_offsets: list[int] = []
    with dex_path.open("rb") as fh:
        if len(prefix) >= 120 and header_size >= 120:
            (first_len,) = struct.unpack_from("<I", prefix, 32)
            (container_size,) = struct.unpack_from("<I", prefix, 112)
            limit = min(container_size, actual_size)
            start = 0
            end = first_len
            while True:
                sub_offsets.append(start)
                start = end
                if start >= limit:
                    break
                if start + 36 > actual_size:
                    raise DexChecksumMismatchError(
                        display_path,
                        f"DEX v41 container '{display_path}' has a truncated sub-DEX header at offset 0x{start:x}.",
                        origin=origin,
                    )
                fh.seek(start)
                sub_hdr = fh.read(36)
                (next_len,) = struct.unpack_from("<I", sub_hdr, 32)
                if next_len < 36:
                    raise DexChecksumMismatchError(
                        display_path,
                        f"DEX v41 container '{display_path}' has invalid sub-DEX file_size={next_len} at offset 0x{start:x}.",
                        origin=origin,
                    )
                end = start + next_len
        else:
            sub_offsets.append(0)

        for offset in sub_offsets:
            if offset + 36 > actual_size:
                raise DexChecksumMismatchError(
                    display_path,
                    f"DEX header at offset 0x{offset:x} in '{display_path}' is truncated.",
                    origin=origin,
                )
            fh.seek(offset)
            hdr = fh.read(36)
            (expected_checksum,) = struct.unpack_from("<I", hdr, 8)
            (declared_len,) = struct.unpack_from("<I", hdr, 32)
            if declared_len < 36 or offset + declared_len > actual_size:
                raise DexChecksumMismatchError(
                    display_path,
                    f"DEX file '{display_path}' declared file_size={declared_len} exceeds actual size={actual_size - offset}.",
                    origin=origin,
                )
            fh.seek(offset + 12)
            remaining = declared_len - 12
            adler = 1
            while remaining > 0:
                chunk = fh.read(min(_STREAM_CHUNK_BYTES, remaining))
                if not chunk:
                    raise DexChecksumMismatchError(
                        display_path,
                        f"Unexpected EOF while verifying DEX Adler32 checksum in '{display_path}'.",
                        origin=origin,
                    )
                adler = zlib.adler32(chunk, adler)
                remaining -= len(chunk)
            calculated = adler & 0xFFFFFFFF
            if calculated != expected_checksum:
                exp_hex = f"0x{expected_checksum:08x}"
                calc_hex = f"0x{calculated:08x}"
                raise DexChecksumMismatchError(
                    display_path,
                    f"DEX Adler32 checksum mismatch in '{display_path}': header expected {exp_hex}, "
                    f"calculated {calc_hex} (pass verify_dex_checksum=false to load repaired DEX files with stale Adler32 headers).",
                    expected_checksum_hex=exp_hex,
                    calculated_checksum_hex=calc_hex,
                    origin=origin,
                )


def _verify_zip_dex_entries(
    archive_path: Path,
    display_path: str,
    origin: dict[str, str] | None,
) -> None:
    try:
        zf = zipfile.ZipFile(archive_path)
    except zipfile.BadZipFile:
        return

    with zf:
        infos = [info for info in zf.infolist() if not info.is_dir()]
        probe_all = len(infos) <= _SMALL_ZIP_ENTRY_PROBE_CAP
        for info in infos:
            entry_name = info.filename
            is_named_dex = entry_name.lower().endswith(".dex")
            if not is_named_dex and not probe_all:
                continue
            with zf.open(info, "r") as stream:
                hdr = stream.read(120)
                if not hdr.startswith(b"dex\n"):
                    continue
                entry_label = f"{display_path}!/{entry_name}"
                if len(hdr) < 36:
                    raise DexChecksumMismatchError(
                        display_path,
                        f"Truncated DEX entry '{entry_label}' ({len(hdr)} bytes < 36-byte DEX header).",
                        zip_entry=entry_name,
                        origin=origin,
                    )
                (header_size,) = struct.unpack_from("<I", hdr, 36) if len(hdr) >= 40 else (0,)
                if len(hdr) >= 120 and header_size >= 120:
                    data = hdr + stream.read()
                    (first_len,) = struct.unpack_from("<I", data, 32)
                    (container_size,) = struct.unpack_from("<I", data, 112)
                    limit = min(container_size, len(data))
                    start = 0
                    end = first_len
                    while True:
                        if start + 36 > len(data):
                            raise DexChecksumMismatchError(
                                display_path,
                                f"Truncated DEX v41 sub-DEX header in '{entry_label}' at offset 0x{start:x}.",
                                zip_entry=entry_name,
                                origin=origin,
                            )
                        (expected_checksum,) = struct.unpack_from("<I", data, start + 8)
                        (sub_len,) = struct.unpack_from("<I", data, start + 32)
                        if sub_len < 36 or start + sub_len > len(data):
                            raise DexChecksumMismatchError(
                                display_path,
                                f"Truncated DEX v41 sub-DEX body in '{entry_label}' at offset 0x{start:x}.",
                                zip_entry=entry_name,
                                origin=origin,
                            )
                        calculated = zlib.adler32(memoryview(data)[start + 12 : start + sub_len]) & 0xFFFFFFFF
                        if calculated != expected_checksum:
                            exp_hex = f"0x{expected_checksum:08x}"
                            calc_hex = f"0x{calculated:08x}"
                            raise DexChecksumMismatchError(
                                display_path,
                                f"DEX Adler32 checksum mismatch in '{entry_label}': header expected {exp_hex}, "
                                f"calculated {calc_hex} (pass verify_dex_checksum=false to load repaired DEX files with stale Adler32 headers).",
                                expected_checksum_hex=exp_hex,
                                calculated_checksum_hex=calc_hex,
                                zip_entry=entry_name,
                                origin=origin,
                            )
                        start = end
                        if start >= limit:
                            break
                        if start + 36 > len(data):
                            raise DexChecksumMismatchError(
                                display_path,
                                f"Truncated DEX v41 sub-DEX header in '{entry_label}' at offset 0x{start:x}.",
                                zip_entry=entry_name,
                                origin=origin,
                            )
                        (next_len,) = struct.unpack_from("<I", data, start + 32)
                        end = start + next_len
                    continue

                (expected_checksum,) = struct.unpack_from("<I", hdr, 8)
                (declared_len,) = struct.unpack_from("<I", hdr, 32)
                if declared_len < 36:
                    raise DexChecksumMismatchError(
                        display_path,
                        f"Invalid DEX file_size={declared_len} in '{entry_label}'.",
                        zip_entry=entry_name,
                        origin=origin,
                    )
                initial_payload = hdr[12 : min(len(hdr), declared_len)]
                adler = zlib.adler32(initial_payload, 1)
                remaining = (declared_len - 12) - len(initial_payload)
                while remaining > 0:
                    chunk = stream.read(min(_STREAM_CHUNK_BYTES, remaining))
                    if not chunk:
                        raise DexChecksumMismatchError(
                            display_path,
                            f"Truncated DEX entry '{entry_label}' (declared file_size={declared_len}).",
                            zip_entry=entry_name,
                            origin=origin,
                        )
                    adler = zlib.adler32(chunk, adler)
                    remaining -= len(chunk)
                calculated = adler & 0xFFFFFFFF
                if calculated != expected_checksum:
                    exp_hex = f"0x{expected_checksum:08x}"
                    calc_hex = f"0x{calculated:08x}"
                    raise DexChecksumMismatchError(
                        display_path,
                        f"DEX Adler32 checksum mismatch in '{entry_label}': header expected {exp_hex}, "
                        f"calculated {calc_hex} (pass verify_dex_checksum=false to load repaired DEX files with stale Adler32 headers).",
                        expected_checksum_hex=exp_hex,
                        calculated_checksum_hex=calc_hex,
                        zip_entry=entry_name,
                        origin=origin,
                    )


def verify_workspace_dex_checksums(prepared: PreparedWorkspaceInputs) -> None:
    """Strictly verify DEX Adler32 checksums across all binary inputs before spawning a Worker."""
    for binary_path in prepared.binary_inputs:
        if not binary_path.is_file():
            continue
        display_path, origin = _describe_logical_path(binary_path, prepared.staged_recipes)
        with binary_path.open("rb") as fh:
            prefix = fh.read(120)
        if prefix.startswith(b"dex\n"):
            _verify_standalone_dex_file(binary_path, prefix, display_path, origin)
        elif prefix.startswith((b"PK\x03\x04", b"PK\x05\x06", b"PK\x07\x08")) or zipfile.is_zipfile(binary_path):
            _verify_zip_dex_entries(binary_path, display_path, origin)
