package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.plugins.input.data.IClassData;
import jadx.api.plugins.input.data.annotations.EncodedType;
import jadx.api.plugins.input.data.annotations.EncodedValue;
import jadx.api.plugins.input.data.annotations.IAnnotation;
import jadx.api.plugins.input.data.attributes.IJadxAttribute;
import jadx.api.plugins.input.data.attributes.JadxAttrType;
import jadx.api.plugins.input.data.attributes.types.AnnotationsAttr;
import jadx.api.plugins.input.data.attributes.types.SourceFileAttr;
import jadx.core.dex.attributes.AType;
import jadx.core.dex.attributes.nodes.RenameReasonAttr;
import jadx.core.dex.info.AccessInfo;
import jadx.core.dex.info.FieldInfo;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.instructions.args.ArgType;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.FieldNode;
import jadx.core.dex.nodes.MethodNode;
import jadx.core.utils.Utils;
import jadx.plugins.kotlin.metadata.utils.KotlinMetadataExtKt;
import kotlin.metadata.Attributes;
import kotlin.metadata.ClassKind;
import kotlin.metadata.KmClass;
import kotlin.metadata.KmFunction;
import kotlin.metadata.KmPackage;
import kotlin.metadata.KmProperty;
import kotlin.metadata.jvm.KotlinClassMetadata;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.ClassLookupResult;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Returns structural metadata (superclass, interfaces, fields, methods, inner classes), class provenance
 * ({@code SourceFile}, input DEX/JAR entry, rename reasons), Kotlin {@code @Metadata} summary, and R8
 * horizontal class-merging signals directly from {@link ClassNode} without triggering Java decompilation.
 */
public final class GetClassInfoTool implements McpTool {
    private static final String KOTLIN_METADATA_ANNOTATION = "Lkotlin/Metadata;";
    private static final int MAX_KOTLIN_SAMPLE = 25;
    private static final int MAX_EXTERNAL_PKG_SAMPLE = 15;
    private static final Set<String> PLATFORM_PACKAGE_PREFIXES = Set.of(
            "java.",
            "javax.",
            "kotlin.",
            "android.",
            "dalvik.",
            "org.jetbrains.",
            "org.intellij.",
            "sun.",
            "jdk."
    );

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
        return "Inspect a class's hierarchy, access modifiers, provenance (source_file, input_file), Kotlin @Metadata summary, R8 merge-host signals, inner classes, fields, and method short IDs without decompiling.";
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
        List<MethodNode> methodSlice = membersOffset < methodsTotal ? allMethods.subList(membersOffset, fieldsEnd >= 0 ? methodsEnd : 0) : List.of();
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

        String sourceFile = extractSourceFile(node);
        boolean sourceFileInformative = sourceFile != null
                && !sourceFile.isBlank()
                && !"SourceFile".equals(sourceFile);
        String inputFile = node.getInputFileName();
        RenameReasonAttr renameReasonAttr = node.get(AType.RENAME_REASON);
        String renameReason = renameReasonAttr != null ? renameReasonAttr.getDescription() : null;

        JsonObject kotlinMeta = extractKotlinMetadata(node);
        List<String> kotlinMarkers = detectKotlinCompilerMarkers(node, sourceFile, kotlinMeta != null);
        boolean isKotlinClass = kotlinMeta != null || !kotlinMarkers.isEmpty();
        String sourceLanguage = isKotlinClass
                ? "kotlin"
                : (sourceFile != null && sourceFile.toLowerCase(Locale.ROOT).endsWith(".java") ? "java" : "unknown");
        JsonObject mergeSignals = analyzeMergeHostSignals(node, kotlinMeta);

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

        if (sourceFile != null) {
            structured.addProperty("source_file", sourceFile);
        } else {
            structured.add("source_file", JsonNull.INSTANCE);
        }
        structured.addProperty("source_file_informative", sourceFileInformative);
        if (inputFile != null && !inputFile.isBlank()) {
            structured.addProperty("input_file", inputFile);
        } else {
            structured.add("input_file", JsonNull.INSTANCE);
        }
        if (renameReason != null && !renameReason.isBlank()) {
            structured.addProperty("rename_reason", renameReason);
        } else {
            structured.add("rename_reason", JsonNull.INSTANCE);
        }

