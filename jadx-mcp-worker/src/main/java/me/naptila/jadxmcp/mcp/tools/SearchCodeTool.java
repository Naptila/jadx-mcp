package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.ICodeInfo;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.metadata.ICodeAnnotation;
import jadx.api.metadata.ICodeMetadata;
import jadx.api.metadata.ICodeNodeRef;
import jadx.api.metadata.annotations.NodeDeclareRef;
import jadx.core.dex.nodes.FieldNode;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.internal.BoundedLruCodeCache;
import me.naptila.jadxmcp.mcp.tools.SafeDecompileSupport.DecompileOutcome;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.PatternSyntaxException;

/**
 * Searches decompiled Java source lines across top-level classes with exact declaration/body line attribution,
 * bounded heap usage, work budget, and pagination cursors.
 */
public final class SearchCodeTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "query",
            "regex",
            "case_sensitive",
            "package_filter",
            "class_filter",
            "class_offset",
            "offset",
            "limit",
            "max_scanned_classes"
    );

    private final JadxSessionContext session;

    public SearchCodeTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "search_code";
    }

    @Override
    public String description() {
        return "Search decompiled Java source lines across classes (supports package_filter/class_filter pruning, exact method/declaration attribution, work budget, and offset pagination).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("query", JsonSchemas.nonEmptyString("Text or regular expression to search in decompiled Java code."));
        props.put("regex", JsonSchemas.bool(false, "Interpret query as a regular expression."));
        props.put("case_sensitive", JsonSchemas.bool(false, "Enable case-sensitive matching."));
        props.put("package_filter", JsonSchemas.string("Optional package prefix filter to narrow decompilation scope."));
        props.put("class_filter", JsonSchemas.string("Optional case-insensitive substring filter on class full_name or raw_name."));
        props.put("class_offset", JsonSchemas.integer(0, 1_000_000, 0, "Zero-based starting index into matching top-level classes for resuming budget-bounded scans via next_class_offset."));
        props.put("offset", JsonSchemas.integer(0, 1_000_000, 0, "Zero-based match offset within the scanned class window for pagination."));
        props.put("limit", JsonSchemas.integer(1, 500, 100, "Maximum matching lines to return."));
        props.put("max_scanned_classes", JsonSchemas.integer(1, 100_000, 5000, "Work budget: maximum top-level classes to decompile and scan in one call."));
        return JsonSchemas.object(props, List.of("query"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String rawQuery = ToolArguments.requiredString(arguments, "query");
        String query = NodeLookupSupport.unescapeUnicode(rawQuery);
        boolean regex = ToolArguments.bool(arguments, "regex", false);
        boolean caseSensitive = ToolArguments.bool(arguments, "case_sensitive", false);
        String pkgFilter = ToolArguments.optionalString(arguments, "package_filter");
        String normalizedPkg = pkgFilter != null ? pkgFilter.trim().replace('/', '.') : null;
        String classFilter = ToolArguments.optionalString(arguments, "class_filter");
        Predicate<String> classMatcher = ListPackagesTool.buildMatcher(classFilter, false);
        int classOffset = ToolArguments.integer(arguments, "class_offset", 0, 0, 1_000_000);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, 1_000_000);
        int limit = ToolArguments.integer(arguments, "limit", 100, 1, 500);
        int maxScanned = ToolArguments.integer(arguments, "max_scanned_classes", 5000, 1, 100_000);

        Predicate<String> linePredicate;
        try {
            linePredicate = SearchClassesAndMembersTool.buildPredicate(
                    query,
                    regex ? "regex" : "contains",
                    caseSensitive
            );
        } catch (PatternSyntaxException ex) {
            return ToolErrors.error("invalid_regex", "Invalid query regex: " + ex.getDescription());
        }

        JadxDecompiler decompiler = session.requireDecompiler();
        BoundedLruCodeCache cache = session.codeCache();
        List<JavaClass> candidateClasses = new ArrayList<>();
        for (JavaClass cls : decompiler.getClasses()) {
            if (normalizedPkg != null && !ListClassesTool.matchesPackagePrefix(cls, normalizedPkg)) {
                continue;
            }
            if (classFilter != null && !classMatcher.test(cls.getFullName()) && !classMatcher.test(cls.getRawName())) {
                continue;
            }
            candidateClasses.add(cls);
        }
        candidateClasses.sort(Comparator.comparing(JavaClass::getRawName));
        int totalCandidateClasses = candidateClasses.size();

        JsonArray matches = new JsonArray();
        List<String> failedClasses = new ArrayList<>();
        int failedClassesTotal = 0;
        int scannedClasses = 0;
        int matchIndex = 0;
        boolean hasMoreMatches = false;
        boolean budgetExhausted = false;
        Integer nextClassOffset = null;

        outer:
        for (int clsIdx = classOffset; clsIdx < totalCandidateClasses; clsIdx++) {
            ToolCancellation.checkCancelled();
            if (scannedClasses >= maxScanned) {
                budgetExhausted = true;
                nextClassOffset = clsIdx;
                break;
            }
            JavaClass cls = candidateClasses.get(clsIdx);

            boolean wasCached = cache != null
                    && (cache.contains(cls.getRawName()) || cache.contains(cls.getFullName()));
            scannedClasses++;
            DecompileOutcome outcome = SafeDecompileSupport.decompile(session, cls, "default", false);
            if (!outcome.ok()) {
                failedClassesTotal++;
                if (failedClasses.size() < 20) {
                    failedClasses.add(cls.getFullName());
                }
                continue;
            }
            ICodeInfo codeInfo = outcome.codeInfo();
            if (codeInfo == null) {
                continue;
            }
            String code = outcome.source();
            if (code == null || code.isEmpty()) {
                continue;
            }

            List<MemberSpan> spans = null;
            int lineNum = 0;
            int pos = 0;
            int len = code.length();
            try {
                while (pos < len) {
                    int nextNl = code.indexOf('\n', pos);
                    int lineEnd = nextNl < 0 ? len : nextNl;
                    lineNum++;

                    String line = code.substring(pos, lineEnd);
                    if (line.endsWith("\r")) {
                        line = line.substring(0, line.length() - 1);
                    }

                    if (linePredicate.test(line)) {
                        if (matchIndex >= offset) {
                            if (matches.size() < limit) {
                                if (spans == null) {
                                    spans = buildMemberSpans(code, codeInfo);
                                }
                                Attribution attr = resolveAttribution(spans, pos, lineEnd);
                                JsonObject item = new JsonObject();
                                item.addProperty("class_name", cls.getFullName());
                                item.addProperty("raw_class_name", cls.getRawName());
                                item.addProperty("line_number", lineNum);
                                String trimmed = line.strip();
                                item.addProperty("line_text", trimmed.length() <= 400 ? trimmed : trimmed.substring(0, 400));
                                if (attr.methodShortId() != null) {
                                    item.addProperty("enclosing_method", attr.methodShortId());
                                    item.addProperty("enclosing_method_name", attr.memberDisplayName());
                                } else {
                                    item.add("enclosing_method", JsonNull.INSTANCE);
                                    item.add("enclosing_method_name", JsonNull.INSTANCE);
                                }
                                if (attr.fieldShortId() != null) {
                                    item.addProperty("enclosing_field", attr.fieldShortId());
                                }
                                item.addProperty("location_kind", attr.locationKind());
                                matches.add(item);
                            } else {
                                hasMoreMatches = true;
                                break outer;
                            }
                        }
                        matchIndex++;
                    }
                    pos = nextNl < 0 ? len : nextNl + 1;
                }
            } finally {
                // Keep memory flat during broad sweeps across hundreds/thousands of uncached classes.
                if (!wasCached && scannedClasses > 64) {
                    SafeDecompileSupport.unloadTransientState(session, cls, false);
                }
            }
        }

        boolean hasMore = hasMoreMatches || budgetExhausted;
        boolean truncated = hasMore;
        Integer nextOffset = hasMoreMatches ? Integer.valueOf(offset + matches.size()) : null;

        JsonObject structured = new JsonObject();
        structured.addProperty("query", query);
        structured.addProperty("total_candidate_classes", totalCandidateClasses);
        structured.addProperty("class_offset", classOffset);
        structured.addProperty("scanned_classes", scannedClasses);
        structured.addProperty("budget_exhausted", budgetExhausted);
        structured.addProperty("offset", offset);
        structured.addProperty("limit", limit);
        structured.addProperty("returned_count", matches.size());
        structured.addProperty("has_more", hasMore);
        structured.addProperty("has_more_matches", hasMoreMatches);
        structured.addProperty("has_more_classes", budgetExhausted);
        structured.addProperty("truncated", truncated);
        if (nextOffset != null) {
            structured.addProperty("next_offset", nextOffset);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        if (nextClassOffset != null) {
            structured.addProperty("next_class_offset", nextClassOffset);
        } else {
            structured.add("next_class_offset", JsonNull.INSTANCE);
        }
        structured.add("matches", matches);
        structured.addProperty("failed_classes_total", failedClassesTotal);
        if (!failedClasses.isEmpty()) {
            JsonArray failed = new JsonArray();
            for (String fc : failedClasses) {
                failed.add(fc);
            }
            structured.add("failed_classes", failed);
        }

        return McpTool.successResult(
                String.format("Scanned %d/%d candidate class(es) from class_offset=%d; returned %d matching line(s)%s.",
                        scannedClasses,
                        totalCandidateClasses,
                        classOffset,
                        matches.size(),
                        budgetExhausted
                                ? " (max_scanned_classes reached; resume with class_offset=" + nextClassOffset + ")"
                                : (hasMoreMatches ? " (has_more=true; resume with offset=" + nextOffset + ")" : "")),
                structured
        );
    }

    private static List<MemberSpan> buildMemberSpans(String code, ICodeInfo codeInfo) {
        ICodeMetadata metadata = codeInfo.getCodeMetadata();
        var entries = DecompileMethodTool.ascendingMetadataEntries(metadata);
        if (entries.isEmpty()) {
            return List.of();
        }
        List<MemberSpan> spans = new ArrayList<>();

        for (Map.Entry<Integer, ICodeAnnotation> entry : entries) {
            int pos = entry.getKey();
            if (pos < 0 || pos >= code.length()) {
                continue;
            }
            ICodeAnnotation ann = entry.getValue();
            if (!(ann instanceof NodeDeclareRef decl)) {
                continue;
            }
            ICodeNodeRef node = decl.getNode();
            int lineStart = code.lastIndexOf('\n', Math.max(0, pos - 1)) + 1;
            int lineEnd = code.indexOf('\n', pos);
            if (lineEnd < 0) {
                lineEnd = code.length();
            }

            if (node instanceof MethodNode mth) {
                String shortId = mth.getMethodInfo().getShortId();
                String display = mth.getAlias();
                boolean bodyless = isBodylessDeclaration(code, pos);
                int spanEnd = bodyless
                        ? Math.max(lineEnd, DecompileMethodTool.sliceEndByBraces(code, pos))
                        : DecompileMethodTool.sliceEndByBraces(code, pos);
                spans.add(new MemberSpan(lineStart, lineEnd, spanEnd, shortId, display, null, bodyless));
            } else if (node instanceof FieldNode fld) {
                spans.add(new MemberSpan(
                        lineStart,
                        lineEnd,
                        lineEnd,
                        null,
                        fld.getAlias(),
                        fld.getFieldInfo().getShortId(),
                        true
                ));
            }
        }
        return spans;
    }

    private static boolean isBodylessDeclaration(String code, int declPos) {
        for (int i = declPos; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == ';') {
                return true;
            }
            if (c == '{') {
                return false;
            }
        }
        return true;
    }

    private static Attribution resolveAttribution(List<MemberSpan> spans, int lineStart, int lineEnd) {
        // 1) Exact declaration line match takes highest priority (handles native/abstract one-liners cleanly).
        for (MemberSpan span : spans) {
            if (lineStart == span.declLineStart() || (lineStart >= span.declLineStart() && lineEnd <= span.declLineEnd())) {
                if (span.methodShortId() != null) {
                    return new Attribution(span.methodShortId(), span.displayName(), null, "method_declaration");
                }
                if (span.fieldShortId() != null) {
                    return new Attribution(null, span.displayName(), span.fieldShortId(), "field_declaration");
                }
            }
        }

        // 2) Innermost enclosing method body span containing [lineStart, lineEnd].
        MemberSpan innermost = null;
        for (MemberSpan span : spans) {
            if (span.methodShortId() != null && !span.bodyless()
                    && lineStart >= span.declLineStart() && lineStart <= span.endOffset()) {
                if (innermost == null || (span.endOffset() - span.declLineStart()) < (innermost.endOffset() - innermost.declLineStart())) {
                    innermost = span;
                }
            }
        }
        if (innermost != null) {
            return new Attribution(innermost.methodShortId(), innermost.displayName(), null, "method_body");
        }
        return new Attribution(null, null, null, "class_scope");
    }

    private record MemberSpan(
            int declLineStart,
            int declLineEnd,
            int endOffset,
            String methodShortId,
            String displayName,
            String fieldShortId,
            boolean bodyless
    ) {}

    private record Attribution(
            String methodShortId,
            String memberDisplayName,
            String fieldShortId,
            String locationKind
    ) {}
}
