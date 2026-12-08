package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaPackage;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Lists Java packages in the loaded JADX workspace with class counts and pagination.
 */
public final class ListPackagesTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of("filter", "regex", "offset", "limit");
    private final JadxSessionContext session;

    public ListPackagesTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "list_packages";
    }

    @Override
    public String description() {
        return "List packages in the JADX workspace (both current alias and raw package names) with direct class counts.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("filter", JsonSchemas.string("Optional case-insensitive substring or regex filter matched against alias and raw package names."));
        props.put("regex", JsonSchemas.bool(false, "Interpret filter as a regular expression."));
        props.put("offset", JsonSchemas.integer(0, 1_000_000, 0, "Zero-based pagination offset."));
        props.put("limit", JsonSchemas.integer(1, 2000, 200, "Maximum packages to return."));
        return JsonSchemas.object(props, List.of());
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String filter = ToolArguments.optionalString(arguments, "filter");
        boolean regex = ToolArguments.bool(arguments, "regex", false);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, 1_000_000);
        int limit = ToolArguments.integer(arguments, "limit", 200, 1, 2000);

        Predicate<String> matcher;
        try {
            matcher = buildMatcher(filter, regex);
        } catch (PatternSyntaxException ex) {
            return ToolErrors.error("invalid_regex", "Invalid filter regex: " + ex.getDescription());
        }

        JadxDecompiler decompiler = session.requireDecompiler();
        List<JavaPackage> allPackages = new ArrayList<>(decompiler.getPackages());
        allPackages.sort(Comparator.comparing(JavaPackage::getFullName));

        List<JavaPackage> matched = new ArrayList<>();
        for (JavaPackage pkg : allPackages) {
            ToolCancellation.checkCancelled();
            if (matcher.test(pkg.getFullName()) || matcher.test(pkg.getRawFullName())) {
                matched.add(pkg);
            }
        }

        int total = matched.size();
        int end = Math.min(total, offset + limit);
        List<JavaPackage> slice = offset < total ? matched.subList(offset, end) : List.of();

        JsonArray items = new JsonArray();
        for (JavaPackage pkg : slice) {
            String rawPkg = pkg.getRawFullName();
            boolean isDefaultPkg = pkg.isDefault() || rawPkg == null || rawPkg.isEmpty() || "defpackage".equals(rawPkg);
            JsonObject obj = new JsonObject();
            obj.addProperty("full_name", pkg.getFullName());
            obj.addProperty("raw_name", rawPkg != null ? rawPkg : "");
            obj.addProperty("class_count", pkg.getClasses().size());
            obj.addProperty("subpackage_count", pkg.getSubPackages().size());
            obj.addProperty("is_default", isDefaultPkg);
            items.add(obj);
        }

        boolean hasMore = end < total;
        JsonObject structured = new JsonObject();
        structured.add("packages", items);
        structured.addProperty("total_matching", total);
        structured.addProperty("offset", offset);
        structured.addProperty("limit", limit);
        structured.addProperty("returned_count", slice.size());
        structured.addProperty("has_more", hasMore);
        structured.addProperty("truncated", hasMore);
        if (hasMore) {
            structured.addProperty("next_offset", end);
        } else {
            structured.add("next_offset", com.google.gson.JsonNull.INSTANCE);
        }

        return McpTool.successResult(
                String.format("Returned %d of %d matching packages.", slice.size(), total),
                structured
        );
    }

    static Predicate<String> buildMatcher(String filter, boolean regex) {
        if (filter == null || filter.isBlank()) {
            return s -> true;
        }
        String normalized = filter.trim();
        if (regex) {
            Pattern pattern = Pattern.compile(normalized, Pattern.CASE_INSENSITIVE);
            return s -> s != null && pattern.matcher(s).find();
        }
        String needle = normalized.toLowerCase(Locale.ROOT);
        return s -> s != null && s.toLowerCase(Locale.ROOT).contains(needle);
    }
}