        structured.addProperty("source_language", sourceLanguage);
        structured.addProperty("is_kotlin_class", isKotlinClass);
        structured.addProperty("kotlin_metadata_present", kotlinMeta != null);
        structured.addProperty("kotlin_metadata_stripped", kotlinMeta == null && !kotlinMarkers.isEmpty());
        if (!kotlinMarkers.isEmpty()) {
            JsonArray markersArr = new JsonArray();
            for (String marker : kotlinMarkers) {
                markersArr.add(marker);
            }
            structured.add("kotlin_markers", markersArr);
        }
        if (kotlinMeta != null) {
            structured.add("kotlin_metadata", kotlinMeta);
        } else {
            structured.add("kotlin_metadata", JsonNull.INSTANCE);
        }
        structured.add("merge_host_signals", mergeSignals);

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

        boolean suspectedMerge = mergeSignals.get("suspected_r8_merge_host").getAsBoolean();
        String summary = String.format(
                "Class %s [raw: %s, kind: %s%s%s] (%d/%d fields, %d/%d methods, %d inner classes)%s.",
                cls.getFullName(),
                cls.getRawName(),
                classKind,
                sourceFile != null ? ", src: " + sourceFile : "",
                suspectedMerge ? ", suspected_r8_merge_host=true" : "",
                fields.size(),
                fieldsTotal,
                methods.size(),
                methodsTotal,
                innerClasses.size(),
                membersTruncated ? " [members_truncated=true]" : ""
        );
        return McpTool.successResult(summary, structured);
    }

    /**
     * Recovers {@code SourceFile} even when {@link ClassNode} dropped {@link JadxAttrType#SOURCE_FILE}
     * because the filename matched the class short name or {@code "SourceFile"}.
     */
    private static String extractSourceFile(ClassNode node) {
        SourceFileAttr retained = node.get(JadxAttrType.SOURCE_FILE);
        if (retained != null && retained.getFileName() != null && !retained.getFileName().isBlank()) {
            return retained.getFileName();
        }
        IClassData clsData = node.getClsData();
        if (clsData != null) {
            try {
                List<IJadxAttribute> attrs = clsData.getAttributes();
                if (attrs != null) {
                    for (IJadxAttribute attr : attrs) {
                        if (attr instanceof SourceFileAttr sfa
                                && sfa.getFileName() != null
                                && !sfa.getFileName().isBlank()) {
                            return sfa.getFileName();
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // Best-effort raw attribute inspection.
            }
        }
        return null;
    }

    private static IAnnotation findClassAnnotation(ClassNode node, String descriptor) {
        IAnnotation direct = node.getAnnotation(descriptor);
        if (direct != null) {
            return direct;
        }
        IClassData clsData = node.getClsData();
        if (clsData != null) {
            try {
                List<IJadxAttribute> attrs = clsData.getAttributes();
                if (attrs != null) {
                    for (IJadxAttribute attr : attrs) {
                        if (attr instanceof AnnotationsAttr annAttr) {
                            IAnnotation found = annAttr.get(descriptor);
                            if (found != null) {
                                return found;
                            }
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // Best-effort raw annotation lookup after ClassNode.unload().
            }
        }
        return null;
    }

    private static List<String> detectKotlinCompilerMarkers(ClassNode node,
                                                            String sourceFile,
                                                            boolean hasMetadataAnn) {
        Set<String> markers = new LinkedHashSet<>();
        if (hasMetadataAnn) {
            markers.add("kotlin_metadata_annotation");
        }
        if (sourceFile != null && sourceFile.toLowerCase(Locale.ROOT).endsWith(".kt")) {
            markers.add("kt_source_file");
        }
        String rawName = node.getRawName();
        if ("Companion".equals(node.getAlias()) || rawName.endsWith("$Companion")) {
            markers.add("companion_class");
        } else if (rawName.endsWith("$DefaultImpls")) {
            markers.add("interface_default_impls");
        } else if (rawName.endsWith("$WhenMappings")) {
            markers.add("when_mappings");
        }
        ArgType superType = node.getSuperClass();
        if (superType != null && superType.isObject()) {
            String supObj = superType.getObject();
            if (supObj != null && (supObj.startsWith("kotlin.jvm.internal.") || supObj.startsWith("kotlin.coroutines.jvm.internal."))) {
                markers.add("kotlin_runtime_superclass");
            }
        }
        for (MethodNode mth : node.getMethods()) {
            if (mth.getArgTypes() != null) {
                for (ArgType arg : mth.getArgTypes()) {
                    if (arg != null && arg.isObject()) {
                        String obj = arg.getObject();
                        if ("kotlin.jvm.internal.DefaultConstructorMarker".equals(obj)) {
                            markers.add("default_constructor_marker");
                        } else if ("kotlin.coroutines.Continuation".equals(obj)) {
                            markers.add("suspend_continuation_param");
                        }
                    }
                }
            }
            for (MethodNode callee : mth.getUsed()) {
                String calleeCls = callee.getParentClass() != null ? callee.getParentClass().getRawName() : "";
                if ("kotlin.jvm.internal.Intrinsics".equals(calleeCls)) {
                    markers.add("kotlin_intrinsics_callee");
                    break;
                }
            }
        }
        return List.copyOf(markers);
    }

    private static JsonObject extractKotlinMetadata(ClassNode node) {
        IAnnotation ann = findClassAnnotation(node, KOTLIN_METADATA_ANNOTATION);
        if (ann == null) {
            return null;
        }
        JsonObject out = new JsonObject();
        Map<String, EncodedValue> values = ann.getValues();
        Integer k = readAnnInt(values, "k");
        int[] mv = readAnnIntArray(values, "mv");
        Integer xi = readAnnInt(values, "xi");
        String xs = readAnnString(values, "xs");
        String pn = readAnnString(values, "pn");
        List<String> d2 = readAnnStringList(values, "d2");

        int kindCode = k != null ? k : 1;
        String kindLabel = switch (kindCode) {
            case 1 -> "class";
            case 2 -> "file_facade";
            case 3 -> "synthetic_class";
            case 4 -> "multi_file_class_facade";
            case 5 -> "multi_file_class_part";
            default -> "unknown_" + kindCode;
        };
        out.addProperty("kind_code", kindCode);
        out.addProperty("kind", kindLabel);
        if (mv != null && mv.length > 0) {
            StringBuilder mvStr = new StringBuilder();
            JsonArray mvArr = new JsonArray();
            for (int i = 0; i < mv.length; i++) {
                if (i > 0) {
                    mvStr.append('.');
                }
                mvStr.append(mv[i]);
                mvArr.add(mv[i]);
            }
            out.addProperty("metadata_version", mvStr.toString());
            out.add("mv", mvArr);
        }
        if (xi != null) {
            out.addProperty("extra_int", xi);
        }
        if (xs != null && !xs.isBlank()) {
            out.addProperty("extra_string", xs);
        }
        if (pn != null && !pn.isBlank()) {
            out.addProperty("package_name", pn);
        }

        // Fallback original Kotlin name from d2[0] descriptor when k == 1.
        String fallbackOrigName = null;
        if (kindCode == 1 && !d2.isEmpty()) {
            String first = d2.getFirst();
            if (first != null && first.startsWith("L") && first.endsWith(";") && first.length() > 2) {
                fallbackOrigName = Utils.cleanObjectName(first);
            }
        }

        boolean isData = node.getAccessFlags().isData();
        boolean isCompanion = "Companion".equals(node.getAlias()) || node.getRawName().endsWith("$Companion");
        boolean isValue = false;
        boolean isFunInterface = false;
        boolean isInner = false;
        boolean isSynthetic = kindCode == 3 || node.getAccessFlags().isSynthetic();
        String originalKotlinName = fallbackOrigName;
        String companionObjectName = null;

        try {
            KotlinClassMetadata parsed = KotlinMetadataExtKt.getKotlinClassMetadata(node);
            switch (parsed) {
                case KotlinClassMetadata.Class clsMeta -> {
                    KmClass kmCls = clsMeta.getKmClass();
                    if (kmCls.getName() != null && !kmCls.getName().isBlank()) {
                        originalKotlinName = kmCls.getName().replace('/', '.');
                    }
                    ClassKind ck = Attributes.getKind(kmCls);
                    out.addProperty("kotlin_class_kind", ck.name().toLowerCase(Locale.ROOT));
                    isCompanion = isCompanion || ck == ClassKind.COMPANION_OBJECT;
                    isData = isData || Attributes.isData(kmCls);
                    isValue = Attributes.isValue(kmCls);
                    isFunInterface = Attributes.isFunInterface(kmCls);
                    isInner = Attributes.isInner(kmCls);
                    companionObjectName = kmCls.getCompanionObject();

                    populateKmMembers(out, kmCls.getFunctions(), kmCls.getProperties());
                    List<String> sealed = kmCls.getSealedSubclasses();
                    if (!sealed.isEmpty()) {
                        JsonArray sealedArr = new JsonArray();
                        int cap = Math.min(sealed.size(), MAX_KOTLIN_SAMPLE);
                        for (int i = 0; i < cap; i++) {
                            sealedArr.add(sealed.get(i).replace('/', '.'));
                        }
                        out.addProperty("sealed_subclass_count", sealed.size());
                        out.add("sealed_subclasses_sample", sealedArr);
                    }
                }
                case KotlinClassMetadata.FileFacade facadeMeta -> {
                    KmPackage kmPkg = facadeMeta.getKmPackage();
                    populateKmMembers(out, kmPkg.getFunctions(), kmPkg.getProperties());
                }
                case KotlinClassMetadata.MultiFileClassPart partMeta -> {
                    out.addProperty("facade_class_name", partMeta.getFacadeClassName().replace('/', '.'));
                    KmPackage kmPkg = partMeta.getKmPackage();
                    populateKmMembers(out, kmPkg.getFunctions(), kmPkg.getProperties());
                }
                case KotlinClassMetadata.MultiFileClassFacade multiMeta -> {
                    JsonArray parts = new JsonArray();
                    for (String part : multiMeta.getPartClassNames()) {
                        parts.add(part.replace('/', '.'));
                    }
                    out.add("part_class_names", parts);
                }
                case KotlinClassMetadata.SyntheticClass synthMeta -> {
                    isSynthetic = true;
                    out.addProperty("is_lambda", synthMeta.isLambda());
                }
                case null, default -> {
                    // Unrecognized or future metadata version; basic annotation summary still populated.
                }
            }
        } catch (Throwable ignored) {
            // Keep basic @kotlin.Metadata annotation summary when lenient KmClass decoding fails.
        }

        if (originalKotlinName != null && !originalKotlinName.isBlank()) {
            out.addProperty("original_kotlin_name", originalKotlinName);
        } else {
            out.add("original_kotlin_name", JsonNull.INSTANCE);
        }
        if (companionObjectName != null && !companionObjectName.isBlank()) {
            out.addProperty("companion_object", companionObjectName);
        }
        out.addProperty("is_companion", isCompanion);
        out.addProperty("is_data", isData);
        out.addProperty("is_value", isValue);
        out.addProperty("is_fun_interface", isFunInterface);
        out.addProperty("is_inner", isInner);
        out.addProperty("is_synthetic", isSynthetic);
        return out;
    }

    private static void populateKmMembers(JsonObject out,
                                          List<KmFunction> functions,
                                          List<KmProperty> properties) {
        out.addProperty("kotlin_function_count", functions.size());
        if (!functions.isEmpty()) {
            JsonArray fnArr = new JsonArray();
            int cap = Math.min(functions.size(), MAX_KOTLIN_SAMPLE);
            for (int i = 0; i < cap; i++) {
                fnArr.add(functions.get(i).getName());
            }
            out.add("kotlin_functions_sample", fnArr);
        }
        out.addProperty("kotlin_property_count", properties.size());
        if (!properties.isEmpty()) {
            JsonArray propArr = new JsonArray();
            int cap = Math.min(properties.size(), MAX_KOTLIN_SAMPLE);
            for (int i = 0; i < cap; i++) {
                propArr.add(properties.get(i).getName());
            }
            out.add("kotlin_properties_sample", propArr);
        }
    }

    /**
     * Zero-decompilation heuristic detecting R8 horizontal class-merging hosts (such as a surviving
     * {@code Companion} / singleton / utility class absorbing dozens of unrelated methods and fields
     * spanning heterogeneous external packages).
     */
    private static JsonObject analyzeMergeHostSignals(ClassNode node, JsonObject kotlinMeta) {
        String ownPkg = effectivePackage(node);
        String ownRoot = ecosystemRoot(ownPkg);
        String topPkg = effectivePackage(node.getTopParentClass());
        String topRoot = ecosystemRoot(topPkg);

        boolean isCompanionOrSingleton = "Companion".equals(node.getAlias())
                || node.getRawName().endsWith("$Companion")
                || (kotlinMeta != null && kotlinMeta.has("is_companion") && kotlinMeta.get("is_companion").getAsBoolean())
                || hasSingletonInstanceField(node);

        Set<String> externalPackages = new LinkedHashSet<>();
        Set<String> externalEcosystems = new LinkedHashSet<>();
        Set<String> externalCallerPackages = new LinkedHashSet<>();

        int nonCtorMethods = 0;
        int foreignDomainMethods = 0;

        for (FieldNode fld : node.getFields()) {
            collectExternalPackagesFromArgType(fld.getType(), ownRoot, topRoot, externalPackages, externalEcosystems);
            for (MethodNode caller : fld.getUseIn()) {
                String callerPkg = effectivePackage(caller.getParentClass());
                String callerRoot = ecosystemRoot(callerPkg);
                if (isExternalNonPlatform(callerPkg, callerRoot, ownRoot, topRoot)) {
                    externalCallerPackages.add(callerPkg);
                }
            }
        }

        for (MethodNode mth : node.getMethods()) {
            if (mth.isConstructor() || mth.getMethodInfo().isClassInit()) {
                continue;
            }
            nonCtorMethods++;

            Set<String> mthExtPkgs = new LinkedHashSet<>();
            Set<String> mthExtRoots = new LinkedHashSet<>();
            boolean touchesOwnDomain = touchesOwnEcosystem(mth.getReturnType(), ownRoot, topRoot);

            collectExternalPackagesFromArgType(mth.getReturnType(), ownRoot, topRoot, mthExtPkgs, mthExtRoots);
            if (mth.getArgTypes() != null) {
                for (ArgType arg : mth.getArgTypes()) {
                    if (touchesOwnEcosystem(arg, ownRoot, topRoot)) {
                        touchesOwnDomain = true;
                    }
                    collectExternalPackagesFromArgType(arg, ownRoot, topRoot, mthExtPkgs, mthExtRoots);
                }
            }
            for (MethodNode callee : mth.getUsed()) {
                ClassNode calleeCls = callee.getParentClass();
                if (calleeCls == null || calleeCls.equals(node) || calleeCls.getTopParentClass().equals(node.getTopParentClass())) {
                    continue;
                }
                String calleePkg = effectivePackage(calleeCls);
                String calleeRoot = ecosystemRoot(calleePkg);
                if (!ownRoot.isEmpty() && (calleeRoot.equals(ownRoot) || calleeRoot.equals(topRoot))) {
                    touchesOwnDomain = true;
                } else if (isExternalNonPlatform(calleePkg, calleeRoot, ownRoot, topRoot)) {
                    mthExtPkgs.add(calleePkg);
                    mthExtRoots.add(calleeRoot);
                }
            }

            externalPackages.addAll(mthExtPkgs);
            externalEcosystems.addAll(mthExtRoots);
            if (!touchesOwnDomain && !mthExtPkgs.isEmpty()) {
                foreignDomainMethods++;
            }

            for (MethodNode caller : mth.getUseIn()) {
                String callerPkg = effectivePackage(caller.getParentClass());
                String callerRoot = ecosystemRoot(callerPkg);
                if (isExternalNonPlatform(callerPkg, callerRoot, ownRoot, topRoot)) {
                    externalCallerPackages.add(callerPkg);
                }
            }
        }

        int extPkgCount = externalPackages.size();
        int extEcoCount = externalEcosystems.size();
        int extCallerPkgCount = externalCallerPackages.size();

        List<String> reasons = new ArrayList<>();
        boolean suspected = false;
        String confidence = "none";

        if (isCompanionOrSingleton
                && nonCtorMethods >= 8
                && foreignDomainMethods >= 5
                && extPkgCount >= 5
                && extEcoCount >= 3) {
            suspected = true;
            confidence = (foreignDomainMethods >= 12 && extPkgCount >= 8) ? "high" : "medium";
            reasons.add(String.format(
                    "Companion/singleton host in package '%s' declares %d non-constructor methods (%d foreign-domain methods with zero '%s' type/callee affinity) spanning %d external packages across %d distinct package ecosystems.",
                    ownPkg.isEmpty() ? "<default>" : ownPkg,
                    nonCtorMethods,
                    foreignDomainMethods,
                    ownRoot.isEmpty() ? "<default>" : ownRoot,
                    extPkgCount,
                    extEcoCount
            ));
        } else if (nonCtorMethods >= 15
                && foreignDomainMethods >= 10
                && foreignDomainMethods * 2 >= nonCtorMethods
                && extPkgCount >= 10
                && extEcoCount >= 4
                && extCallerPkgCount >= 4) {
            suspected = true;
            confidence = (foreignDomainMethods >= 18 && extEcoCount >= 6) ? "high" : "medium";
            reasons.add(String.format(
                    "Class holds %d foreign-domain methods (out of %d) referencing %d external packages (%d ecosystems) and called from %d external packages, characteristic of R8 horizontal class merging.",
                    foreignDomainMethods,
                    nonCtorMethods,
                    extPkgCount,
                    extEcoCount,
                    extCallerPkgCount
            ));
        }

        if (suspected && extCallerPkgCount >= 3) {
            reasons.add(String.format("Members are invoked across %d external caller packages.", extCallerPkgCount));
        }

        JsonObject out = new JsonObject();
        out.addProperty("suspected_r8_merge_host", suspected);
        out.addProperty("confidence", confidence);
        out.addProperty("companion_or_singleton_host", isCompanionOrSingleton);
        out.addProperty("non_constructor_method_count", nonCtorMethods);
        out.addProperty("foreign_domain_method_count", foreignDomainMethods);
        out.addProperty("external_package_count", extPkgCount);
        out.addProperty("external_ecosystem_count", extEcoCount);
        out.addProperty("external_caller_package_count", extCallerPkgCount);
        if (suspected) {
            JsonArray pkgSample = new JsonArray();
            int i = 0;
            for (String p : externalPackages) {
                if (i++ >= MAX_EXTERNAL_PKG_SAMPLE) {
                    break;
                }
                pkgSample.add(p);
            }
            out.add("external_packages_sample", pkgSample);
            JsonArray reasonsArr = new JsonArray();
            for (String r : reasons) {
                reasonsArr.add(r);
            }
            out.add("reasons", reasonsArr);
        }
        return out;
    }

    private static boolean hasSingletonInstanceField(ClassNode node) {
        String selfFull = node.getClassInfo().makeRawFullName();
        for (FieldNode fld : node.getFields()) {
            AccessInfo acc = fld.getAccessFlags();
            if (acc.isStatic() && acc.isFinal() && fld.getType() != null && fld.getType().isObject()) {
                if (selfFull.equals(fld.getType().getObject())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void collectExternalPackagesFromArgType(ArgType type,
                                                           String ownRoot,
                                                           String topRoot,
                                                           Set<String> pkgSink,
                                                           Set<String> ecoSink) {
        if (type == null) {
            return;
        }
        if (type.isArray()) {
            collectExternalPackagesFromArgType(type.getArrayElement(), ownRoot, topRoot, pkgSink, ecoSink);
            return;
        }
        if (!type.isObject()) {
            return;
        }
        String objName = type.getObject();
        if (objName != null && !objName.isEmpty()) {
            int dot = objName.lastIndexOf('.');
            String pkg = dot > 0 ? objName.substring(0, dot) : "";
            String root = ecosystemRoot(pkg);
            if (isExternalNonPlatform(pkg, root, ownRoot, topRoot)) {
                pkgSink.add(pkg);
                ecoSink.add(root);
            }
        }
        List<ArgType> genericTypes = type.getGenericTypes();
        if (genericTypes != null) {
            for (ArgType gt : genericTypes) {
                collectExternalPackagesFromArgType(gt, ownRoot, topRoot, pkgSink, ecoSink);
            }
        }
    }

    private static boolean touchesOwnEcosystem(ArgType type, String ownRoot, String topRoot) {
        if (type == null || ownRoot.isEmpty()) {
            return false;
        }
        if (type.isArray()) {
            return touchesOwnEcosystem(type.getArrayElement(), ownRoot, topRoot);
        }
        if (!type.isObject()) {
            return false;
        }
        String obj = type.getObject();
        if (obj != null) {
            int dot = obj.lastIndexOf('.');
            String pkg = dot > 0 ? obj.substring(0, dot) : "";
            String root = ecosystemRoot(pkg);
            if (root.equals(ownRoot) || (!topRoot.isEmpty() && root.equals(topRoot))) {
                return true;
            }
        }
        List<ArgType> genericTypes = type.getGenericTypes();
        if (genericTypes != null) {
            for (ArgType gt : genericTypes) {
                if (touchesOwnEcosystem(gt, ownRoot, topRoot)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isExternalNonPlatform(String pkg, String ecoRoot, String ownRoot, String topRoot) {
        if (pkg == null || pkg.isEmpty() || "defpackage".equals(pkg)) {
            return false;
        }
        String withDot = pkg + ".";
        for (String prefix : PLATFORM_PACKAGE_PREFIXES) {
            if (withDot.startsWith(prefix)) {
                return false;
            }
        }
        if (!ownRoot.isEmpty() && ecoRoot.equals(ownRoot)) {
            return false;
        }
        if (!topRoot.isEmpty() && ecoRoot.equals(topRoot)) {
            return false;
        }
        return true;
    }

    private static String effectivePackage(ClassNode cls) {
        if (cls == null) {
            return "";
        }
        String aliasPkg = cls.getPackage();
        if (aliasPkg != null && !aliasPkg.isBlank() && !"defpackage".equals(aliasPkg)) {
            return aliasPkg;
        }
        String rawPkg = cls.getClassInfo().getPackage();
        return rawPkg != null ? rawPkg : "";
    }

    private static String ecosystemRoot(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return "";
        }
        int firstDot = pkg.indexOf('.');
        if (firstDot < 0) {
            return pkg;
        }
        int secondDot = pkg.indexOf('.', firstDot + 1);
        if (secondDot < 0) {
            return pkg;
        }
        return pkg.substring(0, secondDot);
    }

    private static Integer readAnnInt(Map<String, EncodedValue> values, String key) {
        if (values == null) {
            return null;
        }
        EncodedValue ev = values.get(key);
        if (ev != null && ev.getType() == EncodedType.ENCODED_INT && ev.getValue() instanceof Integer i) {
            return i;
        }
        return null;
    }

    private static String readAnnString(Map<String, EncodedValue> values, String key) {
        if (values == null) {
            return null;
        }
        EncodedValue ev = values.get(key);
        if (ev != null && ev.getType() == EncodedType.ENCODED_STRING && ev.getValue() instanceof String s) {
            return s;
        }
        return null;
    }

    private static int[] readAnnIntArray(Map<String, EncodedValue> values, String key) {
        if (values == null) {
            return null;
        }
        EncodedValue ev = values.get(key);
        if (ev == null || ev.getType() != EncodedType.ENCODED_ARRAY || !(ev.getValue() instanceof List<?> list)) {
            return null;
        }
        int[] out = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (item instanceof EncodedValue itemEv && itemEv.getValue() instanceof Integer num) {
                out[i] = num;
            } else if (item instanceof Integer num) {
                out[i] = num;
            } else {
                return null;
            }
        }
        return out;
    }

    private static List<String> readAnnStringList(Map<String, EncodedValue> values, String key) {
        if (values == null) {
            return List.of();
        }
        EncodedValue ev = values.get(key);
        if (ev == null || ev.getType() != EncodedType.ENCODED_ARRAY || !(ev.getValue() instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof EncodedValue itemEv && itemEv.getValue() != null) {
                out.add(String.valueOf(itemEv.getValue()));
            } else if (item instanceof String s) {
                out.add(s);
            }
        }
        return out;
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
