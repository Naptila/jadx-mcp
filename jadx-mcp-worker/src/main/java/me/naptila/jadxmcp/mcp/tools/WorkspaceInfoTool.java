package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jadx.api.JadxDecompiler;
import jadx.api.ResourceFile;
import jadx.api.ResourceType;
import jadx.core.dex.attributes.AType;
import jadx.core.dex.attributes.IAttributeNode;
import jadx.core.dex.attributes.nodes.JadxError;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.MethodNode;
import jadx.core.utils.ErrorsCounter;
import me.naptila.jadxmcp.mcp.JadxRuntimeInfo;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.JadxSessionContext.PoisonClassRecord;
import me.naptila.jadxmcp.mcp.McpRequestHandler;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.internal.BoundedLruCodeCache;
import me.naptila.jadxmcp.mcp.internal.WorkerMemoryTelemetry;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;

import java.nio.file.Path;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Summarizes the loaded JADX workspace, input files, class/resource counts, and code-data state.
 */
public final class WorkspaceInfoTool implements McpTool {
    private final JadxSessionContext session;
    private final JadxRuntimeInfo runtimeInfo;

    public WorkspaceInfoTool(JadxSessionContext session, JadxRuntimeInfo runtimeInfo) {
        this.session = session;
        this.runtimeInfo = runtimeInfo;
    }

    @Override
    public String name() {
        return "workspace_info";
    }

    @Override
    public String description() {
        return "Summarize the loaded JADX workspace, decompiler settings, class/package/resource counts, and rename/comment counts.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("include_error_nodes", JsonSchemas.bool(true, "Include a bounded sample of classes/methods with recorded JADX load or decompilation errors."));
        return JsonSchemas.object(props, List.of());
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, Set.of("include_error_nodes"));
        boolean includeErrorNodes = ToolArguments.bool(arguments, "include_error_nodes", true);
        JadxDecompiler decompiler = session.requireDecompiler();

        int topClassCount = decompiler.getClasses().size();
        int totalClassCount = decompiler.getClassesWithInners().size();
        int packageCount = decompiler.getPackages().size();
        List<ResourceFile> resources = decompiler.getResources();

        Map<ResourceType, Integer> byType = new EnumMap<>(ResourceType.class);
        for (ResourceFile rf : resources) {
            byType.merge(rf.getType(), 1, Integer::sum);
        }

        JsonObject resourceBreakdown = new JsonObject();
        for (Map.Entry<ResourceType, Integer> entry : byType.entrySet()) {
            resourceBreakdown.addProperty(entry.getKey().name(), entry.getValue());
        }

        JsonArray loadedInputs = new JsonArray();
        for (Path path : session.loadedBinaryPaths()) {
            loadedInputs.add(path.toString());
        }

        JadxSessionContext.OpenOptions opts = session.openOptions();
        JsonObject optionsObj = new JsonObject();
        optionsObj.addProperty("deobfuscate", opts.deobfuscate());
        optionsObj.addProperty("deobf_min_len", opts.deobfMinLen());
        optionsObj.addProperty("deobf_max_len", opts.deobfMaxLen());
        optionsObj.addProperty("decompilation_mode", opts.decompilationMode().name());
        optionsObj.addProperty("show_inconsistent_code", opts.showInconsistentCode());
        optionsObj.addProperty("replace_consts", opts.replaceConsts());
        optionsObj.addProperty("inline_methods", opts.inlineMethods());
        optionsObj.addProperty("inline_anonymous", opts.inlineAnonymous());
        optionsObj.addProperty("verify_dex_checksum", opts.verifyDexChecksum());
        optionsObj.addProperty("threads_count", opts.threadsCount());

        int renameCount = session.codeData().getRenames().size();
        int commentCount = session.codeData().getComments().size();

