package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.plugins.input.data.annotations.EncodedValue;
import jadx.api.plugins.input.data.attributes.JadxAttrType;
import jadx.core.dex.info.AccessInfo;
import jadx.core.dex.info.FieldInfo;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.instructions.args.ArgType;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.FieldNode;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.ClassLookupResult;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Returns structural metadata (superclass, interfaces, fields, methods, inner classes) directly from
 * {@link ClassNode} without triggering full Java decompilation.
 */
public final class GetClassInfoTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of("class_name", "members_offset", "members_limit");
    private final JadxSessionContext session;

    public GetClassInfoTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "get_class_info";
    }

    @Override
    public String description() {
        return "Inspect a class's hierarchy, access modifiers, inner classes, fields, and method short IDs/signatures without decompiling.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("class_name", JsonSchemas.nonEmptyString("Class name (dot, slash, descriptor, raw, or alias form)."));
        props.put("members_offset", JsonSchemas.integer(0, 100_000, 0, "Zero-based pagination offset into fields and methods."));
        props.put("members_limit", JsonSchemas.integer(1, 5000, 500, "Maximum fields and methods to return per call."));
        return JsonSchemas.object(props, List.of("class_name"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String className = ToolArguments.requiredString(arguments, "class_name");
        int membersOffset = ToolArguments.integer(arguments, "members_offset", 0, 0, 100_000);
        int membersLimit = ToolArguments.integer(arguments, "members_limit", 500, 1, 5000);

        JadxDecompiler decompiler = session.requireDecompiler();
        ClassLookupResult lookup = NodeLookupSupport.findClass(decompiler, className);
        if (!lookup.isFound()) {
            return ToolErrors.notFoundWithSuggestions(
                    "class_not_found",
                    "Class not found: " + className,
                    lookup.suggestions()
            );
        }

        JavaClass cls = lookup.javaClass();
        ClassNode node = cls.getClassNode();
        ArgType superType = node.getSuperClass();

        JsonArray interfaces = new JsonArray();
        List<ArgType> ifaceList = node.getInterfaces();
        if (ifaceList != null) {
            for (ArgType iface : ifaceList) {
                interfaces.add(String.valueOf(iface));
            }
        }

        JsonArray innerClasses = new JsonArray();
        for (ClassNode inner : node.getInnerClasses()) {
            JsonObject innerObj = new JsonObject();
            innerObj.addProperty("full_name", inner.getFullName());
            innerObj.addProperty("display_name", inner.getAlias());
            innerObj.addProperty("raw_name", inner.getRawName());
            innerObj.addProperty("access_flags", inner.getAccessFlags().makeString(true).trim());
            innerClasses.add(innerObj);
        }

        List<FieldNode> allFields = node.getFields();
        int fieldsTotal = allFields.size();
        int fieldsEnd = Math.min(fieldsTotal, membersOffset + membersLimit);
        List<FieldNode> fieldSlice = membersOffset < fieldsTotal ? allFields.subList(membersOffset, fieldsEnd) : List.of();
        JsonArray fields = new JsonArray();
        for (FieldNode fld : fieldSlice) {
            FieldInfo info = fld.getFieldInfo();
            AccessInfo acc = fld.getAccessFlags();
            JsonObject fldObj = new JsonObject();
            fldObj.addProperty("name", fld.getAlias());
            fldObj.addProperty("display_name", fld.getAlias());
            fldObj.addProperty("raw_name", info.getName());
            fldObj.addProperty("short_id", info.getShortId());
            fldObj.addProperty("type", String.valueOf(fld.getType()));
            fldObj.addProperty("access_flags", acc.makeString(true).trim());
            fldObj.addProperty("is_static", acc.isStatic());
            fldObj.addProperty("is_final", acc.isFinal());
            addConstantFieldValue(fldObj, fld);
            fields.add(fldObj);
        }

        List<MethodNode> allMethods = node.getMethods();
        int methodsTotal = allMethods.size();
        int methodsEnd = Math.min(methodsTotal, membersOffset + membersLimit);
        List<MethodNode> methodSlice = membersOffset < methodsTotal ? allMethods.subList(membersOffset, methodsEnd) : List.of();
        JsonArray methods = new JsonArray();
        for (MethodNode mth : methodSlice) {
            MethodInfo info = mth.getMethodInfo();
            AccessInfo acc = mth.getAccessFlags();
            JsonObject mthObj = new JsonObject();
            mthObj.addProperty("name", mth.getAlias());
            mthObj.addProperty("display_name", mth.getAlias());
            mthObj.addProperty("raw_name", info.getName());
            mthObj.addProperty("short_id", info.getShortId());
            mthObj.addProperty("signature", info.makeSignature(true));
            mthObj.addProperty("return_type", String.valueOf(mth.getReturnType()));
            JsonArray argTypes = new JsonArray();
            List<ArgType> args = mth.getArgTypes();
            if (args != null) {
                for (ArgType arg : args) {
                    argTypes.add(String.valueOf(arg));
                }
            }
            mthObj.add("argument_types", argTypes);
            mthObj.addProperty("access_flags", acc.makeString(true).trim());
            mthObj.addProperty("is_constructor", mth.isConstructor());
            mthObj.addProperty("is_class_init", info.isClassInit());
            mthObj.addProperty("is_native", acc.isNative());
            mthObj.addProperty("is_abstract", acc.isAbstract());
            mthObj.addProperty("is_synthetic", acc.isSynthetic());
            mthObj.addProperty("is_bridge", acc.isBridge());
            mthObj.addProperty("no_code", mth.isNoCode());
            methods.add(mthObj);
        }

        AccessInfo clsAcc = node.getAccessFlags();
        String classKind = clsAcc.isAnnotation()
                ? "annotation"
                : (clsAcc.isInterface() ? "interface" : (clsAcc.isEnum() ? "enum" : "class"));
        String clsAccessStr = clsAcc.makeString(true).trim();
        if (clsAcc.isInterface() && !clsAccessStr.contains("interface")) {
            clsAccessStr = (clsAccessStr + (clsAcc.isAnnotation() ? " @interface" : " interface")).trim();
        } else if (clsAcc.isEnum() && !clsAccessStr.contains("enum")) {
            clsAccessStr = (clsAccessStr + " enum").trim();
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("full_name", cls.getFullName());
        structured.addProperty("display_name", node.getAlias());
        structured.addProperty("raw_name", cls.getRawName());
        structured.addProperty("package", cls.getPackage());
        structured.addProperty("raw_package", node.getClassInfo().getPackage());
        structured.addProperty("class_kind", classKind);
        structured.addProperty("is_interface", clsAcc.isInterface());
        structured.addProperty("is_enum", clsAcc.isEnum());
        structured.addProperty("is_annotation", clsAcc.isAnnotation());
        structured.addProperty("access_flags", clsAccessStr);
        if (superType != null) {
            structured.addProperty("super_class", String.valueOf(superType));
        } else {
            structured.add("super_class", JsonNull.INSTANCE);
        }
        structured.add("interfaces", interfaces);
        structured.addProperty("is_inner", node.isInner());
        ClassNode declaring = node.getParentClass();
        if (declaring != null && !declaring.equals(node)) {
            structured.addProperty("declaring_class", declaring.getFullName());
            structured.addProperty("declaring_raw_class", declaring.getRawName());
        } else {
            structured.add("declaring_class", JsonNull.INSTANCE);
            structured.add("declaring_raw_class", JsonNull.INSTANCE);
        }
        boolean membersTruncated = fieldsEnd < fieldsTotal || methodsEnd < methodsTotal;
        structured.add("inner_classes", innerClasses);
        structured.addProperty("fields_total", fieldsTotal);
        structured.add("fields", fields);
        structured.addProperty("methods_total", methodsTotal);
        structured.add("methods", methods);
        structured.addProperty("members_offset", membersOffset);
        structured.addProperty("members_limit", membersLimit);
        structured.addProperty("members_truncated", membersTruncated);
        if (membersTruncated) {
            structured.addProperty("next_members_offset", membersOffset + membersLimit);
        } else {
            structured.add("next_members_offset", JsonNull.INSTANCE);
        }
        structured.addProperty("dependencies_count", cls.getTotalDepsCount());

        String summary = String.format(
                "Class %s [raw: %s, kind: %s] (%d/%d fields, %d/%d methods, %d inner classes)%s.",
                cls.getFullName(),
                cls.getRawName(),
                classKind,
                fields.size(),
                fieldsTotal,
                methods.size(),
                methodsTotal,
                innerClasses.size(),
                membersTruncated ? " [members_truncated=true]" : ""
        );
        return McpTool.successResult(summary, structured);
    }

    private static void addConstantFieldValue(JsonObject fldObj, FieldNode fld) {
        try {
            EncodedValue constVal = fld.get(JadxAttrType.CONSTANT_VALUE);
            if (constVal == null || constVal == EncodedValue.NULL || constVal.getValue() == null) {
                fldObj.add("constant_value", JsonNull.INSTANCE);
                return;
            }
            Object raw = constVal.getValue();
            if (raw instanceof Boolean b) {
                fldObj.addProperty("constant_value", b);
            } else if (raw instanceof Number n) {
                fldObj.addProperty("constant_value", n);
            } else if (raw instanceof Character ch) {
                fldObj.addProperty("constant_value", String.valueOf(ch));
            } else if (raw instanceof String s) {
                fldObj.addProperty("constant_value", s.length() <= 500 ? s : s.substring(0, 500));
            } else {
                String repr = String.valueOf(raw);
                fldObj.addProperty("constant_value", repr.length() <= 500 ? repr : repr.substring(0, 500));
            }
        } catch (RuntimeException ignored) {
            fldObj.add("constant_value", JsonNull.INSTANCE);
        }
    }
}
