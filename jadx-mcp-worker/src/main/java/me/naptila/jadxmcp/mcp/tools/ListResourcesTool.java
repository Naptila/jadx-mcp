package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.ResourceType;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.tools.ResourceSupport.VirtualResourceEntry;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.PatternSyntaxException;

/**
 * Lists archive resources and optionally expands virtual XML entries inside resources.arsc.
 */
public final class ListResourcesTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "filter",
            "regex",
            "type_filter",
            "expand_arsc",
            "offset",
            "limit"
    );
    private static final Set<String> VALID_RESOURCE_TYPES = buildValidResourceTypes();

    private final JadxSessionContext session;

    public ListResourcesTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "list_resources";
    }

    @Override
    public String description() {
        return "List resources in the workspace (AndroidManifest.xml, XML layouts, assets, native .so libraries, and virtual resources.arsc XML subfiles).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("filter", JsonSchemas.string("Optional case-insensitive substring or regex filter on resource path."));
        props.put("regex", JsonSchemas.bool(false, "Interpret filter as a regular expression."));
        props.put("type_filter", JsonSchemas.string("Optional resource type filter (e.g. MANIFEST, XML, ARSC, ARSC_SUBFILE, LIB, ASSET, UNKNOWN)."));
        props.put("expand_arsc", JsonSchemas.bool(true, "Include virtual decoded XML subfiles from resources.arsc (such as res/values/strings.xml)."));
        props.put("offset", JsonSchemas.integer(0, 1_000_000, 0, "Zero-based pagination offset."));
        props.put("limit", JsonSchemas.integer(1, 2000, 200, "Maximum resources to return."));
        return JsonSchemas.object(props, List.of());
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String filter = ToolArguments.optionalString(arguments, "filter");
        boolean regex = ToolArguments.bool(arguments, "regex", false);
        String typeFilter = ToolArguments.optionalString(arguments, "type_filter");
        String normalizedType = typeFilter != null ? typeFilter.trim().toUpperCase(Locale.ROOT) : null;
        if (normalizedType != null && !VALID_RESOURCE_TYPES.contains(normalizedType)) {
            throw new IllegalArgumentException(
                    "type_filter must be one of: " + String.join(", ", VALID_RESOURCE_TYPES)
            );
        }
        boolean expandArsc = ToolArguments.bool(arguments, "expand_arsc", true);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, 1_000_000);
        int limit = ToolArguments.integer(arguments, "limit", 200, 1, 2000);

        Predicate<String> matcher;
        try {
            matcher = ListPackagesTool.buildMatcher(filter, regex);
        } catch (PatternSyntaxException ex) {
            return ToolErrors.error("invalid_regex", "Invalid filter regex: " + ex.getDescription());
        }

        JadxDecompiler decompiler = session.requireDecompiler();
        List<VirtualResourceEntry> allEntries = ResourceSupport.collectEntries(decompiler, expandArsc);

        List<VirtualResourceEntry> matched = new ArrayList<>();
        for (VirtualResourceEntry entry : allEntries) {
            ToolCancellation.checkCancelled();
            if (normalizedType != null && !normalizedType.equals(entry.type())) {
                continue;
            }
            if (matcher.test(entry.path()) || matcher.test(entry.originalPath())) {
                matched.add(entry);
            }
        }

        int total = matched.size();
        int end = Math.min(total, offset + limit);
        List<VirtualResourceEntry> slice = offset < total ? matched.subList(offset, end) : List.of();

        JsonArray arr = new JsonArray();
        for (VirtualResourceEntry entry : slice) {
            JsonObject obj = new JsonObject();
            obj.addProperty("path", entry.path());
            obj.addProperty("original_path", entry.originalPath());
            obj.addProperty("type", entry.type());
            obj.addProperty("virtual_arsc_entry", entry.virtualArscEntry());
            if (entry.compressedSize() >= 0) {
                obj.addProperty("size_bytes", entry.compressedSize());
            }
            arr.add(obj);
        }

        boolean hasMore = end < total;
        JsonObject structured = new JsonObject();
        structured.add("resources", arr);
        structured.addProperty("total_matching", total);
        structured.addProperty("expand_arsc", expandArsc);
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
                String.format("Returned %d of %d matching resources.", slice.size(), total),
                structured
        );
    }

    private static Set<String> buildValidResourceTypes() {
        Set<String> types = new LinkedHashSet<>();
        for (ResourceType rt : ResourceType.values()) {
            types.add(rt.name());
        }
        types.add("ARSC_SUBFILE");
        return Set.copyOf(types);
    }
}
