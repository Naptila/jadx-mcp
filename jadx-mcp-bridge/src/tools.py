"""Bridge-owned lifecycle tool schemas and fallback bootstrap behavior."""

from __future__ import annotations

from typing import Any

import mcp.types as types

from config import RESPONSE_PROFILES
from results import expose_structured_content
from schema import validate_tool_arguments


def _object_schema(
    properties: dict[str, Any],
    required: list[str] | None = None,
) -> dict[str, Any]:
    schema: dict[str, Any] = {
        "type": "object",
        "properties": properties,
        "additionalProperties": False,
    }
    if required:
        schema["required"] = required
    return schema


LIFECYCLE_TOOLS = (
    types.Tool(
        name="jadx_open",
        description=(
            "Open an APK, DEX, JAR, AAR, AAB, XAPK, APKS, APKM, Smali, .class, or "
            "JADX GUI .jadx project file in a new isolated headless JADX Worker session "
            "(supports additional_inputs, nested_archive_paths, repaired DEX files, and pipeline toggles)."
        ),
        inputSchema=_object_schema(
            {
                "input_path": {
                    "type": "string",
                    "minLength": 1,
                    "description": (
                        "Absolute path to the target binary/archive or .jadx project file."
                    ),
                },
                "additional_inputs": {
                    "type": "array",
                    "items": {"type": "string", "minLength": 1},
                    "maxItems": 64,
                    "description": (
                        "Optional list of additional absolute host file paths (e.g. unpacked & repaired .dex files, "
                        "split APKs, or patch JARs) merged into the unified workspace (and persisted on .jadx save) [maxItems: 64]."
                    ),
                },
                "nested_archive_paths": {
                    "type": "array",
                    "items": {"type": "string", "minLength": 1},
                    "maxItems": 64,
                    "description": (
                        "Optional list of archive-internal relative entry paths (e.g. 'assets/gbsdk.plugin.datalink.apk' "
                        "or inner .jar/.dex/.zip/decrypted .bin) safely extracted into persistent content-addressed staging "
                        "and mounted in the unified workspace [maxItems: 64]."
                    ),
                },
                "verify_dex_checksum": {
                    "type": "boolean",
                    "default": False,
                    "description": (
                        "Verify DEX Adler32 header checksums on load; defaults to false so externally unpacked & repaired "
                        ".dex files with stale Adler32 headers load cleanly [default: false]."
                    ),
                },
                "deobfuscate": {
                    "type": "boolean",
                    "default": False,
                    "description": "Enable JADX automatic identifier deobfuscation on load [default: false].",
                },
                "deobf_min_len": {
                    "type": "integer",
                    "minimum": 0,
                    "maximum": 256,
                    "default": 3,
                    "description": "Minimum identifier length before JADX auto-deobfuscator renames it [range: 0..256, default: 3].",
                },
                "deobf_max_len": {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 512,
                    "default": 64,
                    "description": "Maximum identifier length before JADX auto-deobfuscator renames it [range: 1..512, default: 64].",
                },
                "decompilation_mode": {
                    "type": "string",
                    "enum": ["auto", "restructure", "simple", "fallback"],
                    "default": "auto",
                    "description": "Default JADX decompilation mode for this session [allowed: auto, restructure, simple, fallback; default: auto].",
                },
                "show_inconsistent_code": {
                    "type": "boolean",
                    "default": True,
                    "description": "Emit best-effort inconsistent code when control-flow restructuring partially fails [default: true].",
                },
                "replace_consts": {
                    "type": "boolean",
                    "default": True,
                    "description": "Replace literal values with matching R.* and static final constants [default: true].",
                },
                "inline_methods": {
                    "type": "boolean",
                    "default": True,
                    "description": "Inline synthetic accessors and $r8$lambda$ helper methods [default: true].",
                },
                "inline_anonymous": {
                    "type": "boolean",
                    "default": True,
                    "description": "Inline anonymous and D8 $$ExternalSyntheticLambda classes [default: true].",
                },
                "autosave_path": {
                    "type": "string",
                    "minLength": 1,
                    "description": (
                        "Optional absolute .jadx project destination for saving renames and comments."
                    ),
                },
                "idle_ttl_sec": {
                    "type": "integer",
                    "minimum": 0,
                    "maximum": 604800,
                    "description": (
                        "Optional per-session idle timeout in seconds (0 disables idle expiration) [range: 0..604800]."
                    ),
                },
            },
            ["input_path"],
        ),
    ),
    types.Tool(
        name="jadx_save",
        description=(
            "Atomically save session renames, comments, and input references to a "
            "JADX GUI-compatible .jadx project file. Omitting output_path writes "
            "to the session's managed autosave_path and never mutates input_path."
        ),
        inputSchema=_object_schema(
            {
                "database": {
                    "type": "string",
                    "minLength": 1,
                    "description": "Opaque session ID returned by jadx_open [minLength: 1].",
                },
                "output_path": {
                    "type": "string",
                    "minLength": 1,
                    "description": (
                        "Optional absolute .jadx destination path. If omitted, writes "
                        "to the session's managed autosave_path."
                    ),
                },
                "overwrite": {
                    "type": "boolean",
                    "default": False,
                    "description": (
                        "Allow replacing an existing explicit .jadx output_path "
                        "(never allows overwriting input_path) [default: false]."
                    ),
                },
            },
            ["database"],
        ),
    ),
    types.Tool(
        name="jadx_close",
        description=(
            "Close a JADX session; omitted save automatically persists dirty "
            "(renamed/commented) sessions to output_path or managed autosave_path "
            "(.jadx) without modifying input_path. Pass save=true to force save "
            "or save=false to discard."
        ),
        inputSchema=_object_schema(
            {
                "database": {
                    "type": "string",
                    "minLength": 1,
                    "description": "Opaque session ID returned by jadx_open [minLength: 1].",
                },
                "save": {
                    "type": "boolean",
                    "description": (
                        "Explicitly save (true) or discard (false). Omit to "
                        "auto-save dirty sessions to output_path or managed autosave_path."
                    ),
                },
                "output_path": {
                    "type": "string",
                    "minLength": 1,
                    "description": (
                        "Optional absolute .jadx destination path when saving on close."
                    ),
                },
            },
            ["database"],
        ),
    ),
    types.Tool(
        name="jadx_list",
        description=(
            "List open, starting, and recently terminated JADX sessions, slot capacity, "
            "and runtime deadlines without exposing bearer tokens."
        ),
        inputSchema=_object_schema(
            {
                "clear_terminated": {
                    "type": "boolean",
                    "default": False,
                    "description": (
                        "Clear retained terminated_sessions diagnostic tombstones after "
                        "returning or before listing [default: false]."
                    ),
                },
            }
        ),
    ),
    types.Tool(
        name="set_idle_ttl",
        description="Update the idle timeout for one JADX session (0 disables idle expiration).",
        inputSchema=_object_schema(
            {
                "database": {
                    "type": "string",
                    "minLength": 1,
                    "description": "Opaque session ID returned by jadx_open [minLength: 1].",
                },
                "idle_ttl_sec": {
                    "type": "integer",
                    "minimum": 0,
                    "maximum": 604800,
                    "description": "Idle timeout in seconds; pass 0 to disable idle expiration [range: 0..604800].",
                },
            },
            ["database", "idle_ttl_sec"],
        ),
    ),
)

