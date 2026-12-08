package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.ICodeInfo;
import jadx.api.JadxDecompiler;
import jadx.api.ResourceType;
import jadx.core.xmlgen.ResContainer;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.tools.ResourceSupport.LoadedResourceContent;
import me.naptila.jadxmcp.mcp.tools.ResourceSupport.VirtualResourceEntry;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.PatternSyntaxException;

/**
 * Searches decoded AndroidManifest.xml, resources.arsc XML tables, binary XML layouts, and text assets.
 */
public final class SearchResourcesTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "query",
            "regex",
            "case_sensitive",
            "path_filter",
            "max_resource_size_kb",
            "offset",
            "limit"
    );

    private final JadxSessionContext session;

    public SearchResourcesTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "search_resources";
    }

    @Override
    public String description() {
        return "Search strings, URLs, keys, or XML tags across decoded AndroidManifest.xml, resources.arsc XML subfiles, layouts, and text assets.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("query", JsonSchemas.nonEmptyString("Text or regex pattern to search in decoded resources."));
        props.put("regex", JsonSchemas.bool(false, "Interpret query as a regular expression."));
        props.put("case_sensitive", JsonSchemas.bool(false, "Enable case-sensitive matching."));
        props.put("path_filter", JsonSchemas.string("Optional case-insensitive substring filter on resource path (e.g. 'res/values/' or 'assets/')."));
        props.put("max_resource_size_kb", JsonSchemas.integer(1, 32_768, 2048, "Skip raw non-XML files larger than this size in KiB."));
        props.put("offset", JsonSchemas.integer(0, 1_000_000, 0, "Zero-based match offset for pagination."));
        props.put("limit", JsonSchemas.integer(1, 500, 100, "Maximum matching resource lines to return."));
        return JsonSchemas.object(props, List.of("query"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String rawQuery = ToolArguments.requiredString(arguments, "query");
        String query = NodeLookupSupport.unescapeUnicode(rawQuery);
        boolean regex = ToolArguments.bool(arguments, "regex", false);
        boolean caseSensitive = ToolArguments.bool(arguments, "case_sensitive", false);
        String pathFilter = ToolArguments.optionalString(arguments, "path_filter");
        Predicate<String> pathMatcher = ListPackagesTool.buildMatcher(pathFilter, false);
        int maxSizeKb = ToolArguments.integer(arguments, "max_resource_size_kb", 2048, 1, 32_768);
        long maxBytes = maxSizeKb * 1024L;
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, 1_000_000);
        int limit = ToolArguments.integer(arguments, "limit", 100, 1, 500);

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
        List<VirtualResourceEntry> entries = ResourceSupport.collectEntries(decompiler, true);
        JsonArray matches = new JsonArray();
        int scannedResources = 0;
        int matchIndex = 0;
        boolean hasMore = false;

        outer:
        for (VirtualResourceEntry entry : entries) {
            ToolCancellation.checkCancelled();
            if (!entry.virtualArscEntry() && ResourceType.ARSC.name().equals(entry.type())) {
                continue;
            }
            if (ResourceType.LIB.name().equals(entry.type()) || ResourceType.CODE.name().equals(entry.type())) {
                continue;
            }
            if (pathFilter != null && !pathMatcher.test(entry.path()) && !pathMatcher.test(entry.originalPath())) {
                continue;
            }
            if (!entry.virtualArscEntry()
                    && entry.compressedSize() > maxBytes
                    && !ResourceType.MANIFEST.name().equals(entry.type())
                    && !ResourceType.XML.name().equals(entry.type())) {
                continue;
            }

            String text = extractSearchableText(entry, maxBytes);
            if (text == null || text.isEmpty()) {
                continue;
            }

            scannedResources++;
            int lineNum = 0;
            int pos = 0;
            int len = text.length();
            while (pos < len) {
                int nextNl = text.indexOf('\n', pos);
                int lineEnd = nextNl < 0 ? len : nextNl;
                lineNum++;
                String line = text.substring(pos, lineEnd);
                if (line.endsWith("\r")) {
                    line = line.substring(0, line.length() - 1);
                }
                if (linePredicate.test(line)) {
                    if (matchIndex >= offset) {
                        if (matches.size() < limit) {
                            JsonObject item = new JsonObject();
                            item.addProperty("path", entry.path());
                            item.addProperty("original_path", entry.originalPath());
                            item.addProperty("type", entry.type());
                            item.addProperty("line_number", lineNum);
                            String trimmed = line.strip();
                            item.addProperty("line_text", trimmed.length() <= 400 ? trimmed : trimmed.substring(0, 400));
                            matches.add(item);
                        } else {
                            hasMore = true;
                            break outer;
                        }
                    }
                    matchIndex++;
                }
                pos = nextNl < 0 ? len : nextNl + 1;
            }
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("query", query);
        structured.addProperty("scanned_resources", scannedResources);
        structured.addProperty("offset", offset);
        structured.addProperty("limit", limit);
        structured.addProperty("returned_count", matches.size());
        structured.addProperty("has_more", hasMore);
        structured.addProperty("truncated", hasMore);
        if (hasMore) {
            structured.addProperty("next_offset", offset + matches.size());
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        structured.add("matches", matches);

        return McpTool.successResult(
                String.format("Scanned %d resource(s); returned %d matching line(s)%s.",
                        scannedResources, matches.size(), hasMore ? " (has_more=true)" : ""),
                structured
        );
    }

    private static String extractSearchableText(VirtualResourceEntry entry, long maxBytes) {
        try {
            if (entry.virtualArscEntry() && entry.arscSubContainer() != null) {
                ResContainer sub = entry.arscSubContainer();
                ICodeInfo codeInfo = sub.getText();
                if (codeInfo != null) {
                    return codeInfo.getCodeStr();
                }
                if (sub.getDecodedData() != null && sub.getDecodedData().length <= maxBytes) {
                    return ResourceSupport.tryDecodeUtf8Text(sub.getDecodedData());
                }
                return null;
            }
            if (entry.backingFile() != null) {
                LoadedResourceContent loaded = ResourceSupport.readResourceFile(entry.backingFile(), entry.path());
                if (loaded.textContent() != null) {
                    return loaded.textContent();
                }
                if (loaded.binaryBytes() != null && loaded.binaryBytes().length <= maxBytes) {
                    return ResourceSupport.tryDecodeUtf8Text(loaded.binaryBytes());
                }
            }
        } catch (Exception ignored) {
            // Skip unreadable/corrupt individual resource entries during broad search.
        }
        return null;
    }
}
