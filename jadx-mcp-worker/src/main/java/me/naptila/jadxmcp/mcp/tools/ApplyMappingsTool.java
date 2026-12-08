package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.data.ICodeRename;
import jadx.api.data.IJavaNodeRef;
import jadx.api.data.impl.JadxCodeRename;
import jadx.api.data.impl.JadxNodeRef;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.FieldNode;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;
import net.fabricmc.mappingio.MappingReader;
import net.fabricmc.mappingio.format.MappingFormat;
import net.fabricmc.mappingio.tree.MappingTree;
import net.fabricmc.mappingio.tree.MemoryMappingTree;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Batch-imports symbol mappings (ProGuard, Tiny v1/v2, Enigma, SRG/XSRG, TSRG v1/v2, JAM, CSRG, Recaf Simple, JOBF)
 * directly against {@link ClassNode} metadata without forcing class decompilation.
 */
public final class ApplyMappingsTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "mapping_text",
            "mapping_path",
            "format",
            "direction",
            "dry_run"
    );
    private static final Set<String> DIRECTION_MODES = Set.of("auto", "direct", "invert");

    static final Map<String, MappingFormat> FORMAT_ALIASES = buildFormatMap();

    private final JadxSessionContext session;

    public ApplyMappingsTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "apply_mappings";
    }

    @Override
    public String description() {
        return "Batch-apply symbol rename mappings from inline mapping_text or an absolute mapping_path (supports ProGuard, Tiny v1/v2 ['tiny_2'/'tiny2'], Enigma, SRG/XSRG, TSRG v1/v2, JAM, Recaf Simple, auto-direction detection, and dry_run).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("mapping_text", JsonSchemas.string("Inline mapping content (mutually exclusive with mapping_path)."));
        props.put("mapping_path", JsonSchemas.string("Absolute path to a mapping file on disk."));
        props.put("format", JsonSchemas.enumString(
                new ArrayList<>(FORMAT_ALIASES.keySet()),
                "auto",
                "Mapping file format ('auto' detects format from header/syntax; 'tiny2' aliases 'tiny_2')."
        ));
        props.put("direction", JsonSchemas.enumString(
                List.of("auto", "direct", "invert"),
                "auto",
                "Namespace direction: 'auto' automatically inverts standard ProGuard (original -> obfuscated) files when dst matches the loaded binary."
        ));
        props.put("dry_run", JsonSchemas.bool(false, "Preview matched symbol counts without modifying the workspace."));
        return JsonSchemas.object(props, List.of());
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String mappingText = ToolArguments.optionalString(arguments, "mapping_text");
        String mappingPath = ToolArguments.optionalString(arguments, "mapping_path");
        String formatAlias = ToolArguments.enumString(arguments, "format", "auto", FORMAT_ALIASES.keySet());
        String direction = ToolArguments.enumString(arguments, "direction", "auto", DIRECTION_MODES);
        boolean dryRun = ToolArguments.bool(arguments, "dry_run", false);

        if ((mappingText == null) == (mappingPath == null)) {
            throw new IllegalArgumentException("provide exactly one of mapping_text or mapping_path");
        }

        String rawContent;
        if (mappingPath != null) {
            Path path = Path.of(mappingPath);
            if (!path.isAbsolute()) {
                throw new IllegalArgumentException("mapping_path must be an absolute path");
            }
            try {
                rawContent = Files.readString(path, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                return ToolErrors.error("mapping_read_failed", "Failed to read mapping_path: " + ToolErrors.safeExceptionMessage(ex));
            }
        } else {
            rawContent = mappingText;
        }

        MappingFormat detectedFormat = FORMAT_ALIASES.get(formatAlias);
        MemoryMappingTree tree = new MemoryMappingTree();
        try {
            if (detectedFormat == null) {
                detectedFormat = MappingReader.detectFormat(new StringReader(rawContent));
                if (detectedFormat == null) {
                    return ToolErrors.error("unknown_mapping_format", "Could not auto-detect mapping format; specify format explicitly.");
                }
            }
            MappingReader.read(new StringReader(rawContent), detectedFormat, tree);
        } catch (Exception ex) {
            return ToolErrors.error("mapping_parse_failed", "Failed to parse mappings: " + ToolErrors.safeExceptionMessage(ex));
        }

        if (tree.getDstNamespaces().isEmpty()) {
            return ToolErrors.error("mapping_empty", "Parsed mapping file has no destination namespace.");
        }

        JadxDecompiler decompiler = session.requireDecompiler();
        Map<String, JavaClass> byInternalRaw = new HashMap<>();
        for (JavaClass cls : decompiler.getClassesWithInners()) {
            ClassNode clsNode = cls.getClassNode();
            byInternalRaw.put(clsNode.getRawName().replace('.', '/'), cls);
            byInternalRaw.putIfAbsent(clsNode.getClassInfo().makeRawFullName().replace('.', '/'), cls);
        }

        boolean inverted = resolveInvert(tree, byInternalRaw, detectedFormat, direction);

        List<ICodeRename> collected = new ArrayList<>();
        int matchedClasses = 0;
        int matchedFields = 0;
        int matchedMethods = 0;
        int unmatchedClasses = 0;

        for (MappingTree.ClassMapping clsMap : tree.getClasses()) {
            ToolCancellation.checkCancelled();
            String srcCls = clsMap.getSrcName();
            String dstCls = clsMap.getDstName(0);
            String lookupInternal = inverted ? dstCls : srcCls;
            String targetInternal = inverted ? srcCls : dstCls;
            if (lookupInternal == null || lookupInternal.isBlank()) {
                continue;
            }

            JavaClass targetCls = byInternalRaw.get(lookupInternal);
            if (targetCls == null) {
                unmatchedClasses++;
                continue;
            }
            ClassNode clsNode = targetCls.getClassNode();
            String rawDeclClass = targetCls.getRawName();

            if (targetInternal != null && !targetInternal.isBlank() && !targetInternal.equals(lookupInternal)) {
                String newClassTarget = formatClassRenameTarget(clsNode, targetInternal);
                if (newClassTarget != null && !newClassTarget.isBlank()) {
                    collected.add(new JadxCodeRename(JadxNodeRef.forCls(targetCls), newClassTarget));
                    matchedClasses++;
                }
            }

            for (MappingTree.FieldMapping fldMap : clsMap.getFields()) {
                String lookupFld = inverted ? fldMap.getDstName(0) : fldMap.getSrcName();
                String targetFld = inverted ? fldMap.getSrcName() : fldMap.getDstName(0);
                String lookupDesc = inverted ? fldMap.getDstDesc(0) : fldMap.getSrcDesc();
                if (lookupFld == null || targetFld == null || targetFld.isBlank() || targetFld.equals(lookupFld)) {
                    continue;
                }
                FieldNode matchedField = matchField(clsNode, lookupFld, lookupDesc);
                if (matchedField != null) {
                    JadxNodeRef fldRef = new JadxNodeRef(
                            IJavaNodeRef.RefType.FIELD,
                            rawDeclClass,
                            matchedField.getFieldInfo().getShortId()
                    );
                    collected.add(new JadxCodeRename(fldRef, targetFld));
                    matchedFields++;
                }
            }

            for (MappingTree.MethodMapping mthMap : clsMap.getMethods()) {
                String lookupMth = inverted ? mthMap.getDstName(0) : mthMap.getSrcName();
                String targetMth = inverted ? mthMap.getSrcName() : mthMap.getDstName(0);
                String lookupDesc = inverted ? mthMap.getDstDesc(0) : mthMap.getSrcDesc();
                if (lookupMth == null || targetMth == null || targetMth.isBlank()
                        || targetMth.equals(lookupMth)
                        || lookupMth.startsWith("<")) {
                    continue;
                }
                MethodNode matchedMethod = matchMethod(clsNode, lookupMth, lookupDesc);
                if (matchedMethod != null) {
                    JadxNodeRef mthRef = new JadxNodeRef(
                            IJavaNodeRef.RefType.METHOD,
                            rawDeclClass,
                            matchedMethod.getMethodInfo().getShortId()
                    );
                    collected.add(new JadxCodeRename(mthRef, targetMth));
                    matchedMethods++;
                }
            }
        }

        int appliedCount = 0;
        if (!dryRun && !collected.isEmpty()) {
            appliedCount = session.mergeRenames(collected);
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("detected_format", detectedFormat.name.toLowerCase(Locale.ROOT).replace(' ', '_'));
        structured.addProperty("direction_requested", direction);
        structured.addProperty("effective_inverted", inverted);
        structured.addProperty("dry_run", dryRun);
        structured.addProperty("matched_classes", matchedClasses);
        structured.addProperty("matched_methods", matchedMethods);
        structured.addProperty("matched_fields", matchedFields);
        structured.addProperty("unmatched_classes", unmatchedClasses);
        structured.addProperty("candidate_renames", collected.size());
        structured.addProperty("applied_renames", dryRun ? 0 : appliedCount);
        structured.addProperty("applied", !dryRun && appliedCount > 0);

        String summary = dryRun
                ? String.format("Dry-run matched %d class, %d method, and %d field renames (inverted=%s).",
                        matchedClasses, matchedMethods, matchedFields, inverted)
                : String.format("Applied %d rename change(s) (%d classes, %d methods, %d fields; inverted=%s).",
                        appliedCount, matchedClasses, matchedMethods, matchedFields, inverted);
        return McpTool.successResult(summary, structured);
    }

    private static boolean resolveInvert(MemoryMappingTree tree,
                                         Map<String, JavaClass> byInternalRaw,
                                         MappingFormat format,
                                         String direction) {
        if ("invert".equals(direction)) {
            return true;
        }
        if ("direct".equals(direction)) {
            return false;
        }
        int srcHits = 0;
        int dstHits = 0;
        for (MappingTree.ClassMapping cls : tree.getClasses()) {
            if (cls.getSrcName() != null && byInternalRaw.containsKey(cls.getSrcName())) {
                srcHits++;
            }
            String dst = cls.getDstName(0);
            if (dst != null && byInternalRaw.containsKey(dst)) {
                dstHits++;
            }
        }
        if (dstHits > srcHits) {
            return true;
        }
        if (srcHits > dstHits) {
            return false;
        }
        return format == MappingFormat.PROGUARD_FILE;
    }

    private static String formatClassRenameTarget(ClassNode targetCls, String targetInternalName) {
        String dotted = targetInternalName.replace('/', '.');
        if (targetCls.isInner()) {
            int lastDollar = dotted.lastIndexOf('$');
            if (lastDollar >= 0 && lastDollar + 1 < dotted.length()) {
                return dotted.substring(lastDollar + 1);
            }
            int lastDot = dotted.lastIndexOf('.');
            return lastDot >= 0 ? dotted.substring(lastDot + 1) : dotted;
        }
        return dotted;
    }

    private static FieldNode matchField(ClassNode clsNode, String rawName, String descriptor) {
        if (descriptor != null && !descriptor.isBlank()) {
            String shortId = rawName + ":" + descriptor;
            FieldNode exact = clsNode.searchFieldByShortId(shortId);
            if (exact != null) {
                return exact;
            }
        }
        FieldNode fallback = null;
        for (FieldNode fld : clsNode.getFields()) {
            if (rawName.equals(fld.getFieldInfo().getName())) {
                if (fallback != null) {
                    return null;
                }
                fallback = fld;
            }
        }
        return fallback;
    }

    private static MethodNode matchMethod(ClassNode clsNode, String rawName, String descriptor) {
        if (descriptor != null && !descriptor.isBlank()) {
            String shortId = rawName + descriptor;
            MethodNode exact = clsNode.searchMethodByShortId(shortId);
            if (exact != null) {
                return exact;
            }
        }
        MethodNode fallback = null;
        for (MethodNode mth : clsNode.getMethods()) {
            if (rawName.equals(mth.getMethodInfo().getName())) {
                if (fallback != null) {
                    return null;
                }
                fallback = mth;
            }
        }
        return fallback;
    }

    private static Map<String, MappingFormat> buildFormatMap() {
        Map<String, MappingFormat> map = new LinkedHashMap<>();
        map.put("auto", null);
        map.put("proguard", MappingFormat.PROGUARD_FILE);
        map.put("tiny_2", MappingFormat.TINY_2_FILE);
        map.put("tiny2", MappingFormat.TINY_2_FILE);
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
