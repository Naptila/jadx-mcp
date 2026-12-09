package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.ICodeInfo;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.JavaMethod;
import jadx.api.data.ICodeComment;
import jadx.api.data.IJavaCodeRef;
import jadx.api.data.IJavaNodeRef;
import jadx.api.metadata.ICodeAnnotation;
import jadx.api.metadata.ICodeMetadata;
import jadx.api.metadata.ICodeNodeRef;
import jadx.api.metadata.annotations.NodeDeclareRef;
import jadx.core.dex.attributes.AType;
import jadx.core.dex.attributes.nodes.MethodReplaceAttr;
import jadx.core.dex.info.AccessInfo;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.tools.DecompilationDiagnosticsSupport.DiagnosticsSummary;
import me.naptila.jadxmcp.mcp.tools.SafeDecompileSupport.DecompileOutcome;
import me.naptila.jadxmcp.mcp.tools.SafeDecompileSupport.EffectivePipelineOptions;
import me.naptila.jadxmcp.mcp.tools.SafeDecompileSupport.PipelineOverrides;
import me.naptila.jadxmcp.mcp.util.ConditionalReadSupport;
import me.naptila.jadxmcp.mcp.util.Hashing;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.ClassLookupResult;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.MethodLookupResult;
import me.naptila.jadxmcp.mcp.util.SourcePagingSupport;
import me.naptila.jadxmcp.mcp.util.SourcePagingSupport.PageRequest;
import me.naptila.jadxmcp.mcp.util.SourcePagingSupport.PageSlice;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;

/**
 * Extracts decompiled Java source for a single method with node-verified slicing, mode override,
 * structured pass/instruction failure reporting, and line/character pagination.
 */
