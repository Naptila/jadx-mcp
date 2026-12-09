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
| 多格式与多输入统一工作区 | 支持直接打开 APK、DEX、JAR、AAR、AAB、XAPK、APKS、APKM、Smali、`.class`、ZIP 及 `.jadx` 项目文件；支持通过 `additional_inputs`（脱壳修复后的 `.dex`、Split APK、补丁 JAR）与持久化内容寻址提取的 `nested_archive_paths`（如 `assets/*.apk`、内嵌 `.dex`/`.jar`/解密 `.bin`）增量合并至同一工作区，默认 `verify_dex_checksum=false` 容忍未重算 Adler32 校验头并快速拦截 `unrepaired_dex_dump` 未修复内存转储 |
| 工作区与结构浏览 | 工作区摘要（`workspace_info`，含加载文件列表、管线开关、单调 JVM 堆/进程 RSS 监控、错误节点清单 `error_nodes_sample` 与毒丸类记录 `poison_classes`）、包列表（`list_packages`）、零反编译类列表（`list_classes`）、零反编译单类结构与溯源速览（`get_class_info`，含 `source_file`/`input_file` 溯源、Kotlin `@Metadata` 摘要、R8 横向类合并信号 `merge_host_signals`、`static final` `constant_value` 常量字面量与成员分页） |
| 反编译、CFG 与字节码反汇编 | 单类 Java 反编译（`decompile_class`）与单方法精准反编译（`decompile_method`，均支持工作区级及缓存隔离的单次管线覆盖：`mode`、`replace_consts`、`inline_methods`、`inline_anonymous`）、方法控制流图提取（`get_method_cfg`，支持 `cfg`/`region`/`raw` 基本块、显式 `switch` 跳转表、异常边、Graphviz `dot` 及毒丸类原始 JVM 字节码 CFG 回退）、Dalvik Smali / JVM 字节码反汇编（`get_class_smali`，含 `assembly_dialect` 与 `insn_offsets`）及批量导出（`export_sources`） |
| Android 资源与容器解析 | Android 资源 ID 与多配置解析器（`resolve_resource`：支持 `0x7f...`、负数/XOR 还原整型、`A ^ B` 表达式、`@type/name`、`R.type.name` 跨语言/密度限定符与文件链接解析）、容器级 ZIP/APK/JAR 结构检查（`inspect_archive`：解析 APK Signing Block v2/v3 自定义渠道块、ZIP64/EOCD 注释、压缩元数据及内嵌 `.apk`/`.zip`）、归档与 `resources.arsc` 虚拟子文件列表（`list_resources`）、`AndroidManifest.xml` 解码（`get_manifest`）及二进制/文本分页读取（`read_resource`） |
| 全方位搜索与 Xrefs | 零反编译类/方法/字段声明检索（`search_classes_and_members`）、支持 `class_offset`/`next_class_offset` 跨预算断点续扫与单类错误隔离的反编译源码搜索（`search_code`）、解码后 XML/ARSC/文本资源全文搜索（`search_resources`），以及按调用方法作用域精确过滤 `line_numbers`、带完整总数/截断游标与重写链分页的交叉引用/调用图分析（`get_xrefs`） |
| 重命名、注释与映射 | 内存级包/类/方法/字段重命名（`rename_symbol`，原子联动与重置整个 `@Override` 重写分派族）、带字节码 `insn_offset` 边界校验的代码注释（`comment_node`），以及支持 12 种格式的映射批量导入（`apply_mappings`，支持成员级方向自动推断与 `propagate_overrides` 重写链同步）和导出（`export_mappings`，默认 `scope='user'` 仅导出用户重命名，写盘时默认省略超大内联文本） |
| 无头 `.jadx` 项目协同 | 零 Swing 依赖、原子保存与 `jadx-gui` 100% 双向兼容的 `.jadx` 项目文件（`jadx_save`、`jadx_close` 自动保存，以及每次修改操作后的 `.checkpoint-<sid>.jadx` 实时崩溃恢复检查点） |

全部 27 个工具都会在首次 `tools/list` 时一次性公布，客户端无需支持动态工具列表变更通知。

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
| `JADX_STAGED_INPUTS_DIR` | XDG state 目录 | `nested_archive_paths` 与非标扩展名输入的持久化内容寻址缓存目录（`~/.local/state/jadx-mcp/staged-inputs`） |

## 工具速查