        JsonObject structured = new JsonObject();
        structured.addProperty("input_path", session.sessionInputPath().toString());
        structured.addProperty("opened_from_jadx_project", session.openedFromJadxProject());
        structured.add("loaded_files", loadedInputs);
        structured.add("loaded_inputs", loadedInputs.deepCopy());
        structured.addProperty("loaded_input_count", loadedInputs.size());
        String recipesRaw = session.stagedRecipesJson();
        if (recipesRaw != null && !recipesRaw.isBlank()) {
            try {
                JsonElement parsedRecipes = JsonParser.parseString(recipesRaw);
                if (parsedRecipes != null && parsedRecipes.isJsonObject()) {
                    structured.add("staged_inputs", parsedRecipes.getAsJsonObject());
                }
            } catch (RuntimeException ignored) {
                // Ignore malformed staging metadata in summary view.
            }
        }
        structured.addProperty("jadx_version", runtimeInfo.jadxVersion());
        structured.addProperty("worker_build", runtimeInfo.workerBuild());
        structured.add("options", optionsObj);
        structured.addProperty("package_count", packageCount);
        structured.addProperty("top_class_count", topClassCount);
        structured.addProperty("total_class_count", totalClassCount);
        structured.addProperty("inner_class_count", Math.max(0, totalClassCount - topClassCount));
        structured.addProperty("resource_count", resources.size());
        structured.add("resources_by_type", resourceBreakdown);
        int errorsCount = decompiler.getErrorsCount();
        int warningsCount = decompiler.getWarnsCount();
        structured.addProperty("errors_count", errorsCount);
        structured.addProperty("warnings_count", warningsCount);
        structured.addProperty("cumulative_decompiler_errors", errorsCount);
        structured.addProperty("cumulative_decompiler_warnings", warningsCount);
        structured.addProperty("counter_scope", "cumulative_across_visited_passes_and_mode_overrides");
        if (includeErrorNodes) {
            appendErrorInventory(structured, decompiler);
        }
        structured.addProperty("rename_count", renameCount);
        structured.addProperty("comment_count", commentCount);
        structured.addProperty("dirty", session.isDirty());
        structured.add("memory", WorkerMemoryTelemetry.sample());
        structured.add("operation_timeouts_sec", McpRequestHandler.toolTimeoutsSummary());
        BoundedLruCodeCache cache = session.codeCache();
        if (cache != null) {
            JsonObject cacheObj = new JsonObject();
            cacheObj.addProperty("cached_classes", cache.entryCount());
            cacheObj.addProperty("cached_chars", cache.totalChars());
            structured.add("code_cache", cacheObj);
        }

        String summary = String.format(
                "JADX %s workspace (%s): %d packages, %d top-level classes (%d total), %d resources, %d renames, %d comments.",
                runtimeInfo.jadxVersion(),
                session.sessionInputPath().getFileName(),
                packageCount,
                topClassCount,
                totalClassCount,
                resources.size(),
                renameCount,
                commentCount
        );
        return McpTool.successResult(summary, structured);
    }

    private void appendErrorInventory(JsonObject structured, JadxDecompiler decompiler) {
        JsonArray errorNodesArr = new JsonArray();
        int totalErrorNodes = 0;
        try {
            ErrorsCounter counter = decompiler.getRoot().getErrorsCounter();
            Set<IAttributeNode> errNodes = counter != null ? counter.getErrorNodes() : Set.of();
            totalErrorNodes = errNodes != null ? errNodes.size() : 0;
            if (errNodes != null) {
                for (IAttributeNode node : errNodes) {
                    if (errorNodesArr.size() >= 25) {
                        break;
                    }
                    JsonObject item = new JsonObject();
                    if (node instanceof MethodNode mth) {
                        item.addProperty("kind", "method");
                        item.addProperty("class_name", mth.getParentClass().getFullName());
                        item.addProperty("raw_class_name", mth.getParentClass().getRawName());
                        item.addProperty("method_short_id", mth.getMethodInfo().getShortId());
                    } else if (node instanceof ClassNode cls) {
                        item.addProperty("kind", "class");
                        item.addProperty("class_name", cls.getFullName());
                        item.addProperty("raw_class_name", cls.getRawName());
                        item.add("method_short_id", JsonNull.INSTANCE);
                    } else {
                        item.addProperty("kind", "node");
                        item.addProperty("node", String.valueOf(node));
                    }
                    List<JadxError> errs = node.getAll(AType.JADX_ERROR);
                    if (errs != null && !errs.isEmpty() && errs.getFirst() != null) {
                        JadxError first = errs.getFirst();
                        String msg = first.getError() != null ? first.getError() : "";
                        if (first.getCause() != null && first.getCause().getMessage() != null) {
                            msg = msg + " (" + first.getCause().getClass().getSimpleName() + ": "
                                    + first.getCause().getMessage() + ")";
                        }
                        item.addProperty("error", msg.length() <= 300 ? msg : msg.substring(0, 300));
                    }
                    errorNodesArr.add(item);
                }
            }
        } catch (RuntimeException ignored) {
            // Best-effort error inventory extraction.
        }
        structured.addProperty("error_node_count", totalErrorNodes);
        structured.add("error_nodes_sample", errorNodesArr);
        structured.addProperty("error_nodes_truncated", totalErrorNodes > errorNodesArr.size());

        Map<String, PoisonClassRecord> poisonMap = session.poisonClasses();
        JsonArray poisonArr = new JsonArray();
        for (PoisonClassRecord rec : poisonMap.values()) {
            JsonObject p = new JsonObject();
            p.addProperty("class_name", rec.displayClassName());
            p.addProperty("raw_class_name", rec.rawClassName());
            p.addProperty("failure_kind", rec.failureKind());
            p.addProperty("reason", rec.reason());
            poisonArr.add(p);
        }
        structured.add("poison_classes", poisonArr);
    }
}
