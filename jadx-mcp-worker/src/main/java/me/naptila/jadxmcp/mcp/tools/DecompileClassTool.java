package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.DecompilationMode;
import jadx.api.ICodeInfo;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.tools.DecompilationDiagnosticsSupport.DiagnosticsSummary;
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
import java.util.Locale;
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
        SourcePagingSupport.addSchemaProperties(props);
        props.put(ConditionalReadSupport.ARGUMENT, ConditionalReadSupport.schemaProperty());
        return JsonSchemas.object(props, List.of("class_name"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String className = ToolArguments.requiredString(arguments, "class_name");
        String modeStr = ToolArguments.enumString(arguments, "mode", "default", MODES);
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
        JavaClass codeHost = resolveCodeHost(requestedClass);

        String fullSource;
        String effectiveMode;
        try {
            if ("default".equals(modeStr)) {
                ICodeInfo codeInfo = codeHost.getCodeInfo();
                fullSource = codeInfo != null ? codeInfo.getCodeStr() : "";
                effectiveMode = session.openOptions().decompilationMode().name().toLowerCase(Locale.ROOT);
            } else {
                DecompilationMode overrideMode = DecompilationMode.valueOf(modeStr.toUpperCase(Locale.ROOT));
                ICodeInfo codeInfo = codeHost.getClassNode().decompileWithMode(overrideMode);
                fullSource = codeInfo != null ? codeInfo.getCodeStr() : "";
                effectiveMode = overrideMode.name().toLowerCase(Locale.ROOT);
            }
        } catch (Exception ex) {
            return ToolErrors.error(
                    "decompile_failed",
                    "Failed to decompile " + requestedClass.getFullName() + ": "
                            + ToolErrors.safeExceptionMessage(ex)
            );
        }

        if (fullSource == null) {
            fullSource = "";
        }
        String fullSha256 = Hashing.sha256(fullSource);
        DiagnosticsSummary diag = DecompilationDiagnosticsSupport.collect(requestedClass.getClassNode(), fullSource);
        PageSlice page = SourcePagingSupport.paginate(fullSource, pageRequest);

        String bodyStatus;
        if (fullSource.isBlank()) {
            bodyStatus = "source_unavailable";
        } else if (diag.hasFailures()) {
            bodyStatus = "partial_or_stub";
        } else {
            bodyStatus = "recovered_body";
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("class_name", requestedClass.getFullName());
        structured.addProperty("display_class_name", requestedClass.getFullName());
        structured.addProperty("raw_class_name", requestedClass.getRawName());
        if (!codeHost.equals(requestedClass)) {
            structured.addProperty("code_host_class", codeHost.getFullName());
            structured.addProperty("raw_code_host_class", codeHost.getRawName());
        } else {
            structured.add("code_host_class", JsonNull.INSTANCE);
            structured.add("raw_code_host_class", JsonNull.INSTANCE);
        }
        structured.addProperty("mode", effectiveMode);
        structured.addProperty("body_status", bodyStatus);
        structured.addProperty("decompilation_error_count", diag.errorCount());
        structured.addProperty("decompilation_warning_count", diag.warningCount());
        structured.add("decompilation_diagnostics", diag.diagnostics());
        if (diag.hasFailures() && !"fallback".equals(effectiveMode)) {
            structured.addProperty("fallback_mode_hint", "simple".equals(effectiveMode) ? "fallback" : "simple");
        } else {
            structured.add("fallback_mode_hint", JsonNull.INSTANCE);
        }
        SourcePagingSupport.applyMetadata(structured, page, fullSha256);
        structured.addProperty("unchanged", false);
        structured.addProperty("source", page.text());

        if (ConditionalReadSupport.matches(ifSha256, fullSha256)) {
            ConditionalReadSupport.markUnchanged(structured, "source");
            return McpTool.successResult(
                    String.format("Decompiled source for %s is unchanged (sha256=%s).", requestedClass.getFullName(), fullSha256),
                    structured
            );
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