除生命周期管理外，其余 22 个逆向分析工具均需传入 `jadx_open` 返回的 `database` ID。所有类名查询同时兼容点分形式（`a.b.C$D`）、斜杠形式（`a/b/C$D`）、DEX 描述符（`La/b/C$D;`）、`\uXXXX` 转义、Unicode NFC/NFD 规范化等价形式、省略 `defpackage.` 前缀的短类名、原始混淆名与重命名后的别名，未命中时自动返回 `did_you_mean` 候选提示。

### 会话生命周期（5 个）

| 工具 | 用途 | 关键行为 |
| --- | --- | --- |
| `jadx_open` | 打开 APK/DEX/JAR/AAB/XAPK/APKS/AAR/Smali/`.class`/`.jadx` | 支持 `additional_inputs` 多文件合并、`nested_archive_paths` 内嵌归档安全提取、`.jadx` 项目增量挂载、`verify_dex_checksum`（默认 `false` 容忍修复后 DEX 校验和；拦截 `unrepaired_dex_dump` 并在 `true` 时快速返回 `dex_checksum_mismatch`）及管线默认开关（`replace_consts`/`inline_methods`/`inline_anonymous`） |
| `jadx_list` | 查看活动/启动中会话与异常退出诊断 | 报告容量、`loaded_inputs`、`dirty` 状态、实时内存快照、`terminated_sessions` 崩溃退出码/恢复检查点路径（支持 `clear_terminated=true` 清理）与 `jadx_version` |
| `set_idle_ttl` | 修改单会话空闲超时 | `0` 禁用自动清理；更新后重置挂起的保存重试计时 |
| `jadx_save` | 原子保存 `.jadx` 项目文件 | 持久化重命名、注释、合并输入列表与缓存配方至 `output_path` 或托管 `autosave_path`（绝不修改原始输入），与 `jadx-gui` 原生兼容 |
| `jadx_close` | 关闭 Worker 会话 | 默认在 `dirty=true`（或 `save=true`）时保存至 `.jadx`，传入 `save=false` 丢弃改动并清理临时检查点 |

### 浏览、反编译、CFG 与 Smali（9 个）

| 工具 | 用途 | 关键选项 / 输出 |
| --- | --- | --- |
| `workspace_info` | 汇总工作区概况 | 输入文件列表、JADX 版本、管线与反混淆参数、包/类/资源统计、单调 JVM 堆/RSS 峰值监控、累计错误警告数及 `error_nodes_sample` / `poison_classes` |
| `list_packages` | 列出包层级 | 同时返回别名包名与原始包名、直属类数量、`is_default` 标记，支持 `filter`/`regex`、`next_offset` 与 `truncated` |
| `list_classes` | 列出类清单 | 零反编译遍历 `ClassNode`，返回 `full_name`/`raw_name`、访问标志与成员计数，支持 `package_filter`、`include_inner` |
| `get_class_info` | 查看单类结构签名与溯源 | 零反编译读取父类、接口、`source_file`/`input_file`/`input_container`/`input_location`/`input_index`/`rename_reason` 多容器溯源、`kotlin_metadata`（`@kotlin.Metadata` / `KmClass` 摘要）、R8 横向类合并信号 `merge_host_signals`、`static final` `constant_value` 常量值、字段与方法 `short_id` |
| `decompile_class` | 反编译单个类 | 支持缓存隔离的单次 `mode`/`replace_consts`/`inline_methods`/`inline_anonymous` 覆盖、单类 OOM 隔离降级、内部类行范围、分页、结构化诊断与 `if_sha256` |
| `decompile_method` | 反编译单个方法 | 严格锚定声明节点，支持缓存隔离的单次 `mode`/`replace_consts`/`inline_methods`/`inline_anonymous` 覆盖、`body_status`、`attached_comments`、分页与重载候选提示 |
| `get_method_cfg` | 提取单方法控制流图 | 支持 `cfg`/`region`/`raw` 模式基本块、字节码偏移区间、前驱/后继、显式 `switch` 键值->目标块表、异常边、区域树与紧凑 Graphviz `dot`（默认 `include_dot=true`，与指令摘要共享联合 `max_chars` 预算），内置毒丸类原始 JVM 字节码 CFG 回退 |
| `get_class_smali` | 获取 Dalvik Smali 或 JVM 字节码 | 自动标注 `assembly_dialect`（`dalvik_smali` / `jvm_bytecode`），支持完整 `.end method` 单方法切片、`insn_offsets` 指令偏移分页游标（`insn_offsets_offset`/`max_insn_offsets`，默认 `512`）与 `if_sha256` |
| `export_sources` | 批量导出源码/资源/Gradle 工程 | 直接复用当前活动会话导出至目录或原子 `.zip`（无需二次重载工作区，完整保留 `verify_dex_checksum=false` 输入、实时重命名与注释，支持 `package_filter`/`class_filter`/`resource_filter` 同时匹配原始名与别名，报告 `matched_classes`、`exported_files`、`skipped_poison_classes` 与 `total_bytes`） |

