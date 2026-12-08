package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.core.dex.nodes.ClassNode;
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
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.PatternSyntaxException;

/**
 * Lists classes in the loaded JADX workspace with package/name filtering and pagination
 * without triggering full class decompilation.
 */
public final class ListClassesTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "package_filter",
            "filter",
            "regex",
            "include_inner",
            "offset",
            "limit"
    );

    private final JadxSessionContext session;

    public ListClassesTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "list_classes";
    }

    @Override
    public String description() {
        return "List classes in the JADX workspace with both alias/deobfuscated names and raw names without decompiling.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("package_filter", JsonSchemas.string("Optional package prefix filter (dot or slash separated) matched against alias or raw package."));
        props.put("filter", JsonSchemas.string("Optional case-insensitive substring or regex filter matched against class full_name or raw_name."));
        props.put("regex", JsonSchemas.bool(false, "Interpret filter as a regular expression."));
        props.put("include_inner", JsonSchemas.bool(false, "Include nested/inner classes in addition to top-level classes."));
        props.put("offset", JsonSchemas.integer(0, 1_000_000, 0, "Zero-based pagination offset."));
        props.put("limit", JsonSchemas.integer(1, 2000, 200, "Maximum classes to return."));
        return JsonSchemas.object(props, List.of());
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String pkgFilter = ToolArguments.optionalString(arguments, "package_filter");
        String normalizedPkg = pkgFilter != null ? pkgFilter.trim().replace('/', '.') : null;
        String filter = ToolArguments.optionalString(arguments, "filter");
        boolean regex = ToolArguments.bool(arguments, "regex", false);
        boolean includeInner = ToolArguments.bool(arguments, "include_inner", false);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, 1_000_000);
        int limit = ToolArguments.integer(arguments, "limit", 200, 1, 2000);

        Predicate<String> matcher;
        try {
            matcher = ListPackagesTool.buildMatcher(filter, regex);
        } catch (PatternSyntaxException ex) {
            return ToolErrors.error("invalid_regex", "Invalid filter regex: " + ex.getDescription());
        }

        JadxDecompiler decompiler = session.requireDecompiler();
        List<JavaClass> source = includeInner
                ? decompiler.getClassesWithInners()
                : decompiler.getClasses();

        List<JavaClass> matched = new ArrayList<>();
        for (JavaClass cls : source) {
            ToolCancellation.checkCancelled();
            if (normalizedPkg != null && !matchesPackagePrefix(cls, normalizedPkg)) {
                continue;
            }
            if (matcher.test(cls.getFullName()) || matcher.test(cls.getRawName())) {
                matched.add(cls);
            }
        }
        matched.sort(Comparator.comparing(JavaClass::getFullName));

        int total = matched.size();
        int end = Math.min(total, offset + limit);
        List<JavaClass> slice = offset < total ? matched.subList(offset, end) : List.of();
        boolean hasMore = end < total;

        JsonArray items = new JsonArray();
        for (JavaClass cls : slice) {
            ClassNode node = cls.getClassNode();
            JsonObject obj = new JsonObject();
            obj.addProperty("full_name", cls.getFullName());
            obj.addProperty("display_name", node.getAlias());
            obj.addProperty("raw_name", cls.getRawName());
            obj.addProperty("package", cls.getPackage());
            obj.addProperty("raw_package", node.getClassInfo().getPackage());
            obj.addProperty("access_flags", node.getAccessFlags().makeString(true).trim());
            obj.addProperty("is_inner", node.isInner());
            obj.addProperty("inner_class_count", node.getInnerClasses().size());
            obj.addProperty("method_count", node.getMethods().size());
            obj.addProperty("field_count", node.getFields().size());
            items.add(obj);
        }

        JsonObject structured = new JsonObject();
        structured.add("classes", items);
        structured.addProperty("total_matching", total);
        structured.addProperty("include_inner", includeInner);
        structured.addProperty("offset", offset);
        structured.addProperty("limit", limit);
        structured.addProperty("returned_count", slice.size());
        structured.addProperty("has_more", hasMore);
        structured.addProperty("truncated", hasMore);
        if (hasMore) {
            structured.addProperty("next_offset", end);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }

        return McpTool.successResult(
                String.format("Returned %d of %d matching classes.", slice.size(), total),
                structured
        );
    }

    static boolean matchesPackagePrefix(JavaClass cls, String pkgPrefix) {
        return matchesNodePackagePrefix(cls.getClassNode(), pkgPrefix);
    }

    static boolean matchesNodePackagePrefix(ClassNode node, String pkgPrefix) {
        String aliasPkg = node.getPackage();
        String rawPkg = node.getClassInfo().getPackage();
        return packageMatches(aliasPkg, pkgPrefix) || packageMatches(rawPkg, pkgPrefix);
    }

    private static boolean packageMatches(String pkg, String prefix) {
        if (pkg == null) {
            return false;
        }
        return pkg.equals(prefix) || pkg.startsWith(prefix + ".");
    }
}
