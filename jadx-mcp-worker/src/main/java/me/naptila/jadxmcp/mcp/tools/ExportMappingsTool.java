package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.data.ICodeRename;
import jadx.api.data.IJavaNodeRef;
import jadx.core.dex.info.ClassInfo;
import jadx.core.dex.info.FieldInfo;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.FieldNode;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.internal.AtomicFileInstaller;
import me.naptila.jadxmcp.mcp.util.ConditionalReadSupport;
import me.naptila.jadxmcp.mcp.util.Hashing;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;
import net.fabricmc.mappingio.MappedElementKind;
import net.fabricmc.mappingio.MappingVisitor;
import net.fabricmc.mappingio.MappingWriter;
import net.fabricmc.mappingio.adapter.MappingSourceNsSwitch;
import net.fabricmc.mappingio.format.MappingFormat;
import net.fabricmc.mappingio.tree.MemoryMappingTree;
import net.fabricmc.mappingio.tree.VisitOrder;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Exports active symbol renames from the JADX workspace into standard mapping formats
 * (Tiny v2, ProGuard, Enigma, SRG, TSRG, Recaf Simple) without triggering class decompilation.
 */
public final class ExportMappingsTool implements McpTool {
    private static final int DEFAULT_INLINE_MAX_CHARS = 200_000;
    private static final int MAX_INLINE_CHARS = 2_000_000;
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "format",
            "direction",
            "scope",
            "output_path",
            "overwrite",
            "include_content",
            "max_chars",
            ConditionalReadSupport.ARGUMENT
    );
    private static final Map<String, MappingFormat> WRITABLE_FORMATS = buildWritableFormats();
    private static final Set<String> DIRECTIONS = Set.of("original_to_current", "current_to_original");
    private static final Set<String> SCOPES = Set.of("user", "all");

    private final JadxSessionContext session;

    public ExportMappingsTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "export_mappings";
    }

    @Override
    public String description() {
        return "Export symbol renames in Tiny v2 ('tiny_2' / 'tiny2'), ProGuard ('proguard'), Enigma, SRG/XSRG, TSRG ('tsrg' / 'tsrg_2'), CSRG, JAM, Recaf Simple, or JOBF format (defaults to user/imported renames only).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("format", JsonSchemas.enumString(
                new ArrayList<>(WRITABLE_FORMATS.keySet()),
                "tiny_2",
                "Target mapping format ('tiny_2' and 'tiny2' both select Tiny v2)."
        ));
        props.put("direction", JsonSchemas.enumString(
                List.of("original_to_current", "current_to_original"),
                "original_to_current",
                "Mapping namespace direction ('current_to_original' produces standard ProGuard renamed -> obfuscated layout)."
        ));
        props.put("scope", JsonSchemas.enumString(
                List.of("user", "all"),
                "user",
                "Rename scope: 'user' exports only explicit user/imported session renames; 'all' also includes JADX auto-deobfuscator aliases."
        ));
        props.put("output_path", JsonSchemas.string("Optional absolute file path to atomically save the exported mapping text."));
        props.put("overwrite", JsonSchemas.bool(false, "Allow replacing an existing output_path."));
        props.put("include_content", JsonSchemas.optionalBoolean("Include inline content_text in the response (defaults to true when output_path is omitted, false when output_path is set)."));
        props.put("max_chars", JsonSchemas.integer(64, MAX_INLINE_CHARS, DEFAULT_INLINE_MAX_CHARS, "Maximum inline content_text characters when include_content is active."));
        props.put(ConditionalReadSupport.ARGUMENT, ConditionalReadSupport.schemaProperty());
        return JsonSchemas.object(props, List.of());
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String requestedFormat = ToolArguments.enumString(arguments, "format", "tiny_2", WRITABLE_FORMATS.keySet());
        String canonicalFormat = canonicalizeFormatName(requestedFormat);
        String direction = ToolArguments.enumString(arguments, "direction", "original_to_current", DIRECTIONS);
        String scope = ToolArguments.enumString(arguments, "scope", "user", SCOPES);
        String outputPath = ToolArguments.optionalString(arguments, "output_path");
        boolean overwrite = ToolArguments.bool(arguments, "overwrite", false);
        Boolean includeContentOpt = ToolArguments.optionalBoolean(arguments, "include_content");
        boolean includeContent = includeContentOpt != null ? includeContentOpt : (outputPath == null);
        int maxChars = ToolArguments.integer(arguments, "max_chars", DEFAULT_INLINE_MAX_CHARS, 64, MAX_INLINE_CHARS);
        String ifSha256 = ConditionalReadSupport.parse(arguments);

        MappingFormat format = WRITABLE_FORMATS.get(canonicalFormat);
        boolean reverse = "current_to_original".equals(direction);
        boolean userOnly = "user".equals(scope);

        Set<String> userRenamedClasses = new HashSet<>();
        Set<String> userRenamedPkgs = new HashSet<>();
        Map<String, Set<String>> userRenamedFields = new HashMap<>();
        Map<String, Set<String>> userRenamedMethods = new HashMap<>();
        if (userOnly) {
            for (ICodeRename r : session.codeData().getRenames()) {
                if (r.getCodeRef() != null || r.getNewName() == null || r.getNewName().isBlank()) {
                    continue;
                }
                IJavaNodeRef ref = r.getNodeRef();
                if (ref == null || ref.getType() == null) {
                    continue;
                }
                switch (ref.getType()) {
                    case PKG -> userRenamedPkgs.add(ref.getDeclaringClass());
                    case CLASS -> userRenamedClasses.add(ref.getDeclaringClass());
                    case FIELD -> userRenamedFields
                            .computeIfAbsent(ref.getDeclaringClass(), k -> new HashSet<>())
                            .add(ref.getShortId());
                    case METHOD -> userRenamedMethods
                            .computeIfAbsent(ref.getDeclaringClass(), k -> new HashSet<>())
                            .add(ref.getShortId());
                }
            }
        }

        JadxDecompiler decompiler = session.requireDecompiler();
        MemoryMappingTree tree = new MemoryMappingTree();
        int exportedClasses = 0;
        int exportedMethods = 0;
        int exportedFields = 0;

        try {
            if (tree.visitHeader()) {
                tree.visitNamespaces("official", List.of("named"));
            }
            if (tree.visitContent()) {
                for (JavaClass cls : decompiler.getClassesWithInners()) {
                    ToolCancellation.checkCancelled();
                    ClassNode clsNode = cls.getClassNode();
                    ClassInfo clsInfo = clsNode.getClassInfo();
                    String rawClsKey = clsNode.getRawName();
                    String rawPkg = clsInfo.getPackage();
                    String rawInternal = toInternalName(clsInfo.makeRawFullName());
                    String aliasInternal = stripDefpackage(toInternalName(clsInfo.makeAliasRawFullName()));
                    boolean clsUserRenamed = !userOnly
                            || userRenamedClasses.contains(rawClsKey)
                            || isUnderRenamedPackage(rawPkg, userRenamedPkgs);
                    boolean clsRenamed = clsUserRenamed && !rawInternal.equals(aliasInternal);

                    Set<String> allowedFlds = userOnly ? userRenamedFields.getOrDefault(rawClsKey, Set.of()) : null;
                    List<FieldNode> renamedFields = new ArrayList<>();
                    for (FieldNode fld : clsNode.getFields()) {
                        FieldInfo fInfo = fld.getFieldInfo();
                        if (userOnly && !allowedFlds.contains(fInfo.getShortId())) {
                            continue;
                        }
                        String alias = fld.getAlias();
                        if (alias != null && !alias.equals(fInfo.getName())) {
                            renamedFields.add(fld);
                        }
                    }

                    Set<String> allowedMths = userOnly ? userRenamedMethods.getOrDefault(rawClsKey, Set.of()) : null;
                    List<MethodNode> renamedMethods = new ArrayList<>();
                    for (MethodNode mth : clsNode.getMethods()) {
                        MethodInfo mInfo = mth.getMethodInfo();
                        if (userOnly && !allowedMths.contains(mInfo.getShortId())) {
                            continue;
                        }
                        String alias = mth.getAlias();
                        if (alias != null && !alias.equals(mInfo.getName()) && !mInfo.isConstructor() && !mInfo.isClassInit()) {
                            renamedMethods.add(mth);
                        }
                    }

                    if (!clsRenamed && renamedFields.isEmpty() && renamedMethods.isEmpty()) {
                        continue;
                    }

                    String effectiveDstCls = clsRenamed ? aliasInternal : rawInternal;
                    if (tree.visitClass(rawInternal)) {
                        tree.visitDstName(MappedElementKind.CLASS, 0, effectiveDstCls);
                        if (clsRenamed) {
                            exportedClasses++;
                        }
                        if (tree.visitElementContent(MappedElementKind.CLASS)) {
                            for (FieldNode fld : renamedFields) {
                                FieldInfo fInfo = fld.getFieldInfo();
                                String rawFld = fInfo.getName();
                                String aliasFld = fld.getAlias();
                                String desc = extractFieldDescriptor(fInfo.getShortId());
                                if (tree.visitField(rawFld, desc)) {
                                    tree.visitDstName(MappedElementKind.FIELD, 0, aliasFld);
                                    tree.visitElementContent(MappedElementKind.FIELD);
                                    exportedFields++;
                                }
                            }

                            for (MethodNode mth : renamedMethods) {
                                MethodInfo mInfo = mth.getMethodInfo();
                                String rawMth = mInfo.getName();
                                String aliasMth = mth.getAlias();
                                String desc = extractMethodDescriptor(mInfo.getShortId());
                                if (tree.visitMethod(rawMth, desc)) {
                                    tree.visitDstName(MappedElementKind.METHOD, 0, aliasMth);
                                    tree.visitElementContent(MappedElementKind.METHOD);
                                    exportedMethods++;
                                }
                            }
                        }
                    }
                }
            }
            tree.visitEnd();

            StringWriter stringWriter = new StringWriter();
            try (MappingWriter rawWriter = MappingWriter.create(stringWriter, format)) {
                MappingVisitor visitor = reverse
                        ? new MappingSourceNsSwitch(rawWriter, "named")
                        : rawWriter;
                tree.accept(visitor, VisitOrder.createByName());
            }
            String content = stringWriter.toString();
            byte[] utf8Bytes = content.getBytes(StandardCharsets.UTF_8);
            long sizeBytes = utf8Bytes.length;
            String sha256 = Hashing.sha256(utf8Bytes);

            String writtenFile = null;
            if (outputPath != null) {
                Path dest = Path.of(outputPath);
                if (!dest.isAbsolute()) {
                    throw new IllegalArgumentException("output_path must be an absolute path");
                }
                AtomicFileInstaller.Result installed = AtomicFileInstaller.install(
                        session.protectedInputPaths(),
                        dest,
                        overwrite,
                        temp -> Files.write(temp, utf8Bytes),
                        p -> {
                            if (!Files.isRegularFile(p)) {
                                throw new java.io.IOException("mapping file was not created");
                            }
                        }
                );
                writtenFile = installed.path().toString();
                sizeBytes = installed.sizeBytes();
            }

            boolean contentTruncated = includeContent && content.length() > maxChars;
            String inlineText = includeContent
                    ? (contentTruncated ? content.substring(0, maxChars) : content)
                    : null;

            JsonObject structured = new JsonObject();
            structured.addProperty("format", canonicalFormat);
            structured.addProperty("direction", direction);
            structured.addProperty("scope", scope);
            structured.addProperty("exported_classes", exportedClasses);
            structured.addProperty("exported_methods", exportedMethods);
            structured.addProperty("exported_fields", exportedFields);
            structured.addProperty("size_bytes", sizeBytes);
            structured.addProperty("total_chars", content.length());
            structured.addProperty("returned_chars", inlineText != null ? inlineText.length() : 0);
            structured.addProperty("content_omitted", !includeContent);
            structured.addProperty("truncated", contentTruncated);
            if (writtenFile != null) {
                structured.addProperty("output_path", writtenFile);
            } else {
                structured.add("output_path", JsonNull.INSTANCE);
            }
            structured.addProperty("sha256", sha256);
            structured.addProperty("unchanged", false);
            if (inlineText != null) {
                structured.addProperty("content_text", inlineText);
            }

            if (ConditionalReadSupport.matches(ifSha256, sha256)) {
                ConditionalReadSupport.markUnchanged(structured, "content_text");
                structured.addProperty("content_omitted", true);
                return McpTool.successResult(
                        String.format("Exported mappings (%s) unchanged (sha256=%s).", canonicalFormat, sha256),
                        structured
                );
            }

            return McpTool.successResult(
                    String.format("Exported %s mappings in %s format (%d classes, %d methods, %d fields, %d bytes)%s%s.",
                            scope,
                            canonicalFormat,
                            exportedClasses,
                            exportedMethods,
                            exportedFields,
                            sizeBytes,
                            writtenFile != null ? " to " + writtenFile : "",
                            contentTruncated ? " [inline content_text truncated to max_chars]" : ""),
                    structured
            );
        } catch (FileAlreadyExistsException ex) {
            return ToolErrors.error(
                    "output_exists",
                    "output_path already exists; pass overwrite=true to replace it: " + outputPath
            );
        } catch (Exception ex) {
            return ToolErrors.error(
                    "export_mappings_failed",
                    "Failed to export mappings: " + ToolErrors.safeExceptionMessage(ex)
            );
        }
    }

    private static boolean isUnderRenamedPackage(String rawPkg, Set<String> userRenamedPkgs) {
        if (rawPkg == null || userRenamedPkgs.isEmpty()) {
            return false;
        }
        if (userRenamedPkgs.contains(rawPkg)) {
            return true;
        }
        for (String renamedPkg : userRenamedPkgs) {
            if (renamedPkg != null && !renamedPkg.isEmpty() && rawPkg.startsWith(renamedPkg + ".")) {
                return true;
            }
        }
        return false;
    }

    static String canonicalizeFormatName(String name) {
        return switch (name) {
            case "tiny2" -> "tiny_2";
            case "tsrg2" -> "tsrg_2";
            default -> name;
        };
    }

    private static String toInternalName(String dottedName) {
        return dottedName == null ? "" : dottedName.replace('.', '/');
    }

    private static String stripDefpackage(String internalName) {
        if (internalName.startsWith("defpackage/")) {
            return internalName.substring("defpackage/".length());
        }
        return internalName;
    }

    private static String extractFieldDescriptor(String shortId) {
        int colon = shortId.indexOf(':');
        return colon >= 0 && colon + 1 < shortId.length() ? shortId.substring(colon + 1) : null;
    }

    private static String extractMethodDescriptor(String shortId) {
        int paren = shortId.indexOf('(');
        return paren >= 0 ? shortId.substring(paren) : null;
    }

    private static Map<String, MappingFormat> buildWritableFormats() {
        Map<String, MappingFormat> map = new LinkedHashMap<>();
        map.put("tiny_2", MappingFormat.TINY_2_FILE);
        map.put("tiny2", MappingFormat.TINY_2_FILE);
        map.put("proguard", MappingFormat.PROGUARD_FILE);
        map.put("tiny", MappingFormat.TINY_FILE);
        map.put("enigma", MappingFormat.ENIGMA_FILE);
        map.put("srg", MappingFormat.SRG_FILE);
        map.put("xsrg", MappingFormat.XSRG_FILE);
        map.put("tsrg", MappingFormat.TSRG_FILE);
        map.put("tsrg_2", MappingFormat.TSRG_2_FILE);
        map.put("tsrg2", MappingFormat.TSRG_2_FILE);
        map.put("csrg", MappingFormat.CSRG_FILE);
        map.put("jam", MappingFormat.JAM_FILE);
        map.put("recaf_simple", MappingFormat.RECAF_SIMPLE_FILE);
        map.put("jobf", MappingFormat.JOBF_FILE);
        return Collections.unmodifiableMap(map);
    }
}
