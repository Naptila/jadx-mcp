package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.JavaField;
import jadx.api.JavaMethod;
import jadx.api.JavaPackage;
import jadx.api.data.ICodeRename;
import jadx.api.data.impl.JadxCodeRename;
import jadx.api.data.impl.JadxNodeRef;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.ClassLookupResult;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.FieldLookupResult;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.MethodLookupResult;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Renames packages, classes, methods (with override dispatch family propagation), or fields in memory.
 */
public final class RenameSymbolTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "kind",
            "package_name",
            "class_name",
            "method_name",
            "method_short_id",
            "field_name",
            "field_short_id",
            "new_name",
            "rename_overrides",
            "reset"
    );
    private static final Set<String> KINDS = Set.of("package", "class", "method", "field");

    private final JadxSessionContext session;

    public RenameSymbolTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "rename_symbol";
    }

    @Override
    public String description() {
        return "Rename a package, class, method, or field in memory (immediately updates decompiled Java output and marks the session dirty for .jadx project saving).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("kind", JsonSchemas.enumString(
                List.of("package", "class", "method", "field"),
                null,
                "Symbol category to rename."
        ));
        props.put("package_name", JsonSchemas.string("Target package name when kind='package'."));
        props.put("class_name", JsonSchemas.string("Target or declaring class name when kind is 'class', 'method', or 'field'."));
        props.put("method_name", JsonSchemas.string("Target method name when kind='method'."));
        props.put("method_short_id", JsonSchemas.string("Exact JADX method short ID to disambiguate overloaded methods."));
        props.put("field_name", JsonSchemas.string("Target field name when kind='field'."));
        props.put("field_short_id", JsonSchemas.string("Exact JADX field short ID to disambiguate fields."));
        props.put("new_name", JsonSchemas.string("New identifier (or full class/package name). Omit only when reset=true."));
        props.put("rename_overrides", JsonSchemas.bool(true, "When renaming a method, also rename all override-related methods in the hierarchy."));
        props.put("reset", JsonSchemas.bool(false, "Remove any custom alias and restore the original symbol name."));
        return JsonSchemas.object(props, List.of("kind"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String kind = ToolArguments.enumString(arguments, "kind", "", KINDS);
        boolean reset = ToolArguments.bool(arguments, "reset", false);
        String newName = ToolArguments.optionalString(arguments, "new_name");
        boolean renameOverrides = ToolArguments.bool(arguments, "rename_overrides", true);

        if (!reset && (newName == null || newName.isBlank())) {
            throw new IllegalArgumentException("new_name is required unless reset=true");
        }
        if (newName != null) {
            validateNewName(kind, newName);
        }

        JadxDecompiler decompiler = session.requireDecompiler();
        return switch (kind) {
            case "package" -> renamePackage(decompiler, arguments, newName, reset);
            case "class" -> renameClass(decompiler, arguments, newName, reset);
            case "method" -> renameMethod(decompiler, arguments, newName, renameOverrides, reset);
            case "field" -> renameField(decompiler, arguments, newName, reset);
            default -> throw new IllegalArgumentException("Unsupported kind: " + kind);
        };
    }

    private JsonObject renamePackage(JadxDecompiler decompiler,
                                     JsonObject arguments,
                                     String newName,
                                     boolean reset) {
        String pkgName = ToolArguments.requiredString(arguments, "package_name");
        JavaPackage pkg = NodeLookupSupport.findPackage(decompiler, pkgName);
        if (pkg == null) {
            return ToolErrors.error("package_not_found", "Package not found: " + pkgName);
        }
        String previousFull = pkg.getFullName();
        String rawFull = pkg.getRawFullName();
        JadxNodeRef ref = JadxNodeRef.forPkg(rawFull);

        if (reset) {
            pkg.removeAlias();
            session.upsertRename(new JadxCodeRename(ref, ""), null);
        } else {
            session.upsertRename(new JadxCodeRename(ref, newName.trim().replace('/', '.')), null);
        }

        JavaPackage refreshed = NodeLookupSupport.findPackage(decompiler, rawFull);
        String updatedFull = refreshed != null ? refreshed.getFullName() : (reset ? rawFull : newName);

        JsonObject structured = new JsonObject();
        structured.addProperty("kind", "package");
        structured.addProperty("raw_name", rawFull);
        structured.addProperty("previous_name", previousFull);
        structured.addProperty("new_name", updatedFull);
        structured.addProperty("reset", reset);
        structured.addProperty("workspace_mutated_in_memory", true);

        return McpTool.successResult(
                String.format("Renamed package %s -> %s.", previousFull, updatedFull),
                structured
        );
    }

    private JsonObject renameClass(JadxDecompiler decompiler,
                                   JsonObject arguments,
                                   String newName,
                                   boolean reset) {
        String className = ToolArguments.requiredString(arguments, "class_name");
        ClassLookupResult lookup = NodeLookupSupport.findClass(decompiler, className);
        if (!lookup.isFound()) {
            return ToolErrors.notFoundWithSuggestions(
                    "class_not_found",
                    "Class not found: " + className,
                    lookup.suggestions()
            );
        }
        JavaClass cls = lookup.javaClass();
        String previousFull = cls.getFullName();
        String rawName = cls.getRawName();
        JadxNodeRef ref = JadxNodeRef.forCls(cls);

        if (reset) {
            cls.removeAlias();
            session.upsertRename(new JadxCodeRename(ref, ""), List.of(cls));
        } else {
            String normalizedTarget = newName.trim().replace('/', '.');
            session.upsertRename(new JadxCodeRename(ref, normalizedTarget), List.of(cls));
        }

        String updatedFull = cls.getFullName();
        JsonObject structured = new JsonObject();
        structured.addProperty("kind", "class");
        structured.addProperty("raw_name", rawName);
        structured.addProperty("previous_name", previousFull);
        structured.addProperty("new_name", updatedFull);
        structured.addProperty("reset", reset);
        structured.addProperty("workspace_mutated_in_memory", true);

        return McpTool.successResult(
                String.format("Renamed class %s -> %s.", previousFull, updatedFull),
                structured
        );
    }

    private JsonObject renameMethod(JadxDecompiler decompiler,
                                    JsonObject arguments,
                                    String newName,
                                    boolean renameOverrides,
                                    boolean reset) {
        String className = ToolArguments.requiredString(arguments, "class_name");
        String methodName = ToolArguments.optionalString(arguments, "method_name");
        String methodShortId = ToolArguments.optionalString(arguments, "method_short_id");
        if (methodName == null && methodShortId == null) {
            throw new IllegalArgumentException("method_name or method_short_id is required when kind='method'");
        }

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
            err.addProperty("message", "Multiple overloaded methods matched in " + cls.getFullName() + "; pass method_short_id.");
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

        JavaMethod primary = methodLookup.method();
        if (primary.isConstructor() || primary.isClassInit()) {
            return ToolErrors.error("invalid_target", "Constructors and static initializers cannot be renamed directly; rename the declaring class instead.");
        }

        Set<JavaMethod> targets = new LinkedHashSet<>();
        targets.add(primary);
        if (renameOverrides) {
            targets.addAll(primary.getOverrideRelatedMethods());
        }

        String previousName = primary.getName();
        List<JavaClass> affectedClasses = new ArrayList<>();
        JsonArray affectedMethods = new JsonArray();

        for (JavaMethod target : targets) {
            affectedClasses.add(target.getDeclaringClass());
            JadxNodeRef ref = JadxNodeRef.forMth(target);
            if (reset) {
                target.removeAlias();
                session.upsertRename(new JadxCodeRename(ref, ""), List.of(target.getDeclaringClass()));
            } else {
                ICodeRename rename = new JadxCodeRename(ref, newName.trim());
                session.upsertRename(rename, List.of(target.getDeclaringClass()));
            }
            affectedMethods.add(NodeLookupSupport.describeNode(target));
        }

        String updatedName = primary.getName();
        JsonObject structured = new JsonObject();
        structured.addProperty("kind", "method");
        structured.addProperty("declaring_class", cls.getFullName());
        structured.addProperty("method_short_id", primary.getMethodNode().getMethodInfo().getShortId());
        structured.addProperty("previous_name", previousName);
        structured.addProperty("new_name", updatedName);
        structured.addProperty("renamed_method_count", targets.size());
        structured.add("renamed_methods", affectedMethods);
        structured.addProperty("reset", reset);
        structured.addProperty("workspace_mutated_in_memory", true);

        return McpTool.successResult(
                String.format("Renamed %d method(s) (%s#%s -> %s).",
                        targets.size(), cls.getFullName(), previousName, updatedName),
                structured
        );
    }

    private JsonObject renameField(JadxDecompiler decompiler,
                                   JsonObject arguments,
                                   String newName,
                                   boolean reset) {
        String className = ToolArguments.requiredString(arguments, "class_name");
        String fieldName = ToolArguments.optionalString(arguments, "field_name");
        String fieldShortId = ToolArguments.optionalString(arguments, "field_short_id");
        if (fieldName == null && fieldShortId == null) {
            throw new IllegalArgumentException("field_name or field_short_id is required when kind='field'");
        }

        ClassLookupResult classLookup = NodeLookupSupport.findClass(decompiler, className);
        if (!classLookup.isFound()) {
            return ToolErrors.notFoundWithSuggestions(
                    "class_not_found",
                    "Class not found: " + className,
                    classLookup.suggestions()
            );
        }
        JavaClass cls = classLookup.javaClass();
        FieldLookupResult fieldLookup = NodeLookupSupport.findField(decompiler, cls, fieldName, fieldShortId);
        if (fieldLookup.isAmbiguous()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "ambiguous_field");
            err.addProperty("message", "Multiple fields matched in " + cls.getFullName() + "; pass field_short_id.");
            err.add("candidates", NodeLookupSupport.formatFieldNodeCandidates(fieldLookup.candidates()));
            return McpTool.errorResult(err.get("message").getAsString(), err);
        }
        if (!fieldLookup.isFound()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "field_not_found");
            err.addProperty("message", "Field not found in " + cls.getFullName());
            err.add("available_fields", NodeLookupSupport.formatFieldNodeCandidates(fieldLookup.candidates()));
            return McpTool.errorResult(err.get("message").getAsString(), err);
        }

        JavaField field = fieldLookup.field();
        String previousName = field.getName();
        JadxNodeRef ref = JadxNodeRef.forFld(field);

        if (reset) {
            field.removeAlias();
            session.upsertRename(new JadxCodeRename(ref, ""), List.of(cls));
        } else {
            session.upsertRename(new JadxCodeRename(ref, newName.trim()), List.of(cls));
        }

        String updatedName = field.getName();
        JsonObject structured = new JsonObject();
        structured.addProperty("kind", "field");
        structured.addProperty("declaring_class", cls.getFullName());
        structured.addProperty("field_short_id", field.getFieldNode().getFieldInfo().getShortId());
        structured.addProperty("previous_name", previousName);
        structured.addProperty("new_name", updatedName);
        structured.addProperty("reset", reset);
        structured.addProperty("workspace_mutated_in_memory", true);

        return McpTool.successResult(
                String.format("Renamed field %s#%s -> %s.", cls.getFullName(), previousName, updatedName),
                structured
        );
    }

    private static void validateNewName(String kind, String newName) {
        String trimmed = newName.trim();
        if (trimmed.isEmpty() || trimmed.length() > 256) {
            throw new IllegalArgumentException("new_name must be 1 to 256 characters");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || c == ';' || c == '(' || c == ')' || c == '[' || c == ']') {
                throw new IllegalArgumentException("new_name contains illegal character: '" + c + "'");
            }
        }
        if (("method".equals(kind) || "field".equals(kind))
                && (trimmed.contains(".") || trimmed.contains("/"))) {
            throw new IllegalArgumentException("method and field new_name must be an unqualified identifier");
        }
    }
}
