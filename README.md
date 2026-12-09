# jadx-mcp

[English](README.md) | [简体中文](README-ZH.md)

`jadx-mcp` provides headless [JADX](https://github.com/skylot/jadx) Android and Java reverse-engineering capabilities over the Model Context Protocol (MCP). A Python `stdio` bridge supervises isolated JADX Worker JVMs, while an unshaded Java Worker JAR runs directly against your local `jadx-*-all.jar` installation.

```text
MCP Client ── stdio ──> Python Bridge ── authenticated loopback HTTP ──> JADX Worker
                                                                         one isolated JVM per target
```

No JADX fork, source checkout, or shaded fat-JAR rebuild is required.

## Capabilities

| Domain | Capabilities |
| --- | --- |
| Multi-format & Multi-input Workspaces | Open APK, DEX, JAR, AAR, AAB, XAPK, APKS, APKM, Smali, `.class`, ZIP, or existing JADX GUI `.jadx` project files; merge external `additional_inputs` (repaired unpacked `.dex` files, split APKs, patch JARs) and persistently staged `nested_archive_paths` (`assets/*.apk`, inner `.dex`/`.jar`/decrypted `.bin`) into one unified workspace with `verify_dex_checksum=false` tolerance for stale Adler32 headers and `unrepaired_dex_dump` fast-fail detection |
| Workspace & Structure | Workspace summary (`workspace_info` with loaded inputs, pipeline options, JVM heap/RSS memory telemetry, load/decompile error inventory, and poison-class diagnostics), package browser (`list_packages`), class browser (`list_classes` with both alias and raw names), and zero-decompilation structural class inspection (`get_class_info` with `source_file`/`input_file` provenance, Kotlin `@Metadata` summary, R8 `merge_host_signals`, `static final` `constant_value` literals, and member pagination) |
| Decompilation, CFG & Disassembly | Paginated full-class Java decompilation (`decompile_class`) and single-method decompilation (`decompile_method`) with workspace & cache-isolated per-call pipeline overrides (`mode`, `replace_consts`, `inline_methods`, `inline_anonymous`), structured `get_method_cfg` control-flow graph extraction (`cfg`/`region`/`raw` basic blocks, switch dispatch tables, exception edges, Graphviz `dot`, and poison-class raw JVM bytecode CFG fallback), Dalvik Smali / JVM Raung disassembly (`get_class_smali` with `assembly_dialect` and `insn_offsets`), and batch export (`export_sources`) |
| Android Resources & Containers | Multi-configuration Android resource ID/name resolver (`resolve_resource` for `0x7f...`, negative/XOR-decoded integer IDs, `A ^ B` expressions, `@type/name`, and `R.type.name` across qualifiers and file links), container-level ZIP/APK/JAR inspector (`inspect_archive` for APK Signing Block v2/v3 custom channel blocks, EOCD comments, compression metadata, and nested archives), archive/virtual `resources.arsc` listing (`list_resources`), decoded `AndroidManifest.xml` reader (`get_manifest`), and text/XML/paginated-base64 resource reader (`read_resource`) |
| Search & Xrefs | Zero-decompilation declaration search (`search_classes_and_members` with modifier `access_filter` and scan budget), line-accurate decompiled source search with `class_offset`/`next_class_offset` budget-resume cursors and declaration-aware enclosing-method attribution (`search_code`), decoded XML/ARSC/asset search (`search_resources`), and multi-hop cross-references / call graphs with method-scoped `line_numbers`, pagination metadata, and override hierarchies (`get_xrefs`) |
| Renaming, Comments & Mappings | In-memory package/class/method/field renaming with atomic override family propagation and reset (`rename_symbol`), inline code comments with bytecode `insn_offset` validation (`comment_node`), and 12-format mapping import/export (`apply_mappings` with override hierarchy propagation and auto-direction; `export_mappings` defaulting to `scope='user'` renames and omitting bulky inline text when writing `output_path`) |
| Headless `.jadx` Project Sync | Atomic, zero-Swing `.jadx` project persistence (`jadx_save`, auto-save on `jadx_close`, and live `.checkpoint-<sid>.jadx` crash recovery after mutating calls) 100% compatible with `jadx-gui` |

All 27 tools are advertised upfront on the first `tools/list` request; clients do not need dynamic tool-list notifications.

## Requirements

- **JDK 25**: Used to build the Worker (emits Java 22-compatible bytecode) and launch Worker JVMs.
- **JADX 1.5+ standalone bundle** (`jadx-*-all.jar`, baseline `1.5.7`): Installed via official JADX release zip/package (`lib/jadx-*-all.jar`).
- **Python 3.11+** and [`uv`](https://docs.astral.sh/uv/).

## Building from Source

```bash
cd /absolute/path/to/jadx-mcp/jadx-mcp-worker
./gradlew clean build --no-daemon -PjadxJar=/absolute/path/to/jadx-1.5.7-all.jar
mkdir -p ~/.local/share/jadx-mcp
rm -f ~/.local/share/jadx-mcp/jadx-mcp-worker*.jar
cp build/libs/jadx-mcp-worker-0.1.0.jar ~/.local/share/jadx-mcp/

cd ../jadx-mcp-bridge
uv sync
uv tool install --force .
```

Default Worker JAR discovery directories by platform:

| Platform | Worker JAR Directory |
| --- | --- |
| Linux | `~/.local/share/jadx-mcp` |
| macOS | `~/Library/Application Support/jadx-mcp` |
| Windows | `%LOCALAPPDATA%\jadx-mcp` |

## Client Configuration

| Client | Configuration |
| --- | --- |
| Codex CLI | `codex mcp add jadx-mcp --env JADX_JAR="$JADX_JAR" -- jadx-mcp-bridge --stdio` |
| Claude Code | `claude mcp add --scope user jadx-mcp -e JADX_JAR="$JADX_JAR" -- jadx-mcp-bridge --stdio` |
| Antigravity / JSON clients | Use the JSON block below (set `JADX_RESPONSE_PROFILE=legacy` for Antigravity) |

```json
{
  "mcpServers": {
    "jadx-mcp": {
      "command": "jadx-mcp-bridge",
      "args": ["--stdio"],
      "env": {
        "JADX_JAR": "/absolute/path/to/jadx-1.5.7-all.jar",
        "JADX_RESPONSE_PROFILE": "legacy"
      }
    }
  }
}
```

- **Auto-discovery:** If `jadx` is already on `PATH` (or `JADX_HOME` is set), `JADX_JAR` can be omitted and `jadx-mcp-bridge` will locate `<install>/lib/jadx-*-all.jar` automatically.
- **Why `JADX_RESPONSE_PROFILE=legacy` for Antigravity?** Antigravity forwards MCP `content` text blocks to the model without exposing `structuredContent` separately. `legacy` mirrors structured metadata plus fenced Java, Smali, XML, and mapping blocks into a second `TextContent` block. Clients that natively expose `structuredContent` should keep the default `compact`.

## Quick Start

| Step | Example Call | Purpose |
| ---: | --- | --- |
| 1 | `jadx_list()` | Verify Bridge health, JADX version, active sessions, and free slots |
| 2 | `jadx_open(input_path="/abs/path/app.apk", deobfuscate=True)` | Launch an isolated Worker and obtain its opaque `database` ID |
| 3 | `workspace_info(database=...)` / `get_manifest(database=...)` | Inspect package/class/resource counts and decoded `AndroidManifest.xml` components |
| 4 | `list_classes`, `decompile_class`, `get_class_smali`, `get_xrefs`, `search_code` | Analyze Java source, Dalvik Smali, resources, and call graphs |
| 5 | `rename_symbol`, `comment_node`, `apply_mappings`, `export_mappings` | Rename obfuscated symbols and attach inline reverse-engineering notes |
| 6 | `jadx_save(database=..., output_path="/abs/path/app.jadx")` | Atomically persist a `jadx-gui`-compatible `.jadx` project file |
| 7 | `jadx_close(database=...)` | Auto-save dirty sessions to `.jadx` (`save=false` discards) and terminate the Worker JVM |

All file paths passed to lifecycle or export tools must be absolute paths. `jadx_save` and `jadx_close` never overwrite `input_path` in place.

## Configuration

| Environment Variable | Default | Description |
| --- | --- | --- |
| `JADX_JAR` | Auto-discovered | Absolute path to `jadx-*-all.jar` |
| `JADX_HOME` | Auto-discovered from `PATH` | JADX installation root containing `lib/jadx-*-all.jar` |
| `JADX_WORKER_JAR` | Auto-discovered | Explicit path to `jadx-mcp-worker-*.jar` |
| `JADX_WORKER_DIR` | Platform user data dir | Directory searched when `JADX_WORKER_JAR` is unset |
| `JADX_JAVA_COMMAND` | `java` | JDK `java` command used to launch Workers |
| `JADX_MAX_SESSIONS` | `4` | Maximum concurrent (starting + ready) Workers (`1`–`32`) |
| `JADX_WORKER_MAX_HEAP_MB` | Auto (`60% / max_sessions`) | Fixed `-Xmx` per Worker in MiB (`256`–`65536`) |
| `JADX_IDLE_TTL_SEC` | `600` | Default idle timeout in seconds; auto-saves dirty sessions before closing (`0` disables) |
| `JADX_RESPONSE_PROFILE` | `compact` | `compact` (structured result + concise text) or `legacy` (appends full text/code block) |
| `JADX_LAUNCH_TIMEOUT_SEC` | `90` | Worker startup and input-loading timeout in seconds |
| `JADX_SESSION_ROOT` | Temp dir (`0700`) | Owner-only per-session runtime directory |
| `JADX_AUTOSAVE_DIR` | XDG state dir | Managed `.jadx` autosave directory (`~/.local/state/jadx-mcp/autosave`) |
| `JADX_RECOVERY_DIR` | XDG state dir | Owner-only crash recovery registry directory (`~/.local/state/jadx-mcp/recovery`) |
| `JADX_STAGED_INPUTS_DIR` | XDG state dir | Content-addressed persistent staging cache for `nested_archive_paths` and normalized inputs (`~/.local/state/jadx-mcp/staged-inputs`) |

## Tool Reference

Lifecycle tools do not take `database` (except `jadx_save`, `jadx_close`, and `set_idle_ttl`); all 22 Worker analysis tools require `database`. Class lookups accept dot (`a.b.C$D`), slash (`a/b/C$D`), descriptor (`La/b/C$D;`), `\uXXXX` Unicode escapes, NFC/NFD Unicode variants, unqualified `defpackage` names, raw obfuscated names, and renamed aliases.

### Session Lifecycle (5 tools)

| Tool | Purpose |
| --- | --- |
| `jadx_open` | Open an APK/DEX/JAR/AAB/XAPK/APKS/AAR/Smali/`.class`/`.jadx` in an isolated Worker; supports `additional_inputs`, `nested_archive_paths`, incremental `.jadx` augmentation, `verify_dex_checksum` (default `false` for repaired DEX files; fast-fails `unrepaired_dex_dump` and strict `dex_checksum_mismatch`), and workspace pipeline toggles (`replace_consts`, `inline_methods`, `inline_anonymous`) |
| `jadx_list` | List active/starting sessions (`loaded_inputs`, `additional_inputs`, `nested_archive_paths`, `verify_dex_checksum`), retained `terminated_sessions` crash diagnostics (`clear_terminated=true` purges tombstones), slot capacity, `dirty` flags, and JADX version |
| `set_idle_ttl` | Update per-session idle expiration timeout (`0` disables) |
| `jadx_save` | Atomically save renames, comments, merged inputs, and staging metadata to a `jadx-gui`-compatible `.jadx` project |
| `jadx_close` | Auto-save dirty sessions (unless `save=false`) and terminate the Worker process group |

### Browsing, Decompilation, CFG & Smali (9 tools)

| Tool | Purpose |
| --- | --- |
| `workspace_info` | Summarize loaded files, JADX & pipeline settings, class/package/resource counts, monotonic JVM heap/RSS telemetry, cumulative error/warning totals, and `error_nodes_sample` / `poison_classes` |
| `list_packages` | List packages (alias and raw names) with direct class counts, `is_default`, `filter`/`regex`, and pagination |
| `list_classes` | List top-level or inner classes with zero-decompilation member counts, `package_filter`, and pagination |
| `get_class_info` | Inspect class hierarchy, `class_kind`, `source_file`/`input_file`/`input_container`/`input_location`/`input_index`/`rename_reason` provenance, `kotlin_metadata` (`@kotlin.Metadata` / `KmClass` summary), R8 horizontal `merge_host_signals`, `static final` `constant_value` literals, fields, and method `short_id`s with `members_offset`/`members_limit` pagination |
| `decompile_class` | Decompile a class to Java source with cache-isolated per-call overrides (`mode`, `replace_consts`, `inline_methods`, `inline_anonymous`), per-class OOM containment, `inner_start_line`/`inner_end_line`, pagination, structured JADX diagnostics, and `if_sha256` |
| `decompile_method` | Slice decompiled Java source for one method with cache-isolated per-call overrides (`mode`, `replace_consts`, `inline_methods`, `inline_anonymous`), `body_status` (`recovered_body`, `declaration_only`, `partial_or_stub`, `source_unavailable`), `attached_comments`, pagination, and overload disambiguation |
| `get_method_cfg` | Extract a method's control-flow graph (`cfg`, `region`, or `raw` basic blocks, bytecode offset ranges, predecessors/successors, explicit `switch` key->block tables, exception-handler edges, region tree, and Graphviz `dot` with `include_dot=true` default under a combined `max_chars` budget) with poison-class raw JVM bytecode CFG fallback |
| `get_class_smali` | Disassemble Dalvik Smali (`dalvik_smali`) or JVM bytecode (`jvm_bytecode`) for a full class or single method (including `insn_offsets` metadata with `insn_offsets_offset`/`max_insn_offsets` cursor pagination, default `512`) |
| `export_sources` | Batch-export Java sources, decoded resources, or a Gradle project directly from the live session (preserving `verify_dex_checksum=false` inputs, renames, comments, and poison-class containment without workspace reload; supports `package_filter`/`class_filter`/`resource_filter` across raw and renamed names and reports `matched_classes`, `exported_files`, `skipped_poison_classes`, and `total_bytes`) |

### Resources, Archive Inspection, Search & Xrefs (9 tools)

| Tool | Purpose |
| --- | --- |
| `inspect_archive` | Parse container-level APK Signing Block v2/v3 ID-value pairs (including NetEase CPS, Walle, VasDolly custom channel payloads), ZIP64/EOCD comments, root DEX/ABI summary, `STORED`/`DEFLATED` entry compression metadata, and nested `.apk`/`.zip`/`.jar` entries |
| `list_resources` | List archive resources and virtual `resources.arsc` XML subfiles with validated `type_filter` |
| `get_manifest` | Decode `AndroidManifest.xml` (with `include_xml=false` summary-only mode or line/char pagination) and extract SDKs, detailed permissions, application flags, structured `<intent-filter>` schemes/hosts/actions, and owner-scoped `<meta-data>` |
| `read_resource` | Read decoded binary XML, `resources.arsc` subfiles, text assets, or base64 slices (`max_bytes >= 1`, `offset_out_of_range` guard, `page_sha256`, `resource_sha256`, binary `detected_format`) |
| `resolve_resource` | Resolve Android resource IDs (`0x7f...`, signed/negative XOR-decoded ints, `A ^ B` / `~A` expressions) and names (`@type/name`, `type/name`, `R.type.name`, `android.R.*`) across all `resources.arsc` configurations/qualifiers and APK file links |
| `search_classes_and_members` | Zero-decompilation declaration search over classes, methods, and fields with modifier `access_filter` and `max_scanned_classes` budget |
| `search_code` | Search decompiled Java lines with package/class filters, `class_offset`/`next_class_offset` budget-resume cursors, per-class error isolation, and declaration-aware enclosing method attribution |
| `search_resources` | Search strings and tags across decoded `AndroidManifest.xml`, `resources.arsc` XMLs, layouts, and text assets (`max_resource_size_kb >= 1`) |
| `get_xrefs` | Analyze class/field/method callers (with per-method scoped `line_numbers`), method callees, external framework calls, multi-hop call graphs, paginated `override_related_methods`, and truncation cursors |

### Renaming, Comments & Mappings (4 tools)

| Tool | Purpose |
| --- | --- |
| `rename_symbol` | Rename a package, class, method (with atomic override family propagation), or field in memory (`reset=true` deterministically restores baseline original or auto-deobfuscated names without drifting unrelated classes) |
| `comment_node` | Attach, update, or remove inline Java comments on classes, methods, fields, or validated bytecode `insn_offset` locations |
| `apply_mappings` | Import mappings (ProGuard, Tiny v1/v2, Enigma, SRG/XSRG, TSRG v1/v2, JAM, CSRG, Recaf Simple, JOBF) with member-aware auto-direction, `propagate_overrides`, post-apply verification, and `dry_run` |
| `export_mappings` | Export renames (`scope='user'` default or `'all'`) in any of 12 standard mapping formats inline (`max_chars` bounded) or atomically to `output_path` (`include_content=false` by default when saving to disk) |

## License

[MIT](LICENSE)
