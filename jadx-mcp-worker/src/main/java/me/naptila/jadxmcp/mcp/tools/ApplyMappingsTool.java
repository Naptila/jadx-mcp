package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.data.ICodeRename;
import jadx.api.data.IJavaNodeRef;
import jadx.api.data.impl.JadxCodeRename;
import jadx.api.data.impl.JadxNodeRef;
import jadx.core.dex.attributes.AType;
import jadx.core.dex.attributes.nodes.MethodOverrideAttr;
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
import java.util.LinkedHashSet;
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
            "propagate_overrides",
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
        props.put("propagate_overrides", JsonSchemas.bool(true, "Propagate mapped method renames across their @Override dispatch hierarchy so sibling overrides stay consistent."));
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
        boolean propagateOverrides = ToolArguments.bool(arguments, "propagate_overrides", true);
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
            } else {
                String headerError = validateExplicitFormatHeader(rawContent, detectedFormat);
                if (headerError != null) {
                    return ToolErrors.error("mapping_parse_failed", headerError);
                }
            }
            MappingReader.read(new StringReader(rawContent), detectedFormat, tree);
        } catch (Exception ex) {
            return ToolErrors.error("mapping_parse_failed", "Failed to parse mappings: " + ToolErrors.safeExceptionMessage(ex));
        }

        if (tree.getDstNamespaces().isEmpty()) {
            return ToolErrors.error("mapping_empty", "Parsed mapping file has no destination namespace.");
        }
        if (!hasAnyMappedDestination(tree)) {
            return ToolErrors.error(
                    "mapping_parse_failed",
                    "Parsed mapping contains zero valid destination symbol mappings; verify format and syntax."
            );
        }

        JadxDecompiler decompiler = session.requireDecompiler();
        Map<String, JavaClass> byInternalLookup = new HashMap<>();
        for (JavaClass cls : decompiler.getClassesWithInners()) {
            ClassNode clsNode = cls.getClassNode();
            byInternalLookup.put(clsNode.getRawName().replace('.', '/'), cls);
            byInternalLookup.putIfAbsent(clsNode.getClassInfo().makeRawFullName().replace('.', '/'), cls);
        }
        for (JavaClass cls : decompiler.getClassesWithInners()) {
            ClassNode clsNode = cls.getClassNode();
            byInternalLookup.putIfAbsent(cls.getFullName().replace('.', '/'), cls);
            byInternalLookup.putIfAbsent(clsNode.getClassInfo().makeAliasRawFullName().replace('.', '/'), cls);
        }

        boolean inverted = resolveInvert(tree, byInternalLookup, detectedFormat, direction);

        List<ICodeRename> collected = new ArrayList<>();
        Set<IJavaNodeRef> staleOverrideRemovals = new LinkedHashSet<>();
        record ExpectedMethodAlias(MethodNode node, String expectedAlias) {}
        record ExpectedFieldAlias(FieldNode node, String expectedAlias) {}
        record ExpectedClassAlias(ClassNode node, String expectedAlias) {}
        List<ExpectedClassAlias> expectedClasses = new ArrayList<>();
        List<ExpectedMethodAlias> expectedMethods = new ArrayList<>();
        List<ExpectedFieldAlias> expectedFields = new ArrayList<>();
        List<String> unmatchedSamples = new ArrayList<>();
        int matchedClasses = 0;
        int matchedFields = 0;
        int matchedMethods = 0;
        int propagatedOverrideMethods = 0;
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

            JavaClass targetCls = byInternalLookup.get(lookupInternal);
            if (targetCls == null) {
                unmatchedClasses++;
                if (unmatchedSamples.size() < 15) {
                    unmatchedSamples.add(lookupInternal);
                }
                continue;
            }
            ClassNode clsNode = targetCls.getClassNode();
            String rawDeclClass = targetCls.getRawName();

            if (targetInternal != null && !targetInternal.isBlank() && !targetInternal.equals(lookupInternal)) {
                String newClassTarget = formatClassRenameTarget(clsNode, targetInternal);
                if (newClassTarget != null && !newClassTarget.isBlank()) {
                    collected.add(new JadxCodeRename(JadxNodeRef.forCls(targetCls), newClassTarget));
                    expectedClasses.add(new ExpectedClassAlias(clsNode, newClassTarget));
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
                    expectedFields.add(new ExpectedFieldAlias(matchedField, targetFld));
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
                    expectedMethods.add(new ExpectedMethodAlias(matchedMethod, targetMth));
                    matchedMethods++;

                    MethodOverrideAttr ovAttr = matchedMethod.get(AType.METHOD_OVERRIDE);
                    if (ovAttr != null) {
                        for (MethodNode related : ovAttr.getRelatedMthNodes()) {
                            if (related.equals(matchedMethod)) {
                                continue;
                            }
                            JadxNodeRef relRef = new JadxNodeRef(
                                    IJavaNodeRef.RefType.METHOD,
                                    related.getParentClass().getRawName(),
                                    related.getMethodInfo().getShortId()
                            );
                            if (propagateOverrides) {
                                collected.add(new JadxCodeRename(relRef, targetMth));
                                propagatedOverrideMethods++;
                            } else {
                                // Purge stale override entries in codeData so UserRenames HashMap iteration cannot overwrite targetMth.
                                staleOverrideRemovals.add(relRef);
                            }
                        }
                    }
                }
            }
        }

        int appliedCount = 0;
        int verifiedCount = 0;
        if (!dryRun && !collected.isEmpty()) {
            appliedCount = session.mergeRenames(collected, staleOverrideRemovals);
            for (ExpectedClassAlias ec : expectedClasses) {
                String fullOrShort = ec.node().isInner() ? ec.node().getAlias() : ec.node().getFullName();
                if (ec.expectedAlias().equals(fullOrShort) || ec.expectedAlias().equals(ec.node().getAlias())) {
                    verifiedCount++;
                }
            }
            for (ExpectedFieldAlias ef : expectedFields) {
                if (ef.expectedAlias().equals(ef.node().getAlias())) {
                    verifiedCount++;
                }
            }
            for (ExpectedMethodAlias em : expectedMethods) {
                if (em.expectedAlias().equals(em.node().getAlias())) {
                    verifiedCount++;
                }
            }
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("detected_format", detectedFormat.name.toLowerCase(Locale.ROOT).replace(' ', '_'));
        structured.addProperty("direction_requested", direction);
        structured.addProperty("effective_inverted", inverted);
        structured.addProperty("propagate_overrides", propagateOverrides);
        structured.addProperty("dry_run", dryRun);
        structured.addProperty("matched_classes", matchedClasses);
        structured.addProperty("matched_methods", matchedMethods);
        structured.addProperty("propagated_override_methods", propagatedOverrideMethods);
        structured.addProperty("matched_fields", matchedFields);
        structured.addProperty("unmatched_classes", unmatchedClasses);
        if (!unmatchedSamples.isEmpty()) {
            JsonArray samplesArr = new JsonArray();
            for (String sample : unmatchedSamples) {
                samplesArr.add(sample);
            }
            structured.add("unmatched_class_samples", samplesArr);
        }
        structured.addProperty("candidate_renames", collected.size());
        structured.addProperty("applied_renames", dryRun ? 0 : appliedCount);
        structured.addProperty("verified_direct_targets", dryRun ? 0 : verifiedCount);
        structured.addProperty("applied", !dryRun && (appliedCount > 0 || verifiedCount > 0));

        String summary = dryRun
                ? String.format("Dry-run matched %d class, %d method (+%d override), and %d field renames (inverted=%s).",
                        matchedClasses, matchedMethods, propagatedOverrideMethods, matchedFields, inverted)
                : String.format("Applied %d rename change(s) (%d classes, %d methods [+%d override], %d fields; inverted=%s).",
                        appliedCount, matchedClasses, matchedMethods, propagatedOverrideMethods, matchedFields, inverted);
        return McpTool.successResult(summary, structured);
    }

    private static String validateExplicitFormatHeader(String rawContent, MappingFormat format) {
        String firstLine = null;
        for (String line : rawContent.split("\r?\n")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                firstLine = trimmed;
                break;
            }
        }
        if (firstLine == null) {
            return "Mapping input is empty.";
        }
        if (format == MappingFormat.TSRG_2_FILE && !firstLine.startsWith("tsrg2 ")) {
            return "Invalid TSRG v2 header: expected first line to start with 'tsrg2 <srcNs> <dstNs...>'.";
        }
        if (format == MappingFormat.TINY_2_FILE && !firstLine.startsWith("tiny\t2\t")) {
            return "Invalid Tiny v2 header: expected first line to start with 'tiny\\t2\\t'.";
        }
        if (format == MappingFormat.TINY_FILE && !firstLine.startsWith("v1\t")) {
            return "Invalid Tiny v1 header: expected first line to start with 'v1\\t'.";
        }
        return null;
    }

    private static boolean hasAnyMappedDestination(MemoryMappingTree tree) {
        boolean foundValid = false;
        for (MappingTree.ClassMapping cls : tree.getClasses()) {
            String src = cls.getSrcName();
            String dst = cls.getDstName(0);
            if (!isValidInternalSymbol(src, true) || (dst != null && !dst.isBlank() && !isValidInternalSymbol(dst, true))) {
                return false;
            }
            if (dst != null && !dst.isBlank()) {
                foundValid = true;
            }
            for (MappingTree.FieldMapping fld : cls.getFields()) {
                String fSrc = fld.getSrcName();
                String fDst = fld.getDstName(0);
                if (!isValidInternalSymbol(fSrc, false) || (fDst != null && !fDst.isBlank() && !isValidInternalSymbol(fDst, false))) {
                    return false;
                }
                if (fDst != null && !fDst.isBlank()) {
                    foundValid = true;
                }
            }
            for (MappingTree.MethodMapping mth : cls.getMethods()) {
                String mSrc = mth.getSrcName();
                String mDst = mth.getDstName(0);
                if (!isValidMethodSymbol(mSrc) || (mDst != null && !mDst.isBlank() && !isValidMethodSymbol(mDst))) {
                    return false;
                }
                if (mDst != null && !mDst.isBlank()) {
                    foundValid = true;
                }
            }
        }
        return foundValid;
    }

    private static boolean isValidInternalSymbol(String name, boolean allowSlash) {
        if (name == null || name.isBlank()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isWhitespace(c) || c == '(' || c == ')' || c == ';' || c == '[') {
                return false;
            }
            if (!allowSlash && (c == '/' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidMethodSymbol(String name) {
        if ("<init>".equals(name) || "<clinit>".equals(name)) {
            return true;
        }
        return isValidInternalSymbol(name, false);
    }

    private static boolean resolveInvert(MemoryMappingTree tree,
                                         Map<String, JavaClass> byInternalLookup,
                                         MappingFormat format,
                                         String direction) {
        if ("invert".equals(direction)) {
            return true;
        }
        if ("direct".equals(direction)) {
            return false;
        }
        int distinctSrcHits = 0;
        int distinctDstHits = 0;
        int srcMemberHits = 0;
        int dstMemberHits = 0;
        for (MappingTree.ClassMapping cls : tree.getClasses()) {
            String src = cls.getSrcName();
            String dst = cls.getDstName(0);
            boolean sameCls = src != null && src.equals(dst);
            JavaClass srcMatch = src != null ? byInternalLookup.get(src) : null;
            JavaClass dstMatch = dst != null ? byInternalLookup.get(dst) : null;
            if (!sameCls) {
                if (srcMatch != null) {
                    distinctSrcHits++;
                }
                if (dstMatch != null) {
                    distinctDstHits++;
                }
            }
            JavaClass host = dstMatch != null ? dstMatch : srcMatch;
            if (host != null) {
                ClassNode cn = host.getClassNode();
                for (MappingTree.FieldMapping fld : cls.getFields()) {
                    String fSrc = fld.getSrcName();
                    String fDst = fld.getDstName(0);
                    if (fSrc != null && fDst != null && !fSrc.equals(fDst)) {
                        if (matchField(cn, fSrc, fld.getSrcDesc()) != null) {
                            srcMemberHits++;
                        }
                        if (matchField(cn, fDst, fld.getDstDesc(0)) != null) {
                            dstMemberHits++;
                        }
                    }
                }
                for (MappingTree.MethodMapping mth : cls.getMethods()) {
                    String mSrc = mth.getSrcName();
                    String mDst = mth.getDstName(0);
                    if (mSrc != null && mDst != null && !mSrc.equals(mDst)) {
                        if (matchMethod(cn, mSrc, mth.getSrcDesc()) != null) {
                            srcMemberHits++;
                        }
                        if (matchMethod(cn, mDst, mth.getDstDesc(0)) != null) {
                            dstMemberHits++;
                        }
                    }
                }
            }
        }
        if (distinctDstHits > distinctSrcHits) {
            return true;
        }
        if (distinctSrcHits > distinctDstHits) {
            return false;
        }
        if (dstMemberHits > srcMemberHits) {
            return true;
        }
        if (srcMemberHits > dstMemberHits) {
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

    private static FieldNode matchField(ClassNode clsNode, String lookupName, String descriptor) {
        if (descriptor != null && !descriptor.isBlank()) {
            String shortId = lookupName + ":" + descriptor;
            FieldNode exact = clsNode.searchFieldByShortId(shortId);
            if (exact != null) {
                return exact;
            }
            for (FieldNode fld : clsNode.getFields()) {
                String rawShort = fld.getFieldInfo().getShortId();
                int colon = rawShort.indexOf(':');
                String fldDesc = colon >= 0 ? rawShort.substring(colon + 1) : "";
                if (descriptor.equals(fldDesc) && lookupName.equals(fld.getAlias())) {
                    return fld;
                }
            }
        }
        FieldNode rawFallback = null;
        int rawMatches = 0;
        for (FieldNode fld : clsNode.getFields()) {
            if (lookupName.equals(fld.getFieldInfo().getName())) {
                rawFallback = fld;
                rawMatches++;
            }
        }
        if (rawMatches == 1) {
            return rawFallback;
        }
        if (rawMatches > 1) {
            return null;
        }
        FieldNode aliasFallback = null;
        int aliasMatches = 0;
        for (FieldNode fld : clsNode.getFields()) {
            if (lookupName.equals(fld.getAlias())) {
                aliasFallback = fld;
                aliasMatches++;
            }
        }
        return aliasMatches == 1 ? aliasFallback : null;
    }

    private static MethodNode matchMethod(ClassNode clsNode, String lookupName, String descriptor) {
        if (descriptor != null && !descriptor.isBlank()) {
            String shortId = lookupName + descriptor;
            MethodNode exact = clsNode.searchMethodByShortId(shortId);
            if (exact != null) {
                return exact;
            }
            for (MethodNode mth : clsNode.getMethods()) {
                String rawShort = mth.getMethodInfo().getShortId();
                int paren = rawShort.indexOf('(');
                String mthDesc = paren >= 0 ? rawShort.substring(paren) : "";
                if (descriptor.equals(mthDesc) && lookupName.equals(mth.getAlias())) {
                    return mth;
                }
            }
        }
        MethodNode rawFallback = null;
        int rawMatches = 0;
        for (MethodNode mth : clsNode.getMethods()) {
            if (lookupName.equals(mth.getMethodInfo().getName())) {
                rawFallback = mth;
                rawMatches++;
            }
        }
        if (rawMatches == 1) {
            return rawFallback;
        }
        if (rawMatches > 1) {
            return null;
        }
        MethodNode aliasFallback = null;
        int aliasMatches = 0;
        for (MethodNode mth : clsNode.getMethods()) {
            if (lookupName.equals(mth.getAlias())) {
                aliasFallback = mth;
                aliasMatches++;
            }
        }
        return aliasMatches == 1 ? aliasFallback : null;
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
