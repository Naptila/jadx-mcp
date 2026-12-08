# jadx-mcp-bridge

Client-neutral Python MCP `stdio` bridge and isolated JVM session supervisor for [`jadx-mcp`](../README.md).

## Verification and Build

Requires **Python 3.11+** and [`uv`](https://docs.astral.sh/uv/):

```bash
uv sync --frozen
uv run python -m compileall src
uv build
```

## Running

```bash
JADX_JAR=/absolute/path/to/jadx-1.5.7-all.jar uv run jadx-mcp-bridge --stdio
```

If `jadx` is already on `PATH` (or `JADX_HOME` is set) and `jadx-mcp-worker-*.jar` is installed in the default user data directory, `jadx-mcp-bridge --stdio` discovers both automatically.
