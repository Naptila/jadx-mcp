"""Client-compatible MCP tool result rendering."""

from __future__ import annotations

import json
from typing import Any

import mcp.types as types


_FALLBACK_HEADING = "MCP structured result (JSON):"


def expose_structured_content(
    tool_name: str,
    result: types.CallToolResult,
    *,
    enabled: bool = True,
) -> types.CallToolResult:
    """Optionally mirror structured data for clients that hide typed results."""
    if not enabled:
        return result
    structured = result.structuredContent
    if not structured or _already_exposed(result.content):
        return result
    fallback = types.TextContent(
        type="text",
        text=_render_structured_content(tool_name, structured),
    )
    return result.model_copy(
        update={"content": [*result.content, fallback]},
        deep=True,
    )


def _already_exposed(content: list[types.ContentBlock]) -> bool:
    return any(
        isinstance(item, types.TextContent)
        and item.text.startswith(_FALLBACK_HEADING)
        for item in content
    )


def _render_structured_content(tool_name: str, structured: dict[str, Any]) -> str:
    if tool_name in {"decompile_class", "decompile_method"} and isinstance(
        structured.get("source"),
        str,
    ):
        metadata = dict(structured)
        source = metadata.pop("source")
        if not source:
            return f"{_FALLBACK_HEADING}\n{_compact_json(metadata)}"
        return (
            f"{_FALLBACK_HEADING}\n{_compact_json(metadata)}\n\n"
            f"Decompiled Java source:\n```java\n{source}\n```"
        )
    if tool_name == "get_class_smali" and isinstance(
        structured.get("smali"),
        str,
    ):
        metadata = dict(structured)
        smali = metadata.pop("smali")
        dialect = metadata.get("assembly_dialect")
        if dialect == "jvm_bytecode":
            return (
                f"{_FALLBACK_HEADING}\n{_compact_json(metadata)}\n\n"
                f"JVM bytecode disassembly:\n```jasmin\n{smali}\n```"
            )
        return (
            f"{_FALLBACK_HEADING}\n{_compact_json(metadata)}\n\n"
            f"Dalvik Smali disassembly:\n```smali\n{smali}\n```"
        )
    if tool_name == "get_manifest" and isinstance(
        structured.get("content_text"),
        str,
    ):
        metadata = dict(structured)
        xml_text = metadata.pop("content_text")
        return (
            f"{_FALLBACK_HEADING}\n{_compact_json(metadata)}\n\n"
            f"Decoded AndroidManifest.xml:\n```xml\n{xml_text}\n```"
        )
    if tool_name == "read_resource" and isinstance(
        structured.get("content_text"),
        str,
    ):
        metadata = dict(structured)
        content = metadata.pop("content_text")
        metadata.pop("content_base64", None)
        path = str(metadata.get("path", "resource"))
        fence = "xml" if path.lower().endswith(".xml") else "text"
        return (
            f"{_FALLBACK_HEADING}\n{_compact_json(metadata)}\n\n"
            f"Resource text ({path}):\n```{fence}\n{content}\n```"
        )
    if tool_name == "export_mappings" and isinstance(
        structured.get("content_text"),
        str,
    ):
        metadata = dict(structured)
        content = metadata.pop("content_text")
        mapping_format = metadata.get("format", "unknown")
        return (
            f"{_FALLBACK_HEADING}\n{_compact_json(metadata)}\n\n"
            f"JADX mappings ({mapping_format}):\n```text\n{content}\n```"
        )
    if tool_name == "get_method_cfg" and isinstance(
        structured.get("dot"),
        str,
    ):
        metadata = dict(structured)
        dot_text = metadata.pop("dot")
        return (
            f"{_FALLBACK_HEADING}\n{_compact_json(metadata)}\n\n"
            f"Control-flow graph (DOT):\n```dot\n{dot_text}\n```"
        )
    return f"{_FALLBACK_HEADING}\n{_compact_json(structured)}"


def _compact_json(value: dict[str, Any]) -> str:
    return json.dumps(
        value,
        ensure_ascii=False,
        separators=(",", ":"),
        sort_keys=True,
    )
