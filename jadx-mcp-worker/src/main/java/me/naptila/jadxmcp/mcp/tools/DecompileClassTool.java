package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.tools.DecompilationDiagnosticsSupport.DiagnosticsSummary;
import me.naptila.jadxmcp.mcp.tools.SafeDecompileSupport.DecompileOutcome;
import me.naptila.jadxmcp.mcp.tools.SafeDecompileSupport.EffectivePipelineOptions;
import me.naptila.jadxmcp.mcp.tools.SafeDecompileSupport.PipelineOverrides;
import jadx.api.ICodeInfo;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.metadata.ICodeAnnotation;
import jadx.api.metadata.annotations.NodeDeclareRef;
import jadx.core.dex.nodes.ClassNode;
import me.naptila.jadxmcp.mcp.util.ConditionalReadSupport;
import me.naptila.jadxmcp.mcp.util.Hashing;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.ClassLookupResult;
import me.naptila.jadxmcp.mcp.util.SourcePagingSupport;
import me.naptila.jadxmcp.mcp.util.SourcePagingSupport.PageRequest;
import me.naptila.jadxmcp.mcp.util.SourcePagingSupport.PageSlice;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decompiles a single Java/Android class to Java source code with mode override, line/char pagination,
 * structured pass/instruction diagnostics, and conditional SHA-256 reads.
 */