_LIFECYCLE_BY_NAME = {tool.name: tool for tool in LIFECYCLE_TOOLS}


class LifecycleToolService:
    """Dispatch Bridge-owned lifecycle tools when no JADX runtime is configured."""

    def __init__(
        self,
        response_profile: str = "compact",
        config_error: str | None = None,
    ) -> None:
        if response_profile not in RESPONSE_PROFILES:
            choices = ", ".join(sorted(RESPONSE_PROFILES))
            raise ValueError(f"response_profile must be one of: {choices}")
        self._response_profile = response_profile
        self._config_error = config_error

    @property
    def definitions(self) -> tuple[types.Tool, ...]:
        return LIFECYCLE_TOOLS

    async def list_tools(self) -> list[types.Tool]:
        return [tool.model_copy(deep=True) for tool in LIFECYCLE_TOOLS]

    async def call(self, name: str, arguments: dict[str, Any]) -> types.CallToolResult:
        tool_def = _LIFECYCLE_BY_NAME.get(name)
        if tool_def is not None:
            validation_err = validate_tool_arguments(tool_def, arguments)
            if validation_err is not None:
                return expose_structured_content(
                    name,
                    validation_err,
                    enabled=self._response_profile == "legacy",
                )

        detail = (
            f"JADX backend is not configured: {self._config_error}"
            if self._config_error
            else "The JADX session backend is not configured."
        )
        if name == "jadx_list":
            structured: dict[str, Any] = {"sessions": [], "configured": False}
            if self._config_error:
                structured["configuration_error"] = self._config_error
            result = types.CallToolResult(
                content=[
                    types.TextContent(
                        type="text",
                        text=f"No JADX sessions are open ({detail})",
                    )
                ],
                structuredContent=structured,
                isError=False,
            )
        elif tool_def is not None:
            result = types.CallToolResult(
                content=[types.TextContent(type="text", text=detail)],
                structuredContent={
                    "error": "backend_not_configured",
                    "message": detail,
                },
                isError=True,
            )
        else:
            result = types.CallToolResult(
                content=[types.TextContent(type="text", text=f"Unknown tool: {name}")],
                structuredContent={
                    "error": "unknown_tool",
                    "message": f"Unknown tool: {name}",
                },
                isError=True,
            )
        return expose_structured_content(
            name,
            result,
            enabled=self._response_profile == "legacy",
        )

    async def close(self) -> None:
        return None

    async def run_background(self) -> None:
        return None

    def begin_shutdown(self) -> None:
        return None