public final class DecompileMethodTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "class_name",
            "method_name",
            "method_short_id",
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

    public DecompileMethodTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "decompile_method";
    }

    @Override
    public String description() {
        return "Decompile a single method from a class by method_name or exact method_short_id (supports mode override, pagination, and structured failure/stub status).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("class_name", JsonSchemas.nonEmptyString("Declaring class name (dot, slash, raw, or alias form)."));
        props.put("method_name", JsonSchemas.string("Method name (alias or raw name) or full short ID."));
        props.put("method_short_id", JsonSchemas.string("Exact JADX method short ID for disambiguating overloads, e.g. 'a(Ljava/lang/String;I)V'."));
        props.put("mode", JsonSchemas.enumString(
                List.of("default", "auto", "restructure", "simple", "fallback"),
                "default",
                "Decompilation mode ('default' uses session setting; 'simple' or 'fallback' recovers failed restructuring/instructions)."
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
        String methodName = ToolArguments.optionalString(arguments, "method_name");
        String methodShortId = ToolArguments.optionalString(arguments, "method_short_id");
        String modeStr = ToolArguments.enumString(arguments, "mode", "default", MODES);
        PipelineOverrides overrides = SafeDecompileSupport.parsePipelineOverrides(arguments);
        PageRequest pageRequest = SourcePagingSupport.parse(arguments);
        String ifSha256 = ConditionalReadSupport.parse(arguments);

        if (methodName == null && methodShortId == null) {
            throw new IllegalArgumentException("either method_name or method_short_id is required");
        }

        JadxDecompiler decompiler = session.requireDecompiler();
        ClassLookupResult classLookup = NodeLookupSupport.findClass(decompiler, className);
        if (!classLookup.isFound()) {
            return ToolErrors.notFoundWithSuggestions(
                    "class_not_found",
                    "Class not found: " + className,
                    classLookup.suggestions()
            );
        }

        JavaClass cls = classLookup.javaClass();
        MethodLookupResult methodLookup = NodeLookupSupport.findMethod(decompiler, cls, methodName, methodShortId);
        if (methodLookup.isAmbiguous()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "ambiguous_method");
            err.addProperty(
                    "message",
                    "Multiple overloaded methods matched in " + cls.getFullName()
                            + "; pass method_short_id to disambiguate."
            );
            err.add("candidates", NodeLookupSupport.formatMethodNodeCandidates(methodLookup.candidates()));
            return McpTool.errorResult(err.get("message").getAsString(), err);
        }
        if (!methodLookup.isFound()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "method_not_found");
            err.addProperty("message", "Method not found in " + cls.getFullName());
            err.add("available_methods", NodeLookupSupport.formatMethodNodeCandidates(methodLookup.candidates()));
            return McpTool.errorResult(err.get("message").getAsString(), err);
        }

        JavaMethod method = methodLookup.method();
        MethodNode mthNode = method.getMethodNode();
        MethodInfo info = mthNode.getMethodInfo();
        AccessInfo acc = mthNode.getAccessFlags();
        EffectivePipelineOptions effectiveOpts = SafeDecompileSupport.resolveEffectiveOptions(session, modeStr, overrides);
        JavaClass codeHost = SafeDecompileSupport.resolveCodeHost(cls, effectiveOpts);

        DecompileOutcome outcome = SafeDecompileSupport.decompile(session, codeHost, modeStr, overrides, true);
        String effectiveMode = outcome.effectiveMode();
        ICodeInfo hostCodeInfo = outcome.codeInfo();
        String hostCode = outcome.source() != null ? outcome.source() : "";
        MethodNode postDecompMth = cls.getClassNode().searchMethodByShortId(info.getShortId());
        if (postDecompMth != null) {
            mthNode = postDecompMth;
        }
        ExtractedMethod extracted = outcome.ok()
                ? extractVerifiedMethodSlice(hostCodeInfo, hostCode, cls.getClassNode(), mthNode)
                : ExtractedMethod.unavailable();

        String fullSnippet = extracted.snippet();
        DiagnosticsSummary diag = DecompilationDiagnosticsSupport.collect(mthNode, fullSnippet);
        if (!extracted.foundInHost() && diag.diagnostics().isEmpty()) {
            // Also check class-level diagnostics when a static initializer or method failed before declaration emission.
            DiagnosticsSummary clsDiag = DecompilationDiagnosticsSupport.collect(cls.getClassNode(), null);
            if (!clsDiag.diagnostics().isEmpty()) {
                diag = clsDiag;
            }
        }
        JsonArray diagArray = diag.diagnostics();
        int errorCount = diag.errorCount();
        if (!outcome.ok()) {
            SafeDecompileSupport.appendOutcomeDiagnostic(diagArray, outcome);
            errorCount++;
        }

        boolean isDeclarationOnly = extracted.foundInHost()
                && (acc.isNative() || acc.isAbstract() || (mthNode.isNoCode() && errorCount == 0 && !diag.hasFailures()));
        String bodyStatus;
        if (!outcome.ok() || !extracted.foundInHost() || fullSnippet.isBlank()) {
            bodyStatus = "source_unavailable";
        } else if (errorCount > 0 || diag.hasFailures()) {
            bodyStatus = "partial_or_stub";
        } else if (isDeclarationOnly) {
            bodyStatus = "declaration_only";
        } else {
            bodyStatus = "recovered_body";
        }

        boolean unrecoverableJavaBytecode = "bytecode_decode_oom".equals(outcome.failureKind());
        String fallbackHint = null;
        if (!unrecoverableJavaBytecode && ("source_unavailable".equals(bodyStatus) || "partial_or_stub".equals(bodyStatus))) {
            if (!"fallback".equals(effectiveMode)) {
                fallbackHint = "simple".equals(effectiveMode) ? "fallback" : "simple";
            }
        }

        String fullSha256 = Hashing.sha256(fullSnippet);
        PageSlice page = SourcePagingSupport.paginate(fullSnippet, pageRequest);

        JsonObject structured = new JsonObject();
        structured.addProperty("class_name", cls.getFullName());
        structured.addProperty("display_class_name", cls.getFullName());
        structured.addProperty("raw_class_name", cls.getRawName());
        structured.addProperty("method_name", mthNode.getAlias());
        structured.addProperty("display_method_name", mthNode.getAlias());
        structured.addProperty("raw_method_name", info.getName());
        structured.addProperty("method_short_id", info.getShortId());
        structured.addProperty("raw_short_id", info.getShortId());
        structured.addProperty("signature", info.makeSignature(true));
        structured.addProperty("access_flags", acc.makeString(true).trim());
        structured.addProperty("is_native", acc.isNative());
        structured.addProperty("is_abstract", acc.isAbstract());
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
        if (extracted.hostStartLine() != null) {
            structured.addProperty("host_start_line", extracted.hostStartLine());
        } else {
            structured.add("host_start_line", JsonNull.INSTANCE);
        }
        if (extracted.hostEndLine() != null) {
            structured.addProperty("host_end_line", extracted.hostEndLine());
        } else {
            structured.add("host_end_line", JsonNull.INSTANCE);
        }
        structured.addProperty("decompilation_error_count", errorCount);
        structured.addProperty("decompilation_warning_count", diag.warningCount());
        structured.addProperty("diagnostics_truncated", diag.diagnosticsTruncated());
        structured.add("decompilation_diagnostics", diagArray);
        JsonArray attachedComments = collectAttachedMethodComments(cls.getRawName(), info.getShortId(), fullSnippet);
        if (!attachedComments.isEmpty()) {
            structured.add("attached_comments", attachedComments);
        }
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
                    String.format("Decompiled method %s#%s is unchanged (sha256=%s).",
                            cls.getFullName(), mthNode.getAlias(), fullSha256),
                    structured
            );
        }

        if ("source_unavailable".equals(bodyStatus)) {
            String msg = unrecoverableJavaBytecode
                    ? String.format(
                            "Java source body is unavailable for %s#%s (%s). Inspect full bytecode disassembly via get_class_smali.",
                            cls.getFullName(),
                            info.getShortId(),
                            outcome.errorMessage() != null ? outcome.errorMessage() : "bytecode decoder failure"
                    )
                    : String.format(
                            "Java source body is unavailable for %s#%s in mode=%s (method was omitted, inlined, or failed instruction decoding). %s",
                            cls.getFullName(),
                            info.getShortId(),
                            effectiveMode,
                            fallbackHint != null
                                    ? "Retry with mode='" + fallbackHint + "' or inspect bytecode via get_class_smali."
                                    : "Inspect bytecode via get_class_smali."
                    );
            return McpTool.successResult(msg, structured);
        }

        String pageNote = page.truncated()
                ? String.format(" [lines %d..%d of %d, next_line=%s]",
                        page.startLine(), page.endLine(), page.totalLines(),
                        page.nextLine() != null ? page.nextLine().toString() : "none")
                : "";
        return McpTool.successResult(
                String.format("Decompiled %s#%s (%d lines, mode=%s, status=%s)%s.",
                        cls.getFullName(), mthNode.getAlias(), page.totalLines(), effectiveMode, bodyStatus, pageNote),
                structured
        );
    }

    private static ExtractedMethod extractVerifiedMethodSlice(ICodeInfo codeInfo,
                                                              String code,
                                                              ClassNode declaringClass,
                                                              MethodNode targetMethod) {
        if (codeInfo == null || code.isEmpty()) {
            return ExtractedMethod.unavailable();
        }
        ICodeMetadata metadata = codeInfo.getCodeMetadata();
        Collection<Map.Entry<Integer, ICodeAnnotation>> orderedEntries = ascendingMetadataEntries(metadata);

        Integer methodDeclPos = null;
        Integer classDeclPos = null;
        String targetRawCls = declaringClass.getRawName();
        String targetShortId = targetMethod.getMethodInfo().getShortId();
        MethodReplaceAttr replaceAttr = targetMethod.get(AType.METHOD_REPLACE);
        MethodNode replacedMth = replaceAttr != null ? replaceAttr.getReplaceMth() : null;
        String replacedRawCls = replacedMth != null ? replacedMth.getParentClass().getRawName() : null;
        String replacedShortId = replacedMth != null ? replacedMth.getMethodInfo().getShortId() : null;

        for (Map.Entry<Integer, ICodeAnnotation> entry : orderedEntries) {
            int pos = entry.getKey();
            if (pos < 0 || pos >= code.length()) {
                continue;
            }
            ICodeAnnotation ann = entry.getValue();
            if (ann instanceof NodeDeclareRef declRef) {
                ICodeNodeRef node = declRef.getNode();
                if (classDeclPos == null && matchesClassNode(node, targetRawCls)) {
                    classDeclPos = pos;
                } else if (methodDeclPos == null
                        && (matchesMethodNode(node, targetRawCls, targetShortId)
                        || (replacedRawCls != null && matchesMethodNode(node, replacedRawCls, replacedShortId)))) {
                    methodDeclPos = pos;
                }
            }
        }

        // Only accept fallback getDefPosition() when strictly positive (> 0) and metadata lacked NodeDeclareRef.
        if (methodDeclPos == null) {
            int rawDefPos = targetMethod.getDefPosition();
            if (rawDefPos > 0 && rawDefPos < code.length() && looksLikeMethodHeader(code, rawDefPos, targetMethod)) {
                methodDeclPos = rawDefPos;
            }
        }
        if (methodDeclPos == null) {
            return ExtractedMethod.unavailable();
        }

        int classBodyStart = 0;
        if (classDeclPos != null && classDeclPos < methodDeclPos) {
            int openBrace = code.indexOf('{', classDeclPos);
            if (openBrace >= 0 && openBrace < methodDeclPos) {
                int nlAfterBrace = code.indexOf('\n', openBrace);
                classBodyStart = (nlAfterBrace >= 0 && nlAfterBrace + 1 <= methodDeclPos)
                        ? nlAfterBrace + 1
                        : openBrace + 1;
            }
        } else {
            // Even without classDeclPos metadata, never walk backward across an enclosing class '{'.
            int openBrace = findEnclosingClassBraceBefore(code, methodDeclPos);
            if (openBrace >= 0) {
                int nlAfterBrace = code.indexOf('\n', openBrace);
                classBodyStart = (nlAfterBrace >= 0 && nlAfterBrace + 1 <= methodDeclPos)
                        ? nlAfterBrace + 1
                        : openBrace + 1;
            }
        }

        int startOffset = findMethodStartWithLeadingAnnotationsAndComments(code, methodDeclPos, classBodyStart);
        int endOffset = sliceEndByBraces(code, methodDeclPos);
        if (endOffset <= startOffset || endOffset > code.length()) {
            return ExtractedMethod.unavailable();
        }

        String snippet = trimCommonBlankEdges(code.substring(startOffset, endOffset));
        if (snippet.isBlank()) {
            return ExtractedMethod.unavailable();
        }
        int hostStartLine = lineNumberAt(code, startOffset);
        int hostEndLine = lineNumberAt(code, Math.max(startOffset, endOffset - 1));
        return new ExtractedMethod(true, snippet, hostStartLine, hostEndLine);
    }

    private static boolean matchesClassNode(Object candidate, String rawClassName) {
        return candidate instanceof ClassNode cn && rawClassName.equals(cn.getRawName());
    }

    private static boolean matchesMethodNode(Object candidate, String rawClassName, String shortId) {
        if (!(candidate instanceof MethodNode mn)) {
            return false;
        }
        return shortId.equals(mn.getMethodInfo().getShortId())
                && rawClassName.equals(mn.getParentClass().getRawName());
    }

    private static boolean looksLikeMethodHeader(String code, int defPos, MethodNode target) {
        int lineStart = code.lastIndexOf('\n', Math.max(0, defPos - 1)) + 1;
        int lineEnd = code.indexOf('\n', defPos);
        if (lineEnd < 0) {
            lineEnd = code.length();
        }
        String line = code.substring(lineStart, lineEnd).trim();
        if (line.startsWith("package ") || line.startsWith("import ") || line.contains(" class ")) {
            return false;
        }
        if (target.getMethodInfo().isClassInit()) {
            return line.startsWith("static");
        }
        return line.contains("(");
    }

    private static int findEnclosingClassBraceBefore(String code, int methodDeclPos) {
        int lineStart = code.lastIndexOf('\n', Math.max(0, methodDeclPos - 1));
        if (lineStart <= 0) {
            return -1;
        }
        // Scan backwards from the previous line to locate an unmatched '{' (the enclosing class opening brace).
        int braceBalance = 0;
        for (int i = lineStart; i >= 0; i--) {
            char c = code.charAt(i);
            if (c == '}') {
                braceBalance++;
            } else if (c == '{') {
                if (braceBalance == 0) {
                    return i;
                }
                braceBalance--;
            }
        }
        return -1;
    }

    private static int findMethodStartWithLeadingAnnotationsAndComments(String code,
                                                                        int methodDeclPos,
                                                                        int minOffset) {
        int currentLineStart = code.lastIndexOf('\n', Math.max(0, methodDeclPos - 1));
        currentLineStart = currentLineStart < 0 ? 0 : currentLineStart + 1;
        if (currentLineStart <= minOffset) {
            return Math.max(minOffset, currentLineStart);
        }

        int start = currentLineStart;
        boolean inMultilineComment = false;
        while (start > minOffset) {
            int prevLineEnd = start - 1;
            if (prevLineEnd > minOffset && code.charAt(prevLineEnd - 1) == '\r') {
                prevLineEnd--;
            }
            int prevLineStart = code.lastIndexOf('\n', Math.max(0, prevLineEnd - 1));
            prevLineStart = prevLineStart < 0 ? 0 : prevLineStart + 1;
            if (prevLineStart < minOffset) {
                break;
            }
            String trimmed = code.substring(prevLineStart, prevLineEnd).trim();
            if (inMultilineComment) {
                start = prevLineStart;
                if (trimmed.startsWith("/*")) {
                    inMultilineComment = false;
                }
                continue;
            }
            if (trimmed.isEmpty()) {
                break;
            }
            if (trimmed.startsWith("//") || trimmed.startsWith("@") || (trimmed.startsWith("/*") && trimmed.endsWith("*/"))) {
                start = prevLineStart;
                continue;
            }
            if (trimmed.endsWith("*/")) {
                inMultilineComment = true;
                start = prevLineStart;
                if (trimmed.startsWith("/*")) {
                    inMultilineComment = false;
                }
                continue;
            }
            break;
        }
        return Math.max(minOffset, start);
    }

    static Collection<Map.Entry<Integer, ICodeAnnotation>> ascendingMetadataEntries(ICodeMetadata metadata) {
        if (metadata == null) {
            return List.of();
        }
        Map<Integer, ICodeAnnotation> map = metadata.getAsMap();
        if (map == null || map.isEmpty()) {
            return List.of();
        }
        if (map instanceof NavigableMap<Integer, ICodeAnnotation> nav) {
            if (nav.size() > 1 && nav.firstKey() > nav.lastKey()) {
                return nav.descendingMap().entrySet();
            }
            return nav.entrySet();
        }
        List<Map.Entry<Integer, ICodeAnnotation>> sorted = new ArrayList<>(map.entrySet());
        sorted.sort(Comparator.comparingInt(Map.Entry::getKey));
        return sorted;
    }

    static int sliceEndByBraces(String code, int defPos) {
        int depth = 0;
        boolean seenBrace = false;
        boolean inString = false;
        boolean inChar = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;

        for (int i = defPos; i < code.length(); i++) {
            char c = code.charAt(i);
            char next = (i + 1 < code.length()) ? code.charAt(i + 1) : '\0';

            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                if (c == '\\') {
                    i++;
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }

            if (c == '/' && next == '/') {
                inLineComment = true;
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                i++;
                continue;
            }
            if (c == '"') {
                inString = true;
                continue;
            }
            if (c == '\'') {
                inChar = true;
                continue;
            }

            if (!seenBrace && c == ';') {
                int nl = code.indexOf('\n', i);
                return nl < 0 ? i + 1 : nl;
            }
            if (c == '{') {
                seenBrace = true;
                depth++;
            } else if (c == '}' && seenBrace) {
                depth--;
                if (depth == 0) {
                    int nl = code.indexOf('\n', i);
                    return nl < 0 ? i + 1 : nl;
                }
            }
        }
        return code.length();
    }

    private static String trimCommonBlankEdges(String text) {
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) {
            end--;
        }
        return text.substring(0, end);
    }

    private JsonArray collectAttachedMethodComments(String rawClassName, String shortId, String emittedSnippet) {
        JsonArray arr = new JsonArray();
        for (ICodeComment comment : session.codeData().getComments()) {
            IJavaNodeRef ref = comment.getNodeRef();
            if (ref != null
                    && ref.getType() == IJavaNodeRef.RefType.METHOD
                    && rawClassName.equals(ref.getDeclaringClass())
                    && shortId.equals(ref.getShortId())) {
                JsonObject item = new JsonObject();
                item.addProperty("comment", comment.getComment());
                item.addProperty("style", comment.getStyle() != null ? comment.getStyle().name().toLowerCase(Locale.ROOT) : "line");
                IJavaCodeRef codeRef = comment.getCodeRef();
                if (codeRef != null && codeRef.getAttachType() != null && "INSN".equals(codeRef.getAttachType().name())) {
                    item.addProperty("insn_offset", codeRef.getIndex());
                } else {
                    item.add("insn_offset", JsonNull.INSTANCE);
                }
                boolean rendered = emittedSnippet != null
                        && comment.getComment() != null
                        && !comment.getComment().isEmpty()
                        && emittedSnippet.contains(comment.getComment());
                item.addProperty("rendered_in_source", rendered);
                arr.add(item);
            }
        }
        return arr;
    }

    static int lineNumberAt(String code, int offset) {
        int line = 1;
        int bound = Math.min(offset, code.length());
        for (int i = 0; i < bound; i++) {
            if (code.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    private record ExtractedMethod(
            boolean foundInHost,
            String snippet,
            Integer hostStartLine,
            Integer hostEndLine
    ) {
        static ExtractedMethod unavailable() {
            return new ExtractedMethod(false, "", null, null);
        }
    }
}
