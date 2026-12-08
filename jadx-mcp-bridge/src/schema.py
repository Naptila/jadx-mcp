"""Stable MCP tool-catalog primitives and normalized JSON Schema input validation."""

from __future__ import annotations

import hashlib
import json
from collections.abc import Iterable
from copy import deepcopy
from typing import Any

import jsonschema
import mcp.types as types


INTERNAL_METHOD_NAMES = frozenset(
    {
        "health",
        "save_workspace",
        "cancel_operation",
        "shutdown",
        "tools/list",
        "tools/call",
    }
)


def inject_database(tool: types.Tool) -> types.Tool:
    """Return a client schema with required Bridge-only session routing."""
    schema = deepcopy(tool.inputSchema)
    if schema.get("type") != "object":
        raise ValueError(f"Worker tool {tool.name} must have an object schema")
    base_properties = schema.get("properties")
    if base_properties is None:
        base_properties = {}
    if not isinstance(base_properties, dict):
        raise ValueError(f"Worker tool {tool.name} properties must be an object")
    if "database" in base_properties:
        raise ValueError(f"Worker tool {tool.name} already defines database")
    schema["properties"] = {
        "database": {
            "type": "string",
            "minLength": 1,
            "description": "Opaque session ID returned by jadx_open [minLength: 1].",
        },
        **base_properties,
    }
    required = schema.get("required")
    if required is None:
        required_names: list[str] = []
    elif isinstance(required, list) and all(
        isinstance(name, str) for name in required
    ):
        required_names = required
    else:
        raise ValueError(f"Worker tool {tool.name} required must be an array")
    schema["required"] = ["database", *required_names]
    schema["additionalProperties"] = False
    return tool.model_copy(update={"inputSchema": schema}, deep=True)


def validate_tool_arguments(
    tool: types.Tool,
    arguments: dict[str, Any] | None,
) -> types.CallToolResult | None:
    """Validate arguments against tool.inputSchema and emit a normalized structured error envelope."""
    instance = arguments if arguments is not None else {}
    try:
        jsonschema.validate(instance=instance, schema=tool.inputSchema)
        return None
    except jsonschema.ValidationError as error:
        path_parts = [str(part) for part in error.absolute_path]
        field_name = ".".join(path_parts) if path_parts else None
        if field_name is None and error.validator == "required" and isinstance(error.validator_value, list):
            missing = [
                req
                for req in error.validator_value
                if isinstance(error.instance, dict) and req not in error.instance
            ]
            if missing:
                field_name = str(missing[0])
        elif (
            field_name is None
            and error.validator == "additionalProperties"
            and isinstance(error.instance, dict)
            and isinstance(error.schema, dict)
        ):
            allowed_props = error.schema.get("properties")
            if isinstance(allowed_props, dict):
                extras = [key for key in error.instance if key not in allowed_props]
                if extras:
                    field_name = str(extras[0])

        prefix = f"Invalid argument '{field_name}': " if field_name else "Input validation error: "
        message = (prefix + error.message)[:1000]
        structured: dict[str, Any] = {
            "error": "invalid_params",
            "message": message,
            "tool": tool.name,
            "field": field_name,
            "validator": error.validator,
        }
        if isinstance(error.validator_value, (str, int, float, bool, list)):
            structured["constraint"] = error.validator_value
        return types.CallToolResult(
            content=[types.TextContent(type="text", text=message)],
            structuredContent=structured,
            isError=True,
        )


class StaticToolCatalog:
    """An immutable, fingerprinted catalog fixed for one Bridge lifetime."""

    def __init__(self, tools: Iterable[types.Tool]) -> None:
        copied_tools = tuple(tool.model_copy(deep=True) for tool in tools)
        names = [tool.name for tool in copied_tools]
        if len(names) != len(set(names)):
            raise ValueError("tool catalog contains duplicate names")
        reserved = sorted(INTERNAL_METHOD_NAMES.intersection(names))
        if reserved:
            raise ValueError(f"tool catalog contains reserved names: {reserved}")

        self._tools = copied_tools
        self._by_name = {tool.name: tool for tool in copied_tools}
        canonical = [
            tool.model_dump(mode="json", by_alias=True, exclude_none=True)
            for tool in copied_tools
        ]
        payload = json.dumps(
            canonical,
            ensure_ascii=True,
            separators=(",", ":"),
            sort_keys=True,
        ).encode("utf-8")
        self._fingerprint = hashlib.sha256(payload).hexdigest()

    @property
    def fingerprint(self) -> str:
        """Return a deterministic digest of the client-visible schemas."""
        return self._fingerprint

    def find(self, name: str) -> types.Tool | None:
        return self._by_name.get(name)

    def snapshot(self) -> list[types.Tool]:
        """Return a defensive copy without changing catalog identity."""
        return [tool.model_copy(deep=True) for tool in self._tools]
