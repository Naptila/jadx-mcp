# jadx-mcp-worker

Unshaded headless Java Worker for [`jadx-mcp`](../README.md). Runs directly against a local [`jadx-*-all.jar`](https://github.com/skylot/jadx) classpath without bundling or modifying JADX itself.

## Build

Requires a **JDK 25** toolchain (emits Java 22-compatible bytecode):

```bash
./gradlew clean build --no-daemon -PjadxJar=/absolute/path/to/jadx-1.5.7-all.jar
```

If `-PjadxJar` / `JADX_JAR` / `JADX_HOME` is omitted, Gradle resolves `compileOnly` dependencies against `io.github.skylot:jadx-*:1.5.7` from Maven Central / Google Maven.

The `verifyWorkerJar` task (bound to `check`) enforces that `build/libs/jadx-mcp-worker-0.1.0.jar` includes `Worker-Main-Class: me.naptila.jadxmcp.JadxMcpWorkerMain` and never shades `jadx/*`, `com/google/gson/*`, `org/slf4j/*`, or `net/fabricmc/mappingio/*`.

## Install

Copy the built JAR to the user data directory discovered by `jadx-mcp-bridge` (ensure only **one** `jadx-mcp-worker*.jar` is present):

| Platform | Default Worker JAR Directory |
| --- | --- |
| Linux | `~/.local/share/jadx-mcp` |
| macOS | `~/Library/Application Support/jadx-mcp` |
| Windows | `%LOCALAPPDATA%\jadx-mcp` |
