# jadx-mcp

[English](README.md) | [简体中文](README-ZH.md)

`jadx-mcp` 通过模型上下文协议（MCP）提供无头（headless）[JADX](https://github.com/skylot/jadx) Android 与 Java 逆向分析能力。Python `stdio` 桥接器负责监管相互隔离的 JADX Worker JVM，未遮蔽宿主依赖的轻量 Java Worker 直接挂载你本地安装的 `jadx-*-all.jar` 运行。

```text
MCP 客户端 ── stdio ──> Python 桥接器 ── 带认证的本地回环 HTTP ──> JADX Worker
                                                                  每个目标独占一个 JVM
```

无需检出或修改 JADX 源码，无需重打包肥胖 JAR，会话缓存与临时目录完全隔离。

## 核心能力

| 领域 | 支持能力 |
| --- | --- |
| 多格式输入 | 支持直接打开 APK、DEX、JAR、AAR、AAB、XAPK、APKS、APKM、Smali、`.class`、ZIP，以及 JADX GUI 生成的 `.jadx` 项目文件；支持按会话开启自动反混淆（`deobfuscate`）与反编译模式 |
| 工作区与结构浏览 | 工作区摘要（`workspace_info`，含 JVM 堆与进程 RSS 峰值监控）、包列表（`list_packages`）、零反编译类列表（`list_classes`，同时返回当前别名与原始混淆名）、零反编译单类结构签名速览（`get_class_info`，查看父类、接口、字段及所有方法 `short_id` 与修饰标志） |
| 反编译与字节码反汇编 | 支持行/字符分页的单类 Java 反编译（`decompile_class`，支持单次 `auto`/`restructure`/`simple`/`fallback` 覆盖与结构化反编译错误提取）、单方法精准反编译（`decompile_method`，支持单次 `mode` 覆盖、`body_status` 状态诊断与大方法分页）、Dalvik Smali / JVM 字节码反汇编（`get_class_smali`，自动标注 `assembly_dialect` 并支持双语言单方法切片）及整包源码/资源/Gradle 工程批量导出（`export_sources`） |
| Android 资源解码 | 归档资源与 `resources.arsc` 虚拟子文件列表（`list_resources`）、`AndroidManifest.xml` 解码与精细元数据提取（`get_manifest`：SDK 版本、带 `maxSdkVersion` 约束的权限、按所属组件区分的 `<meta-data>` 与四大组件导出面）、任意 XML/文本或任意字节粒度（`max_bytes >= 1`）二进制分页 Base64 读取（`read_resource`，区分 `page_sha256` / `resource_sha256` 并自动识别 PE/ELF/DEX 等二进制魔数） |
| 全方位搜索与 Xrefs | 零反编译开销的类/方法/字段声明检索（`search_classes_and_members`，支持 `access_filter` 修饰符过滤与 `max_scanned_classes` 扫描预算）、精确识别 `native`/抽象声明归属的反编译源码搜索（`search_code`）、解码后 XML/ARSC/文本资源全文搜索（`search_resources`，`max_resource_size_kb >= 1`），以及带完整总数/截断游标与多跳深度遍历的交叉引用/调用图分析（`get_xrefs`） |
| 重命名、注释与映射 | 内存级包/类/方法/字段重命名（`rename_symbol`，默认联动继承重写分派族，支持 `reset=true` 还原）、直接内嵌渲染到反编译源码中的代码注释（`comment_node`），以及支持 ProGuard、Tiny v1/v2、Enigma、SRG/XSRG、TSRG v1/v2、JAM、CSRG、Recaf Simple、JOBF 等 12 种格式的映射批量导入（`apply_mappings`，自动检测正向/反向 ProGuard 映射与 `dry_run`）和导出（`export_mappings`） |
| 无头 `.jadx` 项目协同 | 零 Swing 依赖、原子保存与 `jadx-gui` 100% 双向兼容的 `.jadx` 项目文件（`jadx_save` 及 `jadx_close` 脏会话自动保存），随时在 AI Agent 与 JADX GUI 之间无缝接力逆向 |

全部 24 个工具都会在首次 `tools/list` 时一次性公布，客户端无需支持动态工具列表变更通知。

## 环境要求

- **JDK 25**：用于项目构建与启动 Worker 进程（Worker 生成 Java 22 兼容字节码）。
- **JADX 1.5+ 官方发行包**（`jadx-*-all.jar`，构建基线为 `1.5.7`）：位于官方 JADX 安装目录的 `lib/jadx-*-all.jar`。
- **Python 3.11+** 与 [`uv`](https://docs.astral.sh/uv/)。

## 从源码构建与安装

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

各平台默认 Worker JAR 查找目录（升级时请确保目录中**仅保留一个** `jadx-mcp-worker*.jar`）：

| 平台 | 默认 Worker JAR 目录 |
| --- | --- |
| Linux | `~/.local/share/jadx-mcp` |
| macOS | `~/Library/Application Support/jadx-mcp` |
| Windows | `%LOCALAPPDATA%\jadx-mcp` |

## 客户端配置

| 客户端 | 配置方式 |
| --- | --- |
| Codex CLI | `codex mcp add jadx-mcp --env JADX_JAR="$JADX_JAR" -- jadx-mcp-bridge --stdio` |
| Claude Code | `claude mcp add --scope user jadx-mcp -e JADX_JAR="$JADX_JAR" -- jadx-mcp-bridge --stdio` |
| Antigravity / 其他 JSON 客户端 | 使用下方配置（Antigravity 需显式设置 `JADX_RESPONSE_PROFILE=legacy`） |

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

- **自动发现本地 JADX：** 若系统的 `PATH` 中已包含 `jadx` 命令（或已配置 `JADX_HOME`），甚至可以省略 `JADX_JAR`，Bridge 会自动解析安装目录下的 `lib/jadx-*-all.jar`。
- **为什么 Antigravity 需要 `JADX_RESPONSE_PROFILE=legacy`？** Antigravity 的 `call_mcp_tool` 仅向模型转发 `content` 文本块，不单独展示 `structuredContent` 对象。开启 `legacy` 后，Bridge 会将结构化 JSON 元数据以及反编译 Java 源码、Dalvik Smali、解码 XML 与映射文本同步附加到第二个文本块中。原生暴露 `structuredContent` 的客户端保持默认 `compact` 即可。

## 快速上手

| 步骤 | 调用示例 | 说明 |
| ---: | --- | --- |
| 1 | `jadx_list()` | 验证 Bridge 连接、加载的 JADX 版本、活动会话与空闲槽位 |
| 2 | `jadx_open(input_path="/abs/path/app.apk", deobfuscate=True)` | 启动隔离 Worker，返回不透明会话 ID `database` |
| 3 | `workspace_info(database=...)` / `get_manifest(database=...)` | 查看包/类/资源统计及结构化 `AndroidManifest.xml` 组件与权限摘要 |
| 4 | `list_classes`、`decompile_class`、`get_class_smali`、`get_xrefs`、`search_code` | 携带 `database` 执行浏览、Java/Smali 双视图对照、搜索与调用链追踪 |
| 5 | `rename_symbol`、`comment_node`、`apply_mappings`、`export_mappings` | 重命名混淆符号、添加内嵌逆向注释或批量导入/导出映射表 |
| 6 | `jadx_save(database=..., output_path="/abs/path/app.jadx")` | 原子导出 `jadx-gui` 原生兼容的 `.jadx` 项目文件 |
| 7 | `jadx_close(database=...)` | 默认自动将已修改（`dirty=true`）会话保存至 `.jadx`（`save=false` 丢弃改动）并关闭 Worker |

所有传入生命周期或导出工具的文件路径都必须是绝对路径。`jadx_save` 与 `jadx_close` 绝不会原地覆盖 `input_path`。

## 配置说明

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `JADX_JAR` | 自动发现 | `jadx-*-all.jar` 的绝对路径 |
| `JADX_HOME` | 从 `PATH` 自动解析 | 包含 `lib/jadx-*-all.jar` 的 JADX 安装根目录 |
| `JADX_WORKER_JAR` | 自动发现 | 显式指定 `jadx-mcp-worker-*.jar` 路径 |
| `JADX_WORKER_DIR` | 平台用户数据目录 | 未设置 `JADX_WORKER_JAR` 时的查找目录 |
| `JADX_JAVA_COMMAND` | `java` | 启动 Worker 使用的 JDK `java` 命令（自动解析包管理器垫片） |
| `JADX_MAX_SESSIONS` | `4` | 最大并发（启动中 + 就绪）Worker 数量（`1`–`32`） |
| `JADX_WORKER_MAX_HEAP_MB` | 自动分配（`60% / max_sessions`） | 每个 Worker 的固定堆上限 `-Xmx`（`256`–`65536` MiB） |
| `JADX_IDLE_TTL_SEC` | `600` | 默认空闲超时秒数，到期仅对已修改会话自动保存 `.jadx` 并关闭（`0` 为禁用） |
| `JADX_RESPONSE_PROFILE` | `compact` | `compact`（结构化结果 + 简短摘要）或 `legacy`（额外输出完整文本/代码块） |
| `JADX_LAUNCH_TIMEOUT_SEC` | `90` | Worker 启动与大型多 DEX 加载就绪超时秒数 |
| `JADX_SESSION_ROOT` | 系统临时目录（`0700`） | 仅当前用户可访问的会话运行目录 |
| `JADX_AUTOSAVE_DIR` | XDG state 目录 | 默认托管 `.jadx` 自动保存目录（`~/.local/state/jadx-mcp/autosave`） |
| `JADX_RECOVERY_DIR` | XDG state 目录 | 仅当前用户可访问的异常退出恢复注册表目录 |

## 工具速查

除生命周期管理外，其余 19 个逆向分析工具均需传入 `jadx_open` 返回的 `database` ID。所有类名查询同时兼容点分形式（`a.b.C$D`）、斜杠形式（`a/b/C$D`）、DEX 描述符（`La/b/C$D;`）、`\uXXXX` 转义、原始混淆名与重命名后的别名，未命中时自动返回 `did_you_mean` 候选提示。

### 会话生命周期（5 个）

| 工具 | 用途 | 关键行为 |
| --- | --- | --- |
| `jadx_open` | 打开 APK/DEX/JAR/AAB/XAPK/APKS/AAR/Smali/`.class`/`.jadx` | 启动前快速校验绝对路径与魔数/`.jadx` JSON；支持 `deobfuscate`、`decompilation_mode` 及托管 `.jadx` `autosave_path` |
| `jadx_list` | 查看活动/启动中会话与异常退出诊断 | 报告容量、`dirty` 状态、内存快照、`terminated_sessions` 崩溃退出码/日志摘要与实际加载的 `jadx_version` |
| `set_idle_ttl` | 修改单会话空闲超时 | `0` 禁用自动清理；更新后重置挂起的保存重试计时 |
| `jadx_save` | 原子保存 `.jadx` 项目文件 | 写入 `output_path` 或托管 `autosave_path`（绝不修改原始输入），可在 `jadx-gui` 中直接打开 |
| `jadx_close` | 关闭 Worker 会话 | 默认在 `dirty=true`（或 `save=true`）时保存至 `.jadx`，传入 `save=false` 丢弃改动 |

### 浏览、反编译与 Smali（8 个）

| 工具 | 用途 | 关键选项 / 输出 |
| --- | --- | --- |
| `workspace_info` | 汇总工作区概况 | 输入文件、JADX 版本、反混淆参数、包/类/资源统计、JVM 堆/RSS 内存监控、累计反编译错误警告数与重命名/注释计数 |
| `list_packages` | 列出包层级 | 同时返回别名包名与原始包名、直属类数量，支持 `filter`/`regex`、`next_offset` 与 `truncated` |
| `list_classes` | 列出类清单 | 零反编译遍历 `ClassNode`，返回 `full_name`/`raw_name`、访问标志与成员计数，支持 `package_filter`、`include_inner` |
| `get_class_info` | 查看单类结构签名 | 零反编译读取父类、接口、内部类、字段类型及方法 `short_id` / `is_native` 等标志 |
| `decompile_class` | 反编译单个类 | 支持单次 `mode` 覆盖、`start_line`/`max_lines`/`max_chars` 分页、结构化 JADX 错误诊断与 `if_sha256` |
| `decompile_method` | 反编译单个方法 | 支持单次 `mode` 覆盖、`body_status`（`recovered_body`/`declaration_only`/`partial_or_stub`/`source_unavailable`）、分页与重载候选提示 |
| `get_class_smali` | 获取 Dalvik Smali 或 JVM 字节码 | 自动标注 `assembly_dialect`（`dalvik_smali` / `jvm_bytecode`），支持双语言单方法切片、分页与 `if_sha256` |
| `export_sources` | 批量导出源码/资源/Gradle 工程 | 支持导出到空目录或原子打包 `.zip`，保留当前会话重命名与注释，支持 `package_filter` 与 `export_gradle=true` |

### 资源解码、搜索与交叉引用（7 个）

| 工具 | 用途 | 关键选项 / 输出 |
| --- | --- | --- |
| `list_resources` | 列出归档与 ARSC 资源 | 默认 `expand_arsc=true` 自动展开 `resources.arsc` 下的虚拟 XML 子文件（如 `res/values/strings.xml`） |
| `get_manifest` | 解码并解析 `AndroidManifest.xml` | 返回完整 XML 及包名、SDK、带条件约束的权限、`extractNativeLibs`、按所属组件划分的 `<meta-data>` 与导出组件摘要 |
| `read_resource` | 读取单个资源或 ARSC 子文件 | 自动解码 AXML 与 ARSC 子表文本；二进制支持 `max_bytes >= 1` 的 `base64` 分页、`page_sha256`/`resource_sha256` 与魔数格式识别 |
| `search_classes_and_members` | 搜索类/方法/字段声明 | 零反编译扫描 `ClassNode` 节点树，支持 `access_filter`（如 `native`）与 `max_scanned_classes` 预算控制 |
| `search_code` | 搜索反编译 Java 源码行 | 支持 `package_filter`/`class_filter` 前置剪枝、瞬态反编译缓存回收与 `native` 声明行精确方法归属 |
| `search_resources` | 搜索解码后 XML 与文本资源 | 全文扫描 `AndroidManifest.xml`、`resources.arsc` XML、布局与文本 `assets/`（`max_resource_size_kb >= 1`） |
| `get_xrefs` | 交叉引用与方法调用图 | 返回完整总数与截断游标（`*_total`/`*_has_more`/`*_next_offset`）、调用处行号、正向 `callees`、多跳 `depth` 与重写链 |

### 重命名、代码注释与映射表（4 个）

| 工具 | 用途 | 关键行为 |
| --- | --- | --- |
| `rename_symbol` | 重命名包、类、方法或字段 | 方法默认联动 `rename_overrides=true` 重写链；`reset=true` 恢复原名；立即刷新反编译缓存并置 `dirty=true` |
| `comment_node` | 添加/更新/删除代码注释 | 支持类、方法、字段或方法内 `insn_offset` 指令偏移；支持 `line`/`block`/`javadoc` 样式，直接内嵌显示于反编译源码 |
| `apply_mappings` | 批量导入映射文件或文本 | 原生支持 12 种格式（ProGuard、Tiny v1/v2、Enigma、SRG/XSRG、TSRG v1/v2 等），自动检测并反转 ProGuard `original -> obfuscated` 方向，支持 `dry_run` |
| `export_mappings` | 导出当前会话重命名映射 | 支持 12 种映射格式、`original_to_current` / `current_to_original` 双向导出、内联返回与原子写盘 |

## 许可证

[MIT](LICENSE)
