package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.JavaField;
import jadx.api.JavaMethod;
import jadx.api.data.CommentStyle;
import jadx.api.data.IJavaCodeRef;
import jadx.api.data.impl.JadxCodeComment;
import jadx.api.data.impl.JadxCodeRef;
import jadx.api.data.impl.JadxNodeRef;
import jadx.api.plugins.input.data.ICodeReader;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.ClassLookupResult;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.FieldLookupResult;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.MethodLookupResult;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Adds, updates, or deletes inline reverse-engineering comments on classes, methods, fields, or instruction offsets.
 */
public final class CommentNodeTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "target_type",
            "class_name",
            "method_name",
            "method_short_id",
            "field_name",
            "field_short_id",
            "insn_offset",
            "comment",
            "style"
    );
    private static final Set<String> TARGET_TYPES = Set.of("auto", "class", "method", "field");
    private static final Set<String> STYLES = Set.of(
            "line",
            "block",
            "block_condensed",
            "javadoc",
            "javadoc_condensed"
    );

    private final JadxSessionContext session;

    public CommentNodeTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "comment_node";
    }

    @Override
    public String description() {
        return "Attach, update, or remove (by passing empty comment='') a code comment on a class, method, field, or instruction offset (persisted in .jadx project saves and rendered inline in decompiled source).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("target_type", JsonSchemas.enumString(
                List.of("auto", "class", "method", "field"),
                "auto",
                "Target node category ('auto' infers method/field when member parameters are supplied, otherwise class)."
        ));
        props.put("class_name", JsonSchemas.nonEmptyString("Target or declaring class name."));
        props.put("method_name", JsonSchemas.string("Target method name when commenting on a method."));
        props.put("method_short_id", JsonSchemas.string("Exact JADX method short ID for disambiguating overloaded methods."));
        props.put("field_name", JsonSchemas.string("Target field name when commenting on a field."));
        props.put("field_short_id", JsonSchemas.string("Exact JADX field short ID."));
        props.put("insn_offset", JsonSchemas.optionalInteger(0, Integer.MAX_VALUE, "Optional bytecode instruction offset inside a method for statement-level comments."));
        props.put("comment", JsonSchemas.string("Comment text to attach; pass empty string '' to delete an existing comment at this location."));
        props.put("style", JsonSchemas.enumString(
                List.of("line", "block", "block_condensed", "javadoc", "javadoc_condensed"),
                "line",
                "Rendered Java comment style."
        ));
        return JsonSchemas.object(props, List.of("class_name", "comment"));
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
        Integer insnOffset = ToolArguments.optionalInteger(arguments, "insn_offset", 0, Integer.MAX_VALUE);
        String rawComment = ToolArguments.optionalAllowEmptyString(arguments, "comment");
        if (rawComment == null) {
            throw new IllegalArgumentException("comment is required");
        }
        String styleStr = ToolArguments.enumString(arguments, "style", "line", STYLES);
        CommentStyle style = CommentStyle.valueOf(styleStr.toUpperCase(Locale.ROOT));

        if ("auto".equals(targetType)) {
            if (methodName != null || methodShortId != null || insnOffset != null) {
                targetType = "method";
            } else if (fieldName != null || fieldShortId != null) {
                targetType = "field";
            } else {
                targetType = "class";
            }
        }
        if (insnOffset != null && !"method".equals(targetType)) {
            throw new IllegalArgumentException("insn_offset is only valid for method targets");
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

        JadxNodeRef nodeRef;
        JsonObject targetDesc;
        String targetSummaryLabel;
        Boolean exactInsnMatch = null;
        Integer nearestInsnOffset = null;
        switch (targetType) {
            case "method" -> {
                if (methodName == null && methodShortId == null) {
                    throw new IllegalArgumentException("method_name or method_short_id is required for method comments");
                }
                MethodLookupResult mLookup = NodeLookupSupport.findMethod(decompiler, cls, methodName, methodShortId);
                if (mLookup.isAmbiguous()) {
                    JsonObject err = new JsonObject();
                    err.addProperty("error", "ambiguous_method");
                    err.addProperty("message", "Multiple overloaded methods matched in " + cls.getFullName() + "; pass method_short_id.");
                    err.add("candidates", NodeLookupSupport.formatMethodNodeCandidates(mLookup.candidates()));
                    return McpTool.errorResult(err.get("message").getAsString(), err);
                }
                if (!mLookup.isFound()) {
                    JsonObject err = new JsonObject();
                    err.addProperty("error", "method_not_found");
                    err.addProperty("message", "Method not found in " + cls.getFullName());
                    err.add("available_methods", NodeLookupSupport.formatMethodNodeCandidates(mLookup.candidates()));
                    return McpTool.errorResult(err.get("message").getAsString(), err);
                }
                JavaMethod method = mLookup.method();
                MethodNode mthNode = method.getMethodNode();
                if (insnOffset != null) {
                    if (mthNode.isNoCode()) {
                        return ToolErrors.error(
                                "invalid_insn_offset",
                                "Cannot attach insn_offset comment to an abstract or native method with no bytecode."
                        );
                    }
                    ICodeReader reader = mthNode.getCodeReader();
                    if (reader != null) {
                        int unitsCount = reader.getUnitsCount();
                        if (unitsCount > 0 && insnOffset >= unitsCount) {
                            return ToolErrors.error(
                                    "invalid_insn_offset",
                                    "insn_offset " + insnOffset + " exceeds method bytecode size (" + unitsCount
                                            + " units); inspect valid insn_offsets via get_class_smali."
                            );
                        }
                        if (session.getPoisonClass(cls.getRawName()) == null) {
                            int[] probe = probeInstructionOffset(reader, insnOffset);
                            if (probe != null) {
                                exactInsnMatch = probe[0] == 1;
                                nearestInsnOffset = probe[1] >= 0 ? probe[1] : null;
                            }
                        }
                    }
                }
                nodeRef = JadxNodeRef.forMth(method);
                targetDesc = NodeLookupSupport.describeNode(method);
                targetSummaryLabel = cls.getFullName() + "#" + mthNode.getAlias()
                        + (insnOffset != null ? "@" + insnOffset : "");
            }
            case "field" -> {
                if (fieldName == null && fieldShortId == null) {
                    throw new IllegalArgumentException("field_name or field_short_id is required for field comments");
                }
                FieldLookupResult fLookup = NodeLookupSupport.findField(decompiler, cls, fieldName, fieldShortId);
                if (fLookup.isAmbiguous()) {
                    JsonObject err = new JsonObject();
                    err.addProperty("error", "ambiguous_field");
                    err.addProperty("message", "Multiple fields matched in " + cls.getFullName() + "; pass field_short_id.");
                    err.add("candidates", NodeLookupSupport.formatFieldNodeCandidates(fLookup.candidates()));
                    return McpTool.errorResult(err.get("message").getAsString(), err);
                }
                if (!fLookup.isFound()) {
                    JsonObject err = new JsonObject();
                    err.addProperty("error", "field_not_found");
                    err.addProperty("message", "Field not found in " + cls.getFullName());
                    err.add("available_fields", NodeLookupSupport.formatFieldNodeCandidates(fLookup.candidates()));
                    return McpTool.errorResult(err.get("message").getAsString(), err);
                }
                JavaField field = fLookup.field();
                nodeRef = JadxNodeRef.forFld(field);
                targetDesc = NodeLookupSupport.describeNode(field);
                targetSummaryLabel = cls.getFullName() + "#" + field.getFieldNode().getAlias();
            }
            default -> {
                nodeRef = JadxNodeRef.forCls(cls);
                targetDesc = NodeLookupSupport.describeNode(cls);
                targetSummaryLabel = cls.getFullName();
            }
        }

        IJavaCodeRef codeRef = insnOffset != null ? JadxCodeRef.forInsn(insnOffset) : null;
        boolean delete = rawComment.isBlank();
        String normalizedText = delete ? "" : rawComment.strip();
        JadxCodeComment commentObj = codeRef != null
                ? new JadxCodeComment(nodeRef, codeRef, normalizedText, style)
                : new JadxCodeComment(nodeRef, normalizedText, style);

        boolean mutated = session.upsertOrDeleteComment(commentObj, delete, cls.getTopParentClass());

        JsonObject structured = new JsonObject();
        structured.add("target", targetDesc);
        if (insnOffset != null) {
            structured.addProperty("insn_offset", insnOffset);
            if (exactInsnMatch != null) {
                structured.addProperty("exact_insn_match", exactInsnMatch);
                if (!exactInsnMatch && nearestInsnOffset != null) {
                    structured.addProperty("nearest_insn_offset", nearestInsnOffset);
                }
            }
        } else {
            structured.add("insn_offset", JsonNull.INSTANCE);
        }
        structured.addProperty("action", delete ? "deleted" : "set");
        structured.addProperty("style", style.name().toLowerCase(Locale.ROOT));
        structured.addProperty("applied", mutated);
        structured.addProperty("total_comments", session.codeData().getComments().size());

        String summary = delete
                ? (mutated ? "Removed comment on " + targetSummaryLabel + "." : "No existing comment to remove on " + targetSummaryLabel + ".")
                : "Attached " + style.name().toLowerCase(Locale.ROOT) + " comment on " + targetSummaryLabel + ".";
        return McpTool.successResult(summary, structured);
    }

    private static int[] probeInstructionOffset(ICodeReader reader, int targetOffset) {
        int[] exactAndNearest = {0, -1, Integer.MAX_VALUE};
        try {
            reader.copy().visitInstructions(insn -> {
                if (insn != null) {
                    int off = insn.getOffset();
                    if (off == targetOffset) {
                        exactAndNearest[0] = 1;
                        exactAndNearest[1] = off;
                        exactAndNearest[2] = 0;
                    } else if (off >= 0) {
                        int dist = Math.abs(off - targetOffset);
                        if (dist < exactAndNearest[2]) {
                            exactAndNearest[2] = dist;
                            exactAndNearest[1] = off;
                        }
                    }
                }
            });
            return new int[]{exactAndNearest[0], exactAndNearest[1]};
        } catch (Throwable ignored) {
            return null;
        }
    }
}
