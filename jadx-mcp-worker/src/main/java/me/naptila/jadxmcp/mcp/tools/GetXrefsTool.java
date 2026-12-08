package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.ICodeInfo;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.JavaField;
import jadx.api.JavaMethod;
import jadx.api.JavaNode;
import jadx.api.metadata.ICodeAnnotation;
import jadx.api.metadata.annotations.NodeDeclareRef;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.tools.SafeDecompileSupport.DecompileOutcome;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.ClassLookupResult;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.FieldLookupResult;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.MethodLookupResult;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Cross-reference (xrefs) and call-graph analyzer for classes, methods, and fields with complete
 * pagination, total counts, cursor offsets, and truncation flags.
 */
public final class GetXrefsTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "target_type",
            "class_name",
            "method_name",
            "method_short_id",
            "field_name",
            "field_short_id",
            "direction",
            "depth",
            "include_line_numbers",
            "offset",
            "limit"
    );
    private static final Set<String> TARGET_TYPES = Set.of("auto", "class", "method", "field");
    private static final Set<String> DIRECTIONS = Set.of("both", "callers", "callees");

    private final JadxSessionContext session;

    public GetXrefsTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "get_xrefs";
    }

    @Override
    public String description() {
        return "Query cross-references (callers/usages with optional source line numbers) and method call graphs (callees, unresolved framework APIs, multi-hop depth, override hierarchies, and total/cursor pagination).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("target_type", JsonSchemas.enumString(
                List.of("auto", "class", "method", "field"),
                "auto",
                "Target symbol kind ('auto' infers method/field when member parameters are supplied, otherwise class)."
        ));
        props.put("class_name", JsonSchemas.nonEmptyString("Target or declaring class name."));
        props.put("method_name", JsonSchemas.string("Target method name when querying method xrefs."));
        props.put("method_short_id", JsonSchemas.string("Exact JADX method short ID to disambiguate overloaded methods."));
        props.put("field_name", JsonSchemas.string("Target field name when querying field xrefs."));
        props.put("field_short_id", JsonSchemas.string("Exact JADX field short ID to disambiguate fields."));
        props.put("direction", JsonSchemas.enumString(
                List.of("both", "callers", "callees"),
                "both",
                "Reference direction ('callers' = incoming references/usages; 'callees' = outgoing calls from a method)."
        ));
        props.put("depth", JsonSchemas.integer(1, 5, 1, "Call-graph traversal depth for method callers/callees."));
        props.put("include_line_numbers", JsonSchemas.bool(true, "Resolve source line numbers in referencing classes for direct (depth=1) references."));
        props.put("offset", JsonSchemas.integer(0, 1_000_000, 0, "Zero-based pagination offset into reference/caller/callee lists."));
        props.put("limit", JsonSchemas.integer(1, 1000, 200, "Maximum reference edges to return per direction."));
        return JsonSchemas.object(props, List.of("class_name"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String targetType = ToolArguments.enumString(arguments, "target_type", "auto", TARGET_TYPES);
        String className = ToolArguments.requiredString(arguments, "class_name");
        String methodName = ToolArguments.optionalString(arguments, "method_name");
        String methodShortId = ToolArguments.optionalString(arguments, "method_short_id");
        String fieldName = ToolArguments.optionalString(arguments, "field_name");
        String fieldShortId = ToolArguments.optionalString(arguments, "field_short_id");
        String direction = ToolArguments.enumString(arguments, "direction", "both", DIRECTIONS);
        int depth = ToolArguments.integer(arguments, "depth", 1, 1, 5);
        boolean includeLines = ToolArguments.bool(arguments, "include_line_numbers", true);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, 1_000_000);
        int limit = ToolArguments.integer(arguments, "limit", 200, 1, 1000);

        if ("auto".equals(targetType)) {
            if (methodName != null || methodShortId != null) {
                targetType = "method";
            } else if (fieldName != null || fieldShortId != null) {
                targetType = "field";
            } else {
                targetType = "class";
            }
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

        return switch (targetType) {
            case "method" -> executeMethodXrefs(decompiler, cls, methodName, methodShortId, direction, depth, includeLines, offset, limit);
            case "field" -> executeFieldXrefs(decompiler, cls, fieldName, fieldShortId, includeLines, offset, limit);
            default -> executeClassXrefs(cls, includeLines, offset, limit);
        };
    }

    private JsonObject executeClassXrefs(JavaClass cls, boolean includeLines, int offset, int limit) {
        EdgePage page = collectDirectUsages(cls, includeLines, offset, limit);
        JsonObject structured = new JsonObject();
        structured.add("target", NodeLookupSupport.describeNode(cls));
        structured.add("references", page.items());
        applySinglePageMetadata(structured, page, offset, limit);

        return McpTool.successResult(
                String.format("Returned %d of %d reference(s) to class %s.",
                        page.items().size(), page.totalAvailable(), cls.getFullName()),
                structured
        );
    }

    private JsonObject executeFieldXrefs(JadxDecompiler decompiler,
                                         JavaClass cls,
                                         String fieldName,
                                         String fieldShortId,
                                         boolean includeLines,
                                         int offset,
                                         int limit) {
        if (fieldName == null && fieldShortId == null) {
            throw new IllegalArgumentException("field_name or field_short_id is required when target_type='field'");
        }
        FieldLookupResult lookup = NodeLookupSupport.findField(decompiler, cls, fieldName, fieldShortId);
        if (lookup.isAmbiguous()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "ambiguous_field");
            err.addProperty("message", "Multiple fields matched in " + cls.getFullName() + "; pass field_short_id.");
            err.add("candidates", NodeLookupSupport.formatFieldNodeCandidates(lookup.candidates()));
            return McpTool.errorResult(err.get("message").getAsString(), err);
        }
        if (!lookup.isFound()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "field_not_found");
            err.addProperty("message", "Field not found in " + cls.getFullName());
            err.add("available_fields", NodeLookupSupport.formatFieldNodeCandidates(lookup.candidates()));
            return McpTool.errorResult(err.get("message").getAsString(), err);
        }

        JavaField field = lookup.field();
        EdgePage page = collectDirectUsages(field, includeLines, offset, limit);
        JsonObject structured = new JsonObject();
        structured.add("target", NodeLookupSupport.describeNode(field));
        structured.add("references", page.items());
        applySinglePageMetadata(structured, page, offset, limit);

        return McpTool.successResult(
                String.format("Returned %d of %d reference(s) to field %s#%s.",
                        page.items().size(), page.totalAvailable(), cls.getFullName(), field.getName()),
                structured
        );
    }

    private JsonObject executeMethodXrefs(JadxDecompiler decompiler,
                                          JavaClass cls,
                                          String methodName,
                                          String methodShortId,
                                          String direction,
                                          int depth,
                                          boolean includeLines,
                                          int offset,
                                          int limit) {
        if (methodName == null && methodShortId == null) {
            throw new IllegalArgumentException("method_name or method_short_id is required when target_type='method'");
        }
        MethodLookupResult lookup = NodeLookupSupport.findMethod(decompiler, cls, methodName, methodShortId);
        if (lookup.isAmbiguous()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "ambiguous_method");
            err.addProperty("message", "Multiple overloaded methods matched in " + cls.getFullName() + "; pass method_short_id.");
            err.add("candidates", NodeLookupSupport.formatMethodNodeCandidates(lookup.candidates()));
            return McpTool.errorResult(err.get("message").getAsString(), err);
        }
        if (!lookup.isFound()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "method_not_found");
            err.addProperty("message", "Method not found in " + cls.getFullName());
            err.add("available_methods", NodeLookupSupport.formatMethodNodeCandidates(lookup.candidates()));
            return McpTool.errorResult(err.get("message").getAsString(), err);
        }

        JavaMethod method = lookup.method();
        JsonObject structured = new JsonObject();
        structured.add("target", NodeLookupSupport.describeNode(method));
        structured.addProperty("direction", direction);
        structured.addProperty("depth", depth);
        structured.addProperty("offset", offset);
        structured.addProperty("limit", limit);
        structured.addProperty("calls_self", method.callsSelf());

        List<JavaMethod> allOverrides = new ArrayList<>();
        for (JavaMethod ov : method.getOverrideRelatedMethods()) {
            if (!ov.equals(method)) {
                allOverrides.add(ov);
            }
        }
        int ovTotal = allOverrides.size();
        int ovEnd = Math.min(ovTotal, offset + limit);
        List<JavaMethod> ovSlice = offset < ovTotal ? allOverrides.subList(offset, ovEnd) : List.of();
        boolean ovMore = ovEnd < ovTotal;
        JsonArray overrides = new JsonArray();
        for (JavaMethod ov : ovSlice) {
            overrides.add(NodeLookupSupport.describeNode(ov));
        }
        structured.add("override_related_methods", overrides);
        structured.addProperty("override_related_total", ovTotal);
        structured.addProperty("override_related_has_more", ovMore);

        boolean anyHasMore = ovMore;
        Integer minNextOffset = null;
        int callerReturned = 0;
        int callerTotal = 0;
        int calleeReturned = 0;
        int calleeTotal = 0;

        if ("both".equals(direction) || "callers".equals(direction)) {
            EdgePage callersPage = depth == 1
                    ? collectDirectUsages(method, includeLines, offset, limit)
                    : traverseMethodGraph(method, true, depth, offset, limit);
            callerReturned = callersPage.items().size();
            callerTotal = callersPage.totalAvailable();
            structured.add("callers", callersPage.items());
            structured.addProperty("callers_total", callerTotal);
            structured.addProperty("callers_returned", callerReturned);
            structured.addProperty("callers_has_more", callersPage.hasMore());
            structured.addProperty("callers_truncated", callersPage.hasMore());
            if (callersPage.nextOffset() != null) {
                structured.addProperty("callers_next_offset", callersPage.nextOffset());
                minNextOffset = callersPage.nextOffset();
            } else {
                structured.add("callers_next_offset", JsonNull.INSTANCE);
            }
            anyHasMore |= callersPage.hasMore();
        }

        if ("both".equals(direction) || "callees".equals(direction)) {
            EdgePage calleesPage = traverseMethodGraph(method, false, depth, offset, limit);
            calleeReturned = calleesPage.items().size();
            calleeTotal = calleesPage.totalAvailable();
            structured.add("callees", calleesPage.items());
            structured.addProperty("callees_total", calleeTotal);
            structured.addProperty("callees_returned", calleeReturned);
            structured.addProperty("callees_has_more", calleesPage.hasMore());
            structured.addProperty("callees_truncated", calleesPage.hasMore());
            if (calleesPage.nextOffset() != null) {
                structured.addProperty("callees_next_offset", calleesPage.nextOffset());
                minNextOffset = minNextOffset == null
                        ? calleesPage.nextOffset()
                        : Math.min(minNextOffset, calleesPage.nextOffset());
            } else {
                structured.add("callees_next_offset", JsonNull.INSTANCE);
            }
            anyHasMore |= calleesPage.hasMore();

            List<MethodInfo> allUnresolved = method.getUnresolvedUsed();
            int unresTotal = allUnresolved.size();
            int unresEnd = Math.min(unresTotal, offset + limit);
            List<MethodInfo> unresSlice = offset < unresTotal ? allUnresolved.subList(offset, unresEnd) : List.of();
            boolean unresMore = unresEnd < unresTotal;
            JsonArray unresolved = new JsonArray();
            for (MethodInfo ext : unresSlice) {
                JsonObject extObj = new JsonObject();
                extObj.addProperty("declaring_class", ext.getDeclClass().getFullName());
                extObj.addProperty("declaring_raw_class", ext.getDeclClass().getRawName());
                extObj.addProperty("name", ext.getAlias());
                extObj.addProperty("raw_name", ext.getName());
                extObj.addProperty("short_id", ext.getShortId());
                extObj.addProperty("signature", ext.makeSignature(true));
                unresolved.add(extObj);
            }
            structured.add("unresolved_callees", unresolved);
            structured.addProperty("unresolved_callees_total", unresTotal);
            structured.addProperty("unresolved_callees_has_more", unresMore);
            anyHasMore |= unresMore;
        }

        structured.addProperty("has_more", anyHasMore);
        structured.addProperty("truncated", anyHasMore);
        if (minNextOffset != null) {
            structured.addProperty("next_offset", minNextOffset);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }

        return McpTool.successResult(
                String.format("Xrefs for %s#%s: %d/%d caller(s), %d/%d resolved callee(s), %d override-related method(s)%s.",
                        cls.getFullName(),
                        method.getMethodNode().getAlias(),
                        callerReturned,
                        callerTotal,
                        calleeReturned,
                        calleeTotal,
                        ovTotal,
                        anyHasMore ? " (truncated=true)" : ""),
                structured
        );
    }

    private static void applySinglePageMetadata(JsonObject structured, EdgePage page, int offset, int limit) {
        structured.addProperty("reference_count", page.items().size());
        structured.addProperty("returned_count", page.items().size());
        structured.addProperty("total_use_in", page.totalAvailable());
        structured.addProperty("total_available", page.totalAvailable());
        structured.addProperty("offset", offset);
        structured.addProperty("limit", limit);
        structured.addProperty("has_more", page.hasMore());
        structured.addProperty("truncated", page.hasMore());
        if (page.nextOffset() != null) {
            structured.addProperty("next_offset", page.nextOffset());
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
    }

    private EdgePage collectDirectUsages(JavaNode target, boolean includeLines, int offset, int limit) {
        List<JavaNode> usages = target.getUseIn();
        int total = usages.size();
        int end = Math.min(total, offset + limit);
        List<JavaNode> slice = offset < total ? usages.subList(offset, end) : List.of();
        boolean resolveLines = includeLines && slice.size() <= 40;

        JsonArray results = new JsonArray();
        for (JavaNode refNode : slice) {
            ToolCancellation.checkCancelled();
            JsonObject entry = NodeLookupSupport.describeNode(refNode);
            entry.addProperty("hop", 1);
            if (resolveLines) {
                List<Integer> lines = findUsageLines(refNode, target);
                if (!lines.isEmpty()) {
                    JsonArray lineArr = new JsonArray();
                    for (Integer ln : lines) {
                        lineArr.add(ln);
                    }
                    entry.add("line_numbers", lineArr);
                }
            }
            results.add(entry);
        }
        boolean hasMore = end < total;
        return new EdgePage(results, total, hasMore, hasMore ? end : null);
    }

    private static EdgePage traverseMethodGraph(JavaMethod root,
                                                boolean incomingCallers,
                                                int maxDepth,
                                                int offset,
                                                int limit) {
        record QueueItem(JavaNode node, int hop) {}
        Deque<QueueItem> queue = new ArrayDeque<>();
        Set<String> visitedEdges = new LinkedHashSet<>();
        Set<JavaNode> expanded = new LinkedHashSet<>();
        expanded.add(root);
        queue.add(new QueueItem(root, 0));

        List<JsonObject> allEdges = new ArrayList<>();
        int hardTraversalCap = Math.max(offset + limit + 1, 10_000);

        while (!queue.isEmpty() && allEdges.size() < hardTraversalCap) {
            ToolCancellation.checkCancelled();
            QueueItem current = queue.poll();
            if (current.hop() >= maxDepth) {
                continue;
            }
            List<JavaNode> neighbors;
            if (incomingCallers) {
                neighbors = current.node().getUseIn();
            } else if (current.node() instanceof JavaMethod mth) {
                neighbors = mth.getUsed();
            } else {
                neighbors = List.of();
            }

            int nextHop = current.hop() + 1;
            String fromId = nodeKey(current.node());
            for (JavaNode neighbor : neighbors) {
                String toId = nodeKey(neighbor);
                String edgeKey = fromId + "->" + toId + "@" + nextHop;
                if (!visitedEdges.add(edgeKey)) {
                    continue;
                }
                JsonObject item = NodeLookupSupport.describeNode(neighbor);
                item.addProperty("hop", nextHop);
                if (nextHop > 1) {
                    item.addProperty("via", fromId);
                }
                allEdges.add(item);
                if (allEdges.size() >= hardTraversalCap) {
                    break;
                }
                if (nextHop < maxDepth && expanded.add(neighbor)) {
                    queue.add(new QueueItem(neighbor, nextHop));
                }
            }
        }

        int total = allEdges.size();
        int end = Math.min(total, offset + limit);
        List<JsonObject> slice = offset < total ? allEdges.subList(offset, end) : List.of();
        JsonArray arr = new JsonArray();
        for (JsonObject obj : slice) {
            arr.add(obj);
        }
        boolean hasMore = end < total;
        return new EdgePage(arr, total, hasMore, hasMore ? end : null);
    }

    private static String nodeKey(JavaNode node) {
        if (node instanceof JavaMethod mth) {
            return mth.getDeclaringClass().getRawName() + "#"
                    + mth.getMethodNode().getMethodInfo().getShortId();
        }
        return node.getFullName();
    }

    private List<Integer> findUsageLines(JavaNode referencingNode, JavaNode targetNode) {
        List<Integer> lines = new ArrayList<>();
        try {
            JavaClass topClass = referencingNode.getTopParentClass();
            if (topClass == null) {
                return lines;
            }
            DecompileOutcome outcome = SafeDecompileSupport.decompile(session, topClass, "default", false);
            if (!outcome.ok() || outcome.codeInfo() == null) {
                return lines;
            }
            ICodeInfo codeInfo = outcome.codeInfo();
            List<Integer> positions = topClass.getUsePlacesFor(codeInfo, targetNode);
            if (positions == null || positions.isEmpty()) {
                return lines;
            }
            String code = codeInfo.getCodeStr();
            int[] scopeBounds = referencingNode instanceof JavaMethod refMth
                    ? locateMethodCharBounds(codeInfo, code, refMth)
                    : null;
            Set<Integer> uniqueLines = new LinkedHashSet<>();
            for (Integer pos : positions) {
                if (pos == null || pos < 0) {
                    continue;
                }
                if (scopeBounds != null && (pos < scopeBounds[0] || pos > scopeBounds[1])) {
                    continue;
                }
                Integer mapped = topClass.getSourceLine(pos);
                if (mapped != null && mapped > 0) {
                    uniqueLines.add(mapped);
                } else if (code != null && pos < code.length()) {
                    uniqueLines.add(DecompileMethodTool.lineNumberAt(code, pos));
                }
            }
            lines.addAll(uniqueLines);
        } catch (Exception ignored) {
            // Line lookup is best-effort.
        }
        return lines;
    }

    private static int[] locateMethodCharBounds(ICodeInfo codeInfo, String code, JavaMethod refMethod) {
        if (codeInfo == null || code == null || code.isEmpty() || refMethod == null) {
            return null;
        }
        MethodNode mthNode = refMethod.getMethodNode();
        String targetRawCls = refMethod.getDeclaringClass().getRawName();
        String targetShortId = mthNode.getMethodInfo().getShortId();
        Integer declPos = null;
        for (Map.Entry<Integer, ICodeAnnotation> entry : DecompileMethodTool.ascendingMetadataEntries(codeInfo.getCodeMetadata())) {
            int pos = entry.getKey();
            if (pos < 0 || pos >= code.length()) {
                continue;
            }
            if (entry.getValue() instanceof NodeDeclareRef declRef
                    && declRef.getNode() instanceof MethodNode mn
                    && targetShortId.equals(mn.getMethodInfo().getShortId())
                    && targetRawCls.equals(mn.getParentClass().getRawName())) {
                declPos = pos;
                break;
            }
        }
        if (declPos == null) {
            int rawPos = mthNode.getDefPosition();
            if (rawPos > 0 && rawPos < code.length()) {
                declPos = rawPos;
            }
        }
        if (declPos == null) {
            return null;
        }
        int lineStart = code.lastIndexOf('\n', Math.max(0, declPos - 1)) + 1;
        int endPos = DecompileMethodTool.sliceEndByBraces(code, declPos);
        return new int[]{lineStart, Math.max(lineStart, endPos)};
    }

    private record EdgePage(JsonArray items, int totalAvailable, boolean hasMore, Integer nextOffset) {}
}
