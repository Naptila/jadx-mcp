package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.core.dex.info.FieldInfo;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.FieldNode;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Fast zero-decompilation structural search over class, method, and field declarations directly on {@link ClassNode}s.
 */
public final class SearchClassesAndMembersTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "query",
            "kind",
            "match",
            "case_sensitive",
            "package_filter",
            "descriptor_filter",
            "access_filter",
            "offset",
            "limit",
            "max_scanned_classes"
    );
    private static final Set<String> KINDS = Set.of("all", "class", "method", "field");
    private static final Set<String> MATCH_MODES = Set.of("exact", "contains", "regex");

    private final JadxSessionContext session;

    public SearchClassesAndMembersTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "search_classes_and_members";
    }

    @Override
    public String description() {
        return "Fast zero-decompilation structural search across class, method, and field declarations (matches both alias and raw obfuscated names, with access/descriptor filters and pagination).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("query", JsonSchemas.nonEmptyString("Symbol name or pattern to search for (pass '.*' with match='regex' to match all symbols filtered by access_filter/descriptor_filter)."));
        props.put("kind", JsonSchemas.enumString(
                List.of("all", "class", "method", "field"),
                "all",
                "Declaration category to search."
        ));
        props.put("match", JsonSchemas.enumString(
                List.of("exact", "contains", "regex"),
                "contains",
                "Matching strategy."
        ));
        props.put("case_sensitive", JsonSchemas.bool(false, "Enable case-sensitive matching."));
        props.put("package_filter", JsonSchemas.string("Optional package prefix filter."));
        props.put("descriptor_filter", JsonSchemas.string("Optional case-insensitive substring filter on method signature/short_id or field type."));
        props.put("access_filter", JsonSchemas.string("Optional case-insensitive modifier filter (e.g. 'native', 'public static', 'abstract')."));
        props.put("offset", JsonSchemas.integer(0, 1_000_000, 0, "Zero-based match offset for pagination."));
        props.put("limit", JsonSchemas.integer(1, 1000, 100, "Maximum matches to return."));
        props.put("max_scanned_classes", JsonSchemas.integer(1, 500_000, 200_000, "Work budget: maximum classes to inspect before stopping."));
        return JsonSchemas.object(props, List.of("query"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String rawQuery = ToolArguments.requiredString(arguments, "query");
        String query = NodeLookupSupport.unescapeUnicode(rawQuery.trim());
        String kind = ToolArguments.enumString(arguments, "kind", "all", KINDS);
        String matchMode = ToolArguments.enumString(arguments, "match", "contains", MATCH_MODES);
        boolean caseSensitive = ToolArguments.bool(arguments, "case_sensitive", false);
        String pkgFilter = ToolArguments.optionalString(arguments, "package_filter");
        String normalizedPkg = pkgFilter != null ? pkgFilter.trim().replace('/', '.') : null;
        String descFilter = ToolArguments.optionalString(arguments, "descriptor_filter");
        String descNeedle = descFilter != null ? descFilter.trim().toLowerCase(Locale.ROOT) : null;
        String accessFilter = ToolArguments.optionalString(arguments, "access_filter");
        String accessNeedle = accessFilter != null ? accessFilter.trim().toLowerCase(Locale.ROOT) : null;
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, 1_000_000);
        int limit = ToolArguments.integer(arguments, "limit", 100, 1, 1000);
        int maxScannedClasses = ToolArguments.integer(arguments, "max_scanned_classes", 200_000, 1, 500_000);

        Predicate<String> predicate;
        try {
            predicate = buildPredicate(query, matchMode, caseSensitive);
        } catch (PatternSyntaxException ex) {
            return ToolErrors.error("invalid_regex", "Invalid query regex: " + ex.getDescription());
        }

        boolean searchClasses = "all".equals(kind) || "class".equals(kind);
        boolean searchMethods = "all".equals(kind) || "method".equals(kind);
        boolean searchFields = "all".equals(kind) || "field".equals(kind);

        JadxDecompiler decompiler = session.requireDecompiler();
        List<ClassNode> allClassNodes = decompiler.getRoot().getClasses();
        List<JsonObject> matched = new ArrayList<>();
        int scannedClasses = 0;
        boolean budgetExhausted = false;

        for (ClassNode clsNode : allClassNodes) {
            ToolCancellation.checkCancelled();
            if (normalizedPkg != null && !ListClassesTool.matchesNodePackagePrefix(clsNode, normalizedPkg)) {
                continue;
            }
            if (scannedClasses >= maxScannedClasses) {
                budgetExhausted = true;
                break;
            }
            scannedClasses++;

            if (searchClasses) {
                if (matchesAccess(clsNode.getAccessFlags().makeString(true), accessNeedle)
                        && (predicate.test(clsNode.getAlias())
                        || predicate.test(clsNode.getFullName())
                        || predicate.test(clsNode.getRawName())
                        || predicate.test(clsNode.getClassInfo().getShortName()))) {
                    matched.add(NodeLookupSupport.describeClassNode(clsNode));
                }
            }

            if (searchMethods) {
                for (MethodNode mthNode : clsNode.getMethods()) {
                    if (!matchesAccess(mthNode.getAccessFlags().makeString(true), accessNeedle)) {
                        continue;
                    }
                    MethodInfo info = mthNode.getMethodInfo();
                    if (descNeedle != null) {
                        String sigText = (info.getShortId() + " " + info.makeSignature(true)).toLowerCase(Locale.ROOT);
                        if (!sigText.contains(descNeedle)) {
                            continue;
                        }
                    }
                    if (predicate.test(mthNode.getAlias()) || predicate.test(info.getName())) {
                        matched.add(NodeLookupSupport.describeMethodNode(mthNode));
                    }
                }
            }

            if (searchFields) {
                for (FieldNode fldNode : clsNode.getFields()) {
                    if (!matchesAccess(fldNode.getAccessFlags().makeString(true), accessNeedle)) {
                        continue;
                    }
                    FieldInfo info = fldNode.getFieldInfo();
                    if (descNeedle != null) {
                        String typeText = (info.getShortId() + " " + fldNode.getType()).toLowerCase(Locale.ROOT);
                        if (!typeText.contains(descNeedle)) {
                            continue;
                        }
                    }
                    if (predicate.test(fldNode.getAlias()) || predicate.test(info.getName())) {
                        matched.add(NodeLookupSupport.describeFieldNode(fldNode));
                    }
                }
            }
        }

        int totalMatching = matched.size();
        int end = Math.min(totalMatching, offset + limit);
        List<JsonObject> slice = offset < totalMatching ? matched.subList(offset, end) : List.of();
        boolean hasMore = end < totalMatching;
        boolean truncated = hasMore || budgetExhausted;

        JsonArray results = new JsonArray();
        for (JsonObject obj : slice) {
            results.add(obj);
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("query", query);
        structured.addProperty("kind", kind);
        structured.addProperty("match", matchMode);
        structured.addProperty("scanned_classes", scannedClasses);
        structured.addProperty("total_workspace_classes", allClassNodes.size());
        structured.addProperty("budget_exhausted", budgetExhausted);
        structured.addProperty("total_matching", totalMatching);
        structured.addProperty("offset", offset);
        structured.addProperty("limit", limit);
        structured.addProperty("returned_count", results.size());
        structured.addProperty("has_more", hasMore);
        structured.addProperty("truncated", truncated);
        if (hasMore) {
            structured.addProperty("next_offset", end);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        structured.add("matches", results);

        return McpTool.successResult(
                String.format("Scanned %d class(es); returned %d of %d symbol match(es)%s.",
                        scannedClasses,
                        results.size(),
                        totalMatching,
                        budgetExhausted ? " (max_scanned_classes budget reached)" : (hasMore ? " (has_more=true)" : "")),
                structured
        );
    }

    private static boolean matchesAccess(String flagsText, String accessNeedle) {
        if (accessNeedle == null) {
            return true;
        }
        String lower = flagsText == null ? "" : flagsText.toLowerCase(Locale.ROOT);
        for (String token : accessNeedle.split("\\s+")) {
            if (!token.isEmpty() && !lower.contains(token)) {
                return false;
            }
        }
        return true;
    }

    static Predicate<String> buildPredicate(String query, String matchMode, boolean caseSensitive) {
        return switch (matchMode) {
            case "exact" -> {
                if (caseSensitive) {
                    yield s -> s != null && s.equals(query);
                }
                yield s -> s != null && s.equalsIgnoreCase(query);
            }
            case "regex" -> {
                int flags = caseSensitive ? 0 : Pattern.CASE_INSENSITIVE;
                Pattern pattern = Pattern.compile(query, flags);
                yield s -> s != null && pattern.matcher(s).find();
            }
            default -> {
                if (caseSensitive) {
                    yield s -> s != null && s.contains(query);
                }
                String lower = query.toLowerCase(Locale.ROOT);
                yield s -> s != null && s.toLowerCase(Locale.ROOT).contains(lower);
            }
        };
    }
}
