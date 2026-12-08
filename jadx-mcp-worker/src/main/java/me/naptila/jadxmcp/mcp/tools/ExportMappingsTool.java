package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Exports active symbol renames from the JADX workspace into standard mapping formats
 * (Tiny v2, ProGuard, Enigma, SRG, TSRG, Recaf Simple) without triggering class decompilation.
 */
public final class ExportMappingsTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "format",
            "direction",
            "output_path",
            "overwrite",
            ConditionalReadSupport.ARGUMENT
    );
    private static final Map<String, MappingFormat> WRITABLE_FORMATS = buildWritableFormats();
    private static final Set<String> DIRECTIONS = Set.of("original_to_current", "current_to_original");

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
        return "Export active class, method, and field renames in Tiny v2 ('tiny_2' / 'tiny2'), ProGuard ('proguard'), Enigma, SRG/XSRG, TSRG ('tsrg' / 'tsrg_2'), or Recaf Simple format.";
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
        props.put("output_path", JsonSchemas.string("Optional absolute file path to atomically save the exported mapping text."));
        props.put("overwrite", JsonSchemas.bool(false, "Allow replacing an existing output_path."));
        props.put(ConditionalReadSupport.ARGUMENT, ConditionalReadSupport.schemaProperty());
        return JsonSchemas.object(props, List.of());
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String requestedFormat = ToolArguments.enumString(arguments, "format", "tiny_2", WRITABLE_FORMATS.keySet());
        String canonicalFormat = canonicalizeFormatName(requestedFormat);
        String direction = ToolArguments.enumString(arguments, "direction", "original_to_current", DIRECTIONS);
        String outputPath = ToolArguments.optionalString(arguments, "output_path");
        boolean overwrite = ToolArguments.bool(arguments, "overwrite", false);
        String ifSha256 = ConditionalReadSupport.parse(arguments);

        MappingFormat format = WRITABLE_FORMATS.get(canonicalFormat);
        boolean reverse = "current_to_original".equals(direction);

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
                    String rawInternal = toInternalName(clsInfo.makeRawFullName());
                    String aliasInternal = stripDefpackage(toInternalName(clsInfo.makeAliasRawFullName()));
                    boolean clsRenamed = !rawInternal.equals(aliasInternal);

                    List<FieldNode> renamedFields = new ArrayList<>();
                    for (FieldNode fld : clsNode.getFields()) {
                        FieldInfo fInfo = fld.getFieldInfo();
                        String alias = fld.getAlias();
                        if (alias != null && !alias.equals(fInfo.getName())) {
                            renamedFields.add(fld);
                        }
                    }

                    List<MethodNode> renamedMethods = new ArrayList<>();
                    for (MethodNode mth : clsNode.getMethods()) {
                        MethodInfo mInfo = mth.getMethodInfo();
                        String alias = mth.getAlias();
                        if (alias != null && !alias.equals(mInfo.getName()) && !mInfo.isConstructor() && !mInfo.isClassInit()) {
                            renamedMethods.add(mth);
                        }
                    }

                    if (!clsRenamed && renamedFields.isEmpty() && renamedMethods.isEmpty()) {
                        continue;
                    }

                    if (tree.visitClass(rawInternal)) {
                        tree.visitDstName(MappedElementKind.CLASS, 0, aliasInternal);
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
            String sha256 = Hashing.sha256(content);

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
                        temp -> Files.writeString(temp, content, StandardCharsets.UTF_8),
                        p -> {
                            if (!Files.isRegularFile(p)) {
                                throw new java.io.IOException("mapping file was not created");
                            }
                        }
                );
                writtenFile = installed.path().toString();
            }

            JsonObject structured = new JsonObject();
            structured.addProperty("format", canonicalFormat);
            structured.addProperty("direction", direction);
            structured.addProperty("exported_classes", exportedClasses);
            structured.addProperty("exported_methods", exportedMethods);
            structured.addProperty("exported_fields", exportedFields);
            if (writtenFile != null) {
                structured.addProperty("output_path", writtenFile);
            } else {
                structured.add("output_path", JsonNull.INSTANCE);
            }
            structured.addProperty("sha256", sha256);
            structured.addProperty("unchanged", false);
            structured.addProperty("content_text", content);

            if (ConditionalReadSupport.matches(ifSha256, sha256)) {
                ConditionalReadSupport.markUnchanged(structured, "content_text");
                return McpTool.successResult(
                        String.format("Exported mappings (%s) unchanged (sha256=%s).", canonicalFormat, sha256),
                        structured
                );
            }

            return McpTool.successResult(
                    String.format("Exported mappings in %s format (%d classes, %d methods, %d fields)%s.",
                            canonicalFormat,
                            exportedClasses,
                            exportedMethods,
                            exportedFields,
                            writtenFile != null ? " to " + writtenFile : ""),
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