### 资源解码、容器检查、搜索与交叉引用（9 个）

| 工具 | 用途 | 关键选项 / 输出 |
| --- | --- | --- |
| `inspect_archive` | 容器级 APK/ZIP/JAR 结构与签名块检查 | 随机访问解析 2GB+ ZIP64/EOCD 注释、APK Signing Block v2/v3 ID-value 列表（自动解码网易 CPS、美团 Walle、腾讯 VasDolly 等自定义渠道块）、DEX/ABI 统计、`STORED`/`DEFLATED` 条目压缩信息及 `nested_archive_path` 内嵌 `.apk`/`.zip` 检查 |
| `list_resources` | 列出归档与 ARSC 资源 | 默认 `expand_arsc=true` 自动展开 `resources.arsc` 下的虚拟 XML 子文件，严格校验 `type_filter` |
| `get_manifest` | 解码并解析 `AndroidManifest.xml` | 支持 `include_xml=false` 仅返回紧凑摘要或按行/字符分页读取 XML；提取包名、SDK、带约束权限、`extractNativeLibs`、`<intent-filter>` scheme/host 深度链接与按组件划分的 `<meta-data>` |
| `read_resource` | 读取单个资源或 ARSC 子文件 | 自动解码 AXML 与 ARSC 子表文本；二进制支持 `max_bytes >= 1` 的 `base64` 分页、`offset_out_of_range` 越界校验、`page_sha256`/`resource_sha256` 与魔数识别 |
| `resolve_resource` | 解析 Android 资源 ID 与名称 | 支持 `0x7f...`、负数/XOR 还原整型、`A ^ B`/`~A` 表达式、`@type/name`、`type/name`、`R.type.name`、`android.R.*` 跨全部 `resources.arsc` 配置限定符与 APK 文件链接解析 |
| `search_classes_and_members` | 搜索类/方法/字段声明 | 零反编译扫描 `ClassNode` 节点树，支持 `access_filter`（如 `native`）与 `max_scanned_classes` 预算控制 |
| `search_code` | 搜索反编译 Java 源码行 | 支持 `package_filter`/`class_filter` 前置剪枝、`class_offset`/`next_class_offset` 跨预算断点续扫、单类异常隔离与声明行精确方法归属 |
| `search_resources` | 搜索解码后 XML 与文本资源 | 全文扫描 `AndroidManifest.xml`、`resources.arsc` XML、布局与文本 `assets/`（`max_resource_size_kb >= 1`） |
| `get_xrefs` | 交叉引用与方法调用图 | 按调用方法作用域精确过滤 `line_numbers`，返回完整总数与截断游标（`*_total`/`*_has_more`/`*_next_offset`）、正向 `callees`、多跳 `depth` 与分页 `override_related_methods` |

### 重命名、代码注释与映射表（4 个）

| 工具 | 用途 | 关键行为 |
| --- | --- | --- |
| `rename_symbol` | 重命名包、类、方法或字段 | 方法默认原子联动 `rename_overrides=true` 重写链；`reset=true` 确定性还原基线原名或自动反混淆别名且不影响无关类摘要；无损刷新反编译缓存并自动写入恢复检查点 |
| `comment_node` | 添加/更新/删除代码注释 | 支持类、方法、字段或经字节码边界校验的 `insn_offset` 指令偏移；支持 `line`/`block`/`javadoc` 样式并内嵌渲染于源码 |
| `apply_mappings` | 批量导入映射文件或文本 | 原生支持 12 种格式，结合类名与成员名智能判断正向/反向 ProGuard 方向，默认 `propagate_overrides=true` 同步重写族并校验生效结果 |
| `export_mappings` | 导出当前会话重命名映射 | 默认 `scope='user'` 仅导出用户/导入重命名（`scope='all'` 含自动反混淆别名）；指定 `output_path` 写盘时默认 `include_content=false` 抑制超大内联载荷 |

## 许可证

[MIT](LICENSE)
