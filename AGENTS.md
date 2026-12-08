# Repository Guidelines

## Scope and Sources of Truth

This repository integrates with JADX 1.5+ via an unshaded headless Java Worker and a Python MCP stdio Bridge, without vendoring JADX source or documentation.

- `jadx-mcp-worker/build.gradle` pins `jadxVersion` (`1.5.7`); it is the compile-time compatibility baseline.
- The standalone `jadx-*-all.jar` selected via `JADX_JAR` (or discovered through `JADX_HOME` / `PATH`) is the runtime compatibility target.
- `.ref/jadx-src/` holds a gitignored, strictly **read-only** shallow clone of [upstream JADX](https://github.com/skylot/jadx) matching `jadxVersion` (`v1.5.7`). When inspecting JADX internals (`jadx-core`, `jadx-plugins`, `jadx-cli`, `jadx-gui`, etc.), always read `.java` sources directly under `.ref/jadx-src/` with file readers or `rg` — **never** run `javap` or decompile `jadx-*-all.jar`, and **never** edit, fork, or rebuild JADX itself. If `.ref/jadx-src/` is missing in a fresh checkout, populate it once via:
  ```bash
  git clone --depth 1 --branch v1.5.7 https://github.com/skylot/jadx.git .ref/jadx-src
  ```
- `tmp/` is ignored local scratch space. Never depend on its contents or commit sample binaries, APKs, DEX files, JARs, `.jadx` projects, generated output, or model notes.

## Project Structure

- `jadx-mcp-worker/` contains the headless Java JADX Worker implementation. Production code is under `src/main/java/me/naptila/jadxmcp/` and resources are under `src/main/resources/`.
- `jadx-mcp-bridge/` contains the Python MCP stdio bridge and Worker session supervisor. Production modules are under `src/`.
- `README.md` and `README-ZH.md` are the public user documentation.

## Build and Verification Commands

Run commands from the relevant module directory.

For the Worker (`jadx-mcp-worker/`):
- `./gradlew clean build --no-daemon` (optionally with `JADX_JAR=/abs/path/to/jadx-all.jar` or `-PjadxJar=/abs/path/to/jadx-all.jar`) compiles the Worker, runs `verifyWorkerJar`, and emits the unshaded Worker JAR in `build/libs/`.
- `./gradlew runJadxWorkerHeadless` launches a development schema-only or input-bound headless Worker runtime.
- `./gradlew -q javaToolchains` lists detected JDK installations.

The Gradle wrapper is authoritative. The build uses a JDK 25 toolchain and emits Java 22-compatible bytecode.

For the Bridge (`jadx-mcp-bridge/`):
- `uv sync --frozen` (or `uv sync` when updating `uv.lock`) installs the locked Python environment.
- `python -m compileall src` and `uv build` verify syntax and build distributions in `dist/`.
- `uv run jadx-mcp-bridge --stdio` starts the development stdio server.

Python 3.11 or newer is required. Do not hand-edit `uv.lock`; update it through `uv`.

## Testing & Verification Policy

- **No Automated Test Suites**: Do NOT add unit tests, smoke tests, test fixtures, or test dependencies (`JUnit`, `pytest`, etc.) in either `jadx-mcp-worker` or `jadx-mcp-bridge`.
- **Required Build Verification**: Verify changes by building cleanly via `./gradlew clean build --no-daemon` (`jadx-mcp-worker`) and `uv sync --frozen`, `python -m compileall src`, and `uv build` (`jadx-mcp-bridge`).
- **Cross-Module Alignment**: Protocol, tool schema, or response payload changes must stay synchronized across both `jadx-mcp-worker` and `jadx-mcp-bridge` (and user-facing `README*.md` docs when applicable).

## Coding Conventions

Use four-space indentation in Java and Python and avoid unrelated formatting changes.

- Java: use `UpperCamelCase` types, `lowerCamelCase` methods and fields, and lowercase packages. Never instantiate AWT/Swing UI components (`MainWindow`, dialogs, etc.) in Worker code, and log through SLF4J.
- Python: follow PEP 8, use `snake_case`, and add type hints to public APIs.
- Keep MCP schemas, Java Worker behavior, Python proxy behavior, and public documentation synchronized when a tool contract changes.

## Documentation

- Keep `README.md` and `README-ZH.md` aligned for user-visible changes.
- Link to upstream JADX documentation instead of copying it into this repository.
- Document exact commands and observable behavior; avoid historical planning notes in public documentation.

## Commits and Pull Requests

Use concise imperative commit subjects and keep each commit focused. Pull requests should explain motivation and user-visible behavior, list verification commands, and link relevant issues. Include sample MCP requests and responses for protocol changes.

Never commit build output, virtual environments, IDE metadata, logs, secrets, sample binaries, APKs, DEX files, JARs, `.jadx` saves, recovery data, or anything under `tmp/`.