public final class DecompileClassTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "class_name",
            "mode",
            "replace_consts",
            "inline_methods",
            "inline_anonymous",
            "start_line",
            "max_lines",
            "max_chars",
            ConditionalReadSupport.ARGUMENT
    );
    private static final Set<String> MODES = Set.of(
            "default",
            "auto",
            "restructure",
            "simple",
            "fallback"
    );

    private final JadxSessionContext session;

    public DecompileClassTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "decompile_class";
    }

    @Override
    public String description() {
        return "Decompile a class to Java source code (supports raw/alias/slash/dot names, mode override, line/char pagination, structured diagnostics, and if_sha256).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("class_name", JsonSchemas.nonEmptyString("Target class name (dot, slash, descriptor, raw, or alias form)."));
        props.put("mode", JsonSchemas.enumString(
                List.of("default", "auto", "restructure", "simple", "fallback"),
                "default",
                "Decompilation mode ('default' uses session setting and cache; others run a one-off mode override)."
        ));
        SafeDecompileSupport.addPipelineSchemaProperties(props);
        SourcePagingSupport.addSchemaProperties(props);
        props.put(ConditionalReadSupport.ARGUMENT, ConditionalReadSupport.schemaProperty());
        return JsonSchemas.object(props, List.of("class_name"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String className = ToolArguments.requiredString(arguments, "class_name");
        String modeStr = ToolArguments.enumString(arguments, "mode", "default", MODES);
        PipelineOverrides overrides = SafeDecompileSupport.parsePipelineOverrides(arguments);
        PageRequest pageRequest = SourcePagingSupport.parse(arguments);
        String ifSha256 = ConditionalReadSupport.parse(arguments);

        JadxDecompiler decompiler = session.requireDecompiler();
        ClassLookupResult lookup = NodeLookupSupport.findClass(decompiler, className);
        if (!lookup.isFound()) {
            return ToolErrors.notFoundWithSuggestions(
                    "class_not_found",
                    "Class not found: " + className,
                    lookup.suggestions()
            );
        }

        JavaClass requestedClass = lookup.javaClass();
        EffectivePipelineOptions effectiveOpts = SafeDecompileSupport.resolveEffectiveOptions(session, modeStr, overrides);
        JavaClass codeHost = SafeDecompileSupport.resolveCodeHost(requestedClass, effectiveOpts);

        DecompileOutcome outcome = SafeDecompileSupport.decompile(session, codeHost, modeStr, overrides, true);
        String fullSource = outcome.source() != null ? outcome.source() : "";
        String effectiveMode = outcome.effectiveMode();
        String fullSha256 = Hashing.sha256(fullSource);
        DiagnosticsSummary diag = DecompilationDiagnosticsSupport.collect(requestedClass.getClassNode(), fullSource);
        JsonArray diagArray = diag.diagnostics();
        int errorCount = diag.errorCount();
        if (!outcome.ok()) {
            SafeDecompileSupport.appendOutcomeDiagnostic(diagArray, outcome);
            errorCount++;
        }
        PageSlice page = SourcePagingSupport.paginate(fullSource, pageRequest);

        String bodyStatus;
        if (!outcome.ok() || fullSource.isBlank()) {
            bodyStatus = "source_unavailable";
        } else if (errorCount > 0 || diag.hasFailures()) {
            bodyStatus = "partial_or_stub";
        } else {
            bodyStatus = "recovered_body";
        }

        boolean unrecoverableJavaBytecode = "bytecode_decode_oom".equals(outcome.failureKind());
        String fallbackHint = null;
        if (!unrecoverableJavaBytecode && (errorCount > 0 || diag.hasFailures()) && !"fallback".equals(effectiveMode)) {
            fallbackHint = "simple".equals(effectiveMode) ? "fallback" : "simple";
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("class_name", requestedClass.getFullName());
        structured.addProperty("display_class_name", requestedClass.getFullName());
        structured.addProperty("raw_class_name", requestedClass.getRawName());
        if (!codeHost.equals(requestedClass)) {
            structured.addProperty("code_host_class", codeHost.getFullName());
            structured.addProperty("raw_code_host_class", codeHost.getRawName());
            int[] innerSpan = locateInnerClassLines(outcome.codeInfo(), fullSource, requestedClass.getClassNode());
            if (innerSpan != null) {
                structured.addProperty("inner_start_line", innerSpan[0]);
                structured.addProperty("inner_end_line", innerSpan[1]);
            } else {
                structured.add("inner_start_line", JsonNull.INSTANCE);
                structured.add("inner_end_line", JsonNull.INSTANCE);
            }
        } else {
            structured.add("code_host_class", JsonNull.INSTANCE);
            structured.add("raw_code_host_class", JsonNull.INSTANCE);
        }
        structured.addProperty("mode", effectiveMode);
        structured.add("effective_options", SafeDecompileSupport.toEffectiveOptionsJson(outcome.effectiveOptions()));
        if (outcome.degradedFromMode() != null) {
            structured.addProperty("degraded_from_mode", outcome.degradedFromMode());
        }
        structured.addProperty("body_status", bodyStatus);
        structured.addProperty("source_available", !"source_unavailable".equals(bodyStatus));
        structured.addProperty("poison_class", outcome.poisoned());
        if (outcome.failureKind() != null) {
            structured.addProperty("failure_kind", outcome.failureKind());
        } else {
            structured.add("failure_kind", JsonNull.INSTANCE);
        }
        structured.addProperty("decompilation_error_count", errorCount);
        structured.addProperty("decompilation_warning_count", diag.warningCount());
        structured.addProperty("diagnostics_truncated", diag.diagnosticsTruncated());
        structured.add("decompilation_diagnostics", diagArray);
        if (fallbackHint != null) {
            structured.addProperty("fallback_mode_hint", fallbackHint);
        } else {
            structured.add("fallback_mode_hint", JsonNull.INSTANCE);
        }
        structured.addProperty("assembly_fallback_tool", "get_class_smali");
        SourcePagingSupport.applyMetadata(structured, page, fullSha256);
        if (page.totalLines() > 0 && pageRequest.startLine() > page.totalLines()) {
            structured.addProperty("start_line_out_of_range", true);
        }
        structured.addProperty("unchanged", false);
        structured.addProperty("source", page.text());

        if (ConditionalReadSupport.matches(ifSha256, fullSha256)) {
            ConditionalReadSupport.markUnchanged(structured, "source", "decompilation_diagnostics");
            return McpTool.successResult(
                    String.format("Decompiled source for %s is unchanged (sha256=%s).", requestedClass.getFullName(), fullSha256),
                    structured
            );
        }

        if (!outcome.ok()) {
            String msg = String.format(
                    "Java source decompilation is unavailable for %s (failure_kind=%s): %s Inspect bytecode disassembly with get_class_smali.",
                    requestedClass.getFullName(),
                    outcome.failureKind(),
                    outcome.errorMessage() != null ? outcome.errorMessage() : "decompilation aborted"
            );
            return McpTool.successResult(msg, structured);
        }

        String pageNote = page.truncated()
                ? String.format(" [lines %d..%d of %d, next_line=%s]",
                        page.startLine(), page.endLine(), page.totalLines(),
                        page.nextLine() != null ? page.nextLine().toString() : "none")
                : "";
        return McpTool.successResult(
                String.format("Decompiled %s (%d lines, mode=%s, status=%s)%s.",
                        requestedClass.getFullName(), page.totalLines(), effectiveMode, bodyStatus, pageNote),
                structured
        );
    }

    private static int[] locateInnerClassLines(ICodeInfo codeInfo, String code, ClassNode innerNode) {
        if (codeInfo == null || code == null || code.isEmpty() || innerNode == null) {
            return null;
        }
        String targetRaw = innerNode.getRawName();
        Integer declPos = null;
        for (Map.Entry<Integer, ICodeAnnotation> entry : DecompileMethodTool.ascendingMetadataEntries(codeInfo.getCodeMetadata())) {
            int pos = entry.getKey();
            if (pos < 0 || pos >= code.length()) {
                continue;
            }
            if (entry.getValue() instanceof NodeDeclareRef declRef
                    && declRef.getNode() instanceof ClassNode cn
                    && targetRaw.equals(cn.getRawName())) {
                declPos = pos;
                break;
            }
        }
        if (declPos == null) {
            int rawPos = innerNode.getDefPosition();
            if (rawPos > 0 && rawPos < code.length()) {
                declPos = rawPos;
            }
        }
        if (declPos == null) {
            return null;
        }
        int endPos = DecompileMethodTool.sliceEndByBraces(code, declPos);
        int startLine = DecompileMethodTool.lineNumberAt(code, declPos);
        int endLine = DecompileMethodTool.lineNumberAt(code, Math.max(declPos, endPos - 1));
        return new int[]{startLine, endLine};
    }

    static JavaClass resolveCodeHost(JavaClass cls) {
        if (!cls.getClassNode().isInner()) {
            return cls;
        }
        JavaClass parent = cls.getCodeParent();
        return parent != null ? parent : cls.getTopParentClass();
    }

    static int countLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int lines = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                lines++;
            }
        }
        return lines;
    }
}
