package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.ResourceFile;
import jadx.api.ResourceType;
import jadx.api.ResourcesLoader;
import jadx.api.plugins.input.data.annotations.EncodedValue;
import jadx.api.plugins.input.data.attributes.JadxAttrType;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.FieldNode;
import jadx.core.dex.nodes.RootNode;
import jadx.core.utils.android.AndroidResourcesMap;
import jadx.core.xmlgen.IResTableParser;
import jadx.core.xmlgen.ResTableBinaryParser;
import jadx.core.xmlgen.ResourceStorage;
import jadx.core.xmlgen.entry.ProtoValue;
import jadx.core.xmlgen.entry.RawNamedValue;
import jadx.core.xmlgen.entry.RawValue;
import jadx.core.xmlgen.entry.ResourceEntry;
import jadx.core.xmlgen.entry.ValuesParser;
import jadx.zip.IZipEntry;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves Android resource IDs (hex, signed/unsigned decimal, negative XOR-decoded ints, or {@code A ^ B} expressions)
 * and resource names ({@code @type/name}, {@code type/name}, {@code R.type.name}, {@code name}) across all
 * {@code resources.arsc} / {@code resources.pb} configurations, {@code R} constant classes, and {@code android.R}.
 */
public final class ResolveResourceTool implements McpTool {
    private static final long MIN_RES_ID_ARG = -4_294_967_295L;
    private static final long MAX_RES_ID_ARG = 4_294_967_295L;
    private static final int MAX_BAG_ITEMS = 32;
    private static final int MAX_REF_HOPS = 4;

    // AOSP Res_value dataType constants from ResourceTypes.h / ParserConstants.
    private static final int RES_TYPE_NULL = 0x00;
    private static final int RES_TYPE_REFERENCE = 0x01;
    private static final int RES_TYPE_ATTRIBUTE = 0x02;
    private static final int RES_TYPE_STRING = 0x03;
    private static final int RES_TYPE_FLOAT = 0x04;
    private static final int RES_TYPE_DIMENSION = 0x05;
    private static final int RES_TYPE_FRACTION = 0x06;
    private static final int RES_TYPE_DYNAMIC_REFERENCE = 0x07;
    private static final int RES_TYPE_DYNAMIC_ATTRIBUTE = 0x08;
    private static final int RES_TYPE_INT_DEC = 0x10;
    private static final int RES_TYPE_INT_HEX = 0x11;
    private static final int RES_TYPE_INT_BOOLEAN = 0x12;
    private static final int RES_TYPE_INT_COLOR_ARGB8 = 0x1c;
    private static final int RES_TYPE_INT_COLOR_RGB8 = 0x1d;
    private static final int RES_TYPE_INT_COLOR_ARGB4 = 0x1e;
    private static final int RES_TYPE_INT_COLOR_RGB4 = 0x1f;

    private static final Set<String> FILE_BASED_RES_TYPES = Set.of(
            "anim", "animator", "font", "id", "interpolator", "layout",
            "menu", "mipmap", "navigation", "raw", "transition", "xml"
    );
    private static final Pattern XOR_EXPR_PATTERN = Pattern.compile(
            "^\\s*([+\\-~]?\\s*(?:0[xX][0-9a-fA-F_]+|\\d[\\d_]*)[lL]?)\\s*\\^\\s*([+\\-~]?\\s*(?:0[xX][0-9a-fA-F_]+|\\d[\\d_]*)[lL]?)\\s*$"
    );
    private static final Pattern NOT_EXPR_PATTERN = Pattern.compile(
            "^\\s*~\\s*([+\\-]?\\s*(?:0[xX][0-9a-fA-F_]+|\\d[\\d_]*)[lL]?)\\s*$"
    );

    private static final Set<String> ALLOWED_ARGS = Set.of(
            "query",
            "res_id",
            "type",
            "config_filter",
            "exact",
            "offset",
            "limit",
            "max_configs"
    );

    private final JadxSessionContext session;

    public ResolveResourceTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "resolve_resource";
    }

    @Override
    public String description() {
        return "Resolve Android resource IDs (0x7f..., signed/negative XOR-decoded ints, or 'A ^ B' expressions) and names (@type/name, type/name, R.type.name, or name) to multi-configuration values and APK file links.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("query", JsonSchemas.string(
                "Resource lookup query: hex ID ('0x7f0c001d', '-0x7f0c001d'), decimal ID ('2131492893', '-2163474403'), "
                        + "constant XOR/NOT expression ('-1472910851 ^ -892419392', '~-2131492894'), '@type/name', 'type/name', 'R.type.name', or bare resource name."
        ));
        props.put("res_id", JsonSchemas.optionalLong(
                MIN_RES_ID_ARG,
                MAX_RES_ID_ARG,
                "Numeric Android resource ID (accepts positive 32-bit int, unsigned 32-bit int, or negative signed/XOR-decoded int)."
        ));
        props.put("type", JsonSchemas.string("Optional resource type filter (e.g. 'string', 'layout', 'drawable', 'id', 'style', 'color', 'xml')."));
        props.put("config_filter", JsonSchemas.string("Optional case-insensitive substring filter on configuration qualifier (e.g. 'default', 'zh', 'night', 'xhdpi')."));
        props.put("exact", JsonSchemas.bool(true, "Require exact resource name match when resolving by name (set false for substring search)."));
        props.put("offset", JsonSchemas.integer(0, 100_000, 0, "Zero-based pagination offset across matching resource IDs."));
        props.put("limit", JsonSchemas.integer(1, 200, 25, "Maximum matching resource IDs to return."));
        props.put("max_configs", JsonSchemas.integer(1, 100, 20, "Maximum configuration variants returned per matched resource ID."));
        return JsonSchemas.object(props, List.of());
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String rawQuery = ToolArguments.optionalString(arguments, "query");
        Long resIdArg = ToolArguments.optionalLong(arguments, "res_id", MIN_RES_ID_ARG, MAX_RES_ID_ARG);
        String typeFilterArg = ToolArguments.optionalString(arguments, "type");
        String configFilterArg = ToolArguments.optionalString(arguments, "config_filter");
        boolean exact = ToolArguments.bool(arguments, "exact", true);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, 100_000);
        int limit = ToolArguments.integer(arguments, "limit", 25, 1, 200);
        int maxConfigs = ToolArguments.integer(arguments, "max_configs", 20, 1, 100);

        if (rawQuery == null && resIdArg == null && typeFilterArg == null) {
            throw new IllegalArgumentException("at least one of query, res_id, or type is required");
        }

        JadxDecompiler decompiler = session.requireDecompiler();
        WorkspaceResourceIndex index = session.getOrBuildResourceIndex(() -> buildIndex(session, decompiler));
        if (!index.androidWorkspace()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "resource_table_not_found");
            err.addProperty("android_resources_available", false);
            err.addProperty("arsc_count", 0);
            err.addProperty(
                    "message",
                    "No Android resources.arsc/resources.pb table, AndroidManifest.xml, or R resource constants were found in this workspace (non-Android JAR/class input)."
            );
            return McpTool.errorResult(err.get("message").getAsString(), err);
        }

        Map<Integer, LiveRField> liveRFields = collectLiveRFields(decompiler.getRoot());
        String normalizedTypeFilter = typeFilterArg != null ? normalizeTypeToken(typeFilterArg) : null;
        String normalizedConfigFilter = configFilterArg != null ? configFilterArg.trim().toLowerCase(Locale.ROOT) : null;

        NumericQuery numericQuery = null;
        NameQuery nameQuery = null;
        if (resIdArg != null) {
            numericQuery = interpretNumericId(resIdArg, String.valueOf(resIdArg), "direct", index, liveRFields);
        } else if (rawQuery != null) {
            ParsedNumeric parsed = tryParseNumericExpression(rawQuery);
            if (parsed != null) {
                numericQuery = interpretNumericId(parsed.value(), rawQuery.trim(), parsed.exprKind(), index, liveRFields);
            } else {
                nameQuery = parseNameQuery(rawQuery);
            }
        } else {
            // Browse all resources matching typeFilterArg (and optional configFilterArg).
            nameQuery = new NameQuery(false, normalizedTypeFilter, "");
            exact = false;
        }

        List<MatchedResource> matched = new ArrayList<>();
        if (numericQuery != null) {
            int candidateId = numericQuery.resolvedId();
            MatchedResource hit = lookupById(candidateId, index, liveRFields);
            if (hit != null && matchesTypeAndConfig(hit, normalizedTypeFilter, normalizedConfigFilter)) {
                matched.add(hit);
            }
        } else if (nameQuery != null) {
            String effectiveType = normalizedTypeFilter != null ? normalizedTypeFilter : nameQuery.type();
            collectNameMatches(nameQuery, effectiveType, normalizedConfigFilter, exact, index, liveRFields, matched);
        }

        int totalMatching = matched.size();
        int end = Math.min(totalMatching, offset + limit);
        List<MatchedResource> page = offset < totalMatching ? matched.subList(offset, end) : List.of();
        boolean hasMore = end < totalMatching;

        JsonArray matchesArr = new JsonArray();
        for (MatchedResource item : page) {
            ToolCancellation.checkCancelled();
            matchesArr.add(serializeMatch(item, normalizedConfigFilter, maxConfigs, index, liveRFields));
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("android_resources_available", index.hasArscTables() || !liveRFields.isEmpty() || !index.jadxResourceNames().isEmpty());
        structured.addProperty("arsc_table_count", index.arscTableCount());
        if (index.appPackage() != null && !index.appPackage().isBlank()) {
            structured.addProperty("app_package", index.appPackage());
        } else {
            structured.add("app_package", JsonNull.INSTANCE);
        }
        structured.addProperty("lookup_mode", numericQuery != null ? "id" : "name");
        if (rawQuery != null) {
            structured.addProperty("query", rawQuery);
        } else {
            structured.add("query", JsonNull.INSTANCE);
        }
        if (numericQuery != null) {
            structured.addProperty("input_id_raw", numericQuery.rawInputText());
            structured.addProperty("id_interpretation", numericQuery.interpretation());
            structured.addProperty("queried_res_id_hex", String.format("0x%08x", numericQuery.resolvedId()));
            structured.addProperty("queried_res_id_dec", numericQuery.resolvedId());
            structured.addProperty("queried_res_id_uint", Integer.toUnsignedLong(numericQuery.resolvedId()));
        }
        structured.addProperty("total_matching", totalMatching);
        structured.addProperty("offset", offset);
        structured.addProperty("limit", limit);
        structured.addProperty("returned_count", page.size());
        structured.addProperty("has_more", hasMore);
        structured.addProperty("truncated", hasMore);
        if (hasMore) {
            structured.addProperty("next_offset", end);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        structured.add("matches", matchesArr);

        if (page.isEmpty()) {
            String targetDesc = numericQuery != null
                    ? String.format("%s (%s)", String.format("0x%08x", numericQuery.resolvedId()), numericQuery.rawInputText())
                    : rawQuery;
            return McpTool.successResult(
                    "No matching Android resource found for " + targetDesc + ".",
                    structured
            );
        }
        if (page.size() == 1 && totalMatching == 1) {
            JsonObject single = matchesArr.get(0).getAsJsonObject();
            String defVal = single.has("default_value") && !single.get("default_value").isJsonNull()
                    ? single.get("default_value").getAsString()
                    : null;
            String valSuffix = defVal != null
                    ? " -> " + (defVal.length() > 96 ? defVal.substring(0, 96) + "..." : defVal)
                    : "";
            return McpTool.successResult(
                    String.format(
                            "Resolved %s (%s, %d config(s))%s.",
                            single.get("full_name").getAsString(),
                            single.get("res_id_hex").getAsString(),
                            single.get("config_count").getAsInt(),
                            valSuffix
                    ),
                    structured
            );
        }
        return McpTool.successResult(
                String.format("Resolved %d of %d matching Android resources.", page.size(), totalMatching),
                structured
        );
    }

    private static WorkspaceResourceIndex buildIndex(JadxSessionContext session, JadxDecompiler decompiler) {
        RootNode root = decompiler.getRoot();
        List<ResourceFile> resources = decompiler.getResources();
        boolean hasManifest = ResourceSupport.findManifestFile(decompiler) != null;

        Map<String, FileLinkInfo> filesByOriginalPath = new HashMap<>();
        Map<String, FileLinkInfo> filesByDeobfPath = new HashMap<>();
        List<ResourceFile> arscFiles = new ArrayList<>();

        for (ResourceFile rf : resources) {
            ToolCancellation.checkCancelled();
            if (rf.getType() == ResourceType.ARSC) {
                arscFiles.add(rf);
            }
            String deobf = ResourceSupport.normalizePath(rf.getDeobfName());
            String orig = ResourceSupport.normalizePath(rf.getOriginalName());
            IZipEntry zipEntry = rf.getZipEntry();
            long size = zipEntry != null ? zipEntry.getUncompressedSize() : -1L;
            if (size < 0 && zipEntry != null) {
                size = zipEntry.getCompressedSize();
            }
            FileLinkInfo link = new FileLinkInfo(deobf, orig, rf.getType().name(), size);
            if (!orig.isEmpty()) {
                filesByOriginalPath.putIfAbsent(orig, link);
            }
            if (!deobf.isEmpty()) {
                filesByDeobfPath.putIfAbsent(deobf, link);
            }
        }

        Map<Integer, String> jadxResNames = new HashMap<>(session.androidResourceNames());
        Map<Integer, IndexedArscGroup> byId = new LinkedHashMap<>();
        String appPackage = root.getAppPackage();
        int parsedTables = 0;

        for (ResourceFile arsc : arscFiles) {
            ToolCancellation.checkCancelled();
            try {
                IResTableParser parser = decodeArscSideEffectFree(decompiler, root, arsc);
                if (parser == null || parser.getResStorage() == null) {
                    continue;
                }
                parsedTables++;
                ResourceStorage storage = parser.getResStorage();
                if ((appPackage == null || appPackage.isBlank())
                        && storage.getAppPackage() != null
                        && !storage.getAppPackage().isBlank()) {
                    appPackage = storage.getAppPackage();
                }
                Map<Integer, String> tableNames = new HashMap<>(storage.getResourcesNames());
                tableNames.putAll(jadxResNames);
                ValuesParser vp = new ValuesParser(parser.getStrings(), tableNames);
                String sourceTablePath = ResourceSupport.normalizePath(arsc.getOriginalName());

                for (ResourceEntry entry : storage.getResources()) {
                    int id = entry.getId();
                    IndexedArscGroup group = byId.get(id);
                    if (group == null) {
                        group = new IndexedArscGroup(
                                id,
                                entry.getPkgName(),
                                entry.getTypeName(),
                                entry.getKeyName(),
                                new ArrayList<>()
                        );
                        byId.put(id, group);
                    }
                    group.variants().add(new TableVariant(entry, vp, sourceTablePath));
                }
            } catch (Exception ignored) {
                // Keep workspace functional even if one secondary ARSC/overlay table is malformed.
            }
        }

        for (IndexedArscGroup group : byId.values()) {
            group.variants().sort(Comparator
                    .comparing((TableVariant v) -> !v.entry().getConfig().isEmpty())
                    .thenComparing(v -> v.entry().getConfig()));
        }

        boolean androidWorkspace = hasManifest
                || !arscFiles.isEmpty()
                || !jadxResNames.isEmpty()
                || root.getAppResClass() != null;

        return new WorkspaceResourceIndex(
                androidWorkspace,
                parsedTables,
                appPackage,
                Map.copyOf(byId),
                Map.copyOf(jadxResNames),
                Map.copyOf(filesByOriginalPath),
                Map.copyOf(filesByDeobfPath)
        );
    }

    /**
     * Uses {@code new ResTableBinaryParser(root, true)} ({@code useRawResNames = true}) for binary {@code .arsc}
     * tables so inspecting resources never renames {@code R} fields or adds {@code DONT_RENAME} flags to {@link RootNode}.
     */
    private static IResTableParser decodeArscSideEffectFree(JadxDecompiler decompiler,
                                                            RootNode root,
                                                            ResourceFile arsc) throws Exception {
        String origLower = arsc.getOriginalName() != null
                ? arsc.getOriginalName().toLowerCase(Locale.ROOT)
                : "";
        if (origLower.endsWith(".pb")) {
            return ResourcesLoader.decodeStream(arsc, (size, is) -> decompiler.getResourcesLoader().decodeTable(arsc, is));
        }
        return ResourcesLoader.decodeStream(arsc, (size, is) -> {
            ResTableBinaryParser parser = new ResTableBinaryParser(root, true);
            parser.setBaseFileName(arsc.getDeobfName());
            parser.decode(is);
            return parser;
        });
    }

    private static Map<Integer, LiveRField> collectLiveRFields(RootNode root) {
        Map<Integer, LiveRField> result = new LinkedHashMap<>();
        ClassNode appRes = root.getAppResClass();
        if (appRes != null) {
            collectRClassFields(appRes, result);
        }
        return result;
    }

    private static void collectRClassFields(ClassNode rClass, Map<Integer, LiveRField> sink) {
        String pkg = rClass.getClassInfo().getPackage();
        for (ClassNode inner : rClass.getInnerClasses()) {
            String shortName = inner.getClassInfo().getShortName();
            String resType = shortName.startsWith("R$") ? shortName.substring(2) : shortName;
            if (resType.isEmpty()) {
                continue;
            }
            for (FieldNode fld : inner.getFields()) {
                if (!fld.getAccessFlags().isStatic()) {
                    continue;
                }
                EncodedValue constVal = fld.get(JadxAttrType.CONSTANT_VALUE);
                if (constVal == null || !(constVal.getValue() instanceof Integer idVal)) {
                    continue;
                }
                sink.putIfAbsent(idVal, new LiveRField(
                        idVal,
                        pkg,
                        resType,
                        fld.getAlias(),
                        fld.getName(),
                        inner.getFullName() + "." + fld.getAlias()
                ));
            }
        }
    }

    private static ParsedNumeric tryParseNumericExpression(String rawQuery) {
        if (rawQuery == null) {
            return null;
        }
        String text = rawQuery.trim();
        if (text.isEmpty()) {
            return null;
        }
        Matcher xorMatcher = XOR_EXPR_PATTERN.matcher(text);
        if (xorMatcher.matches()) {
            Long lhs = parseSingleIntLiteral(xorMatcher.group(1));
            Long rhs = parseSingleIntLiteral(xorMatcher.group(2));
            if (lhs != null && rhs != null) {
                int xor32 = ((int) (lhs & 0xFFFFFFFFL)) ^ ((int) (rhs & 0xFFFFFFFFL));
                return new ParsedNumeric(Integer.toUnsignedLong(xor32), "xor_expression");
            }
        }
        Matcher notMatcher = NOT_EXPR_PATTERN.matcher(text);
        if (notMatcher.matches()) {
            Long operand = parseSingleIntLiteral(notMatcher.group(1));
            if (operand != null) {
                int not32 = ~((int) (operand & 0xFFFFFFFFL));
                return new ParsedNumeric(Integer.toUnsignedLong(not32), "bitwise_not_expression");
            }
        }
        Long single = parseSingleIntLiteral(text);
        if (single != null) {
            String kind = (text.contains("0x") || text.contains("0X")) ? "hex_literal" : "decimal_literal";
            return new ParsedNumeric(single, kind);
        }
        return null;
    }

    private static Long parseSingleIntLiteral(String token) {
        if (token == null) {
            return null;
        }
        String s = token.trim().replace("_", "");
        if (s.endsWith("L") || s.endsWith("l")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        if (s.isEmpty()) {
            return null;
        }
        boolean bitwiseNot = false;
        if (s.startsWith("~")) {
            bitwiseNot = true;
            s = s.substring(1).trim();
        }
        int sign = 1;
        if (s.startsWith("-")) {
            sign = -1;
            s = s.substring(1).trim();
        } else if (s.startsWith("+")) {
            s = s.substring(1).trim();
        }
        if (s.isEmpty()) {
            return null;
        }
        try {
            long magnitude;
            if (s.startsWith("0x") || s.startsWith("0X")) {
                String hex = s.substring(2);
                if (hex.isEmpty() || hex.length() > 16) {
                    return null;
                }
                magnitude = Long.parseUnsignedLong(hex, 16);
            } else {
                for (int i = 0; i < s.length(); i++) {
                    if (!Character.isDigit(s.charAt(i))) {
                        return null;
                    }
                }
                magnitude = Long.parseLong(s, 10);
            }
            if (magnitude > 0xFFFFFFFFL) {
                return null;
            }
            long signedVal = sign < 0 ? -magnitude : magnitude;
            if (bitwiseNot) {
                int inv = ~((int) (signedVal & 0xFFFFFFFFL));
                return Integer.toUnsignedLong(inv);
            }
            return signedVal;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static NumericQuery interpretNumericId(long rawValue,
                                                   String rawText,
                                                   String baseKind,
                                                   WorkspaceResourceIndex index,
                                                   Map<Integer, LiveRField> liveRFields) {
        int low32 = (int) (rawValue & 0xFFFFFFFFL);
        if (rawValue >= 0) {
            String interp = "xor_expression".equals(baseKind) || "bitwise_not_expression".equals(baseKind)
                    ? baseKind
                    : (rawValue > Integer.MAX_VALUE ? "unsigned_u32" : "direct_int32");
            return new NumericQuery(rawText, low32, interp);
        }

        // Negative input:
        // 1) Two's-complement low32 handles signed 32-bit ints for custom packages (0x80..0xff......)
        //    AND (0x7f...... - 2^32) overflow representations (e.g. -2163474403 -> 0x7f0c001d).
        if (hasKnownId(low32, index, liveRFields)) {
            String interp = rawValue >= Integer.MIN_VALUE
                    ? "signed_int32_twos_complement"
                    : "twos_complement_low32";
            return new NumericQuery(rawText, low32, interp);
        }

        // 2) Negated ID (-0x7f......, e.g. -2131492893 -> 0x7f0c001d).
        int negated = (int) ((-rawValue) & 0xFFFFFFFFL);
        if (hasKnownId(negated, index, liveRFields)) {
            return new NumericQuery(rawText, negated, "negated_id");
        }

        // If neither is in the table, prefer whichever candidate carries a standard Android package byte (0x7f or 0x01).
        int lowPkg = (low32 >>> 24) & 0xFF;
        int negPkg = (negated >>> 24) & 0xFF;
        if ((negPkg == 0x7f || negPkg == 0x01) && lowPkg != 0x7f && lowPkg != 0x01) {
            return new NumericQuery(rawText, negated, "negated_id");
        }
        return new NumericQuery(
                rawText,
                low32,
                rawValue >= Integer.MIN_VALUE ? "signed_int32_twos_complement" : "twos_complement_low32"
        );
    }

    private static boolean hasKnownId(int id, WorkspaceResourceIndex index, Map<Integer, LiveRField> liveRFields) {
        return index.byId().containsKey(id)
                || index.jadxResourceNames().containsKey(id)
                || liveRFields.containsKey(id)
                || AndroidResourcesMap.getResName(id) != null;
    }

    private static NameQuery parseNameQuery(String rawQuery) {
        String q = rawQuery.trim();
        boolean androidOnly = false;
        String type = null;
        String name = q;

        if (q.startsWith("@+") || q.startsWith("?+")) {
            q = q.substring(2);
        } else if (q.startsWith("@") || q.startsWith("?")) {
            q = q.substring(1);
        }

        if (q.startsWith("android:")) {
            androidOnly = true;
            q = q.substring("android:".length());
        } else if (q.startsWith("android.R.")) {
            androidOnly = true;
            q = q.substring("android.R.".length());
            int dot = q.indexOf('.');
            if (dot > 0 && dot + 1 < q.length()) {
                type = normalizeTypeToken(q.substring(0, dot));
                name = q.substring(dot + 1);
                return new NameQuery(androidOnly, type, name);
            }
        }

        int rMarker = q.indexOf(".R.");
        if (rMarker >= 0) {
            String afterR = q.substring(rMarker + 3);
            int dot = afterR.indexOf('.');
            if (dot > 0 && dot + 1 < afterR.length()) {
                type = normalizeTypeToken(afterR.substring(0, dot));
                name = afterR.substring(dot + 1);
                return new NameQuery(androidOnly, type, name);
            }
        }
        if (q.startsWith("R.")) {
            String afterR = q.substring(2);
            int dot = afterR.indexOf('.');
            if (dot > 0 && dot + 1 < afterR.length()) {
                type = normalizeTypeToken(afterR.substring(0, dot));
                name = afterR.substring(dot + 1);
                return new NameQuery(androidOnly, type, name);
            }
        }
        int rDollar = q.indexOf("R$");
        if (rDollar >= 0 && (rDollar == 0 || q.charAt(rDollar - 1) == '.')) {
            String afterR = q.substring(rDollar + 2);
            int dot = afterR.indexOf('.');
            if (dot > 0 && dot + 1 < afterR.length()) {
                type = normalizeTypeToken(afterR.substring(0, dot));
                name = afterR.substring(dot + 1);
                return new NameQuery(androidOnly, type, name);
            }
        }

        int slash = q.indexOf('/');
        if (slash > 0 && slash + 1 < q.length()) {
            String prefix = q.substring(0, slash);
            int colon = prefix.indexOf(':');
            if (colon >= 0) {
                if ("android".equalsIgnoreCase(prefix.substring(0, colon))) {
                    androidOnly = true;
                }
                prefix = prefix.substring(colon + 1);
            }
            type = normalizeTypeToken(prefix);
            name = q.substring(slash + 1);
            return new NameQuery(androidOnly, type, name);
        }

        return new NameQuery(androidOnly, null, q);
    }

    private static String normalizeTypeToken(String rawType) {
        String t = rawType.trim();
        if (t.startsWith("@+")) {
            t = t.substring(2);
        } else if (t.startsWith("@") || t.startsWith("?")) {
            t = t.substring(1);
        }
        if (t.startsWith("R.")) {
            t = t.substring(2);
        } else if (t.startsWith("R$")) {
            t = t.substring(2);
        }
        return t.toLowerCase(Locale.ROOT);
    }

    private static MatchedResource lookupById(int id,
                                              WorkspaceResourceIndex index,
                                              Map<Integer, LiveRField> liveRFields) {
        IndexedArscGroup arscGroup = index.byId().get(id);
        LiveRField rField = liveRFields.get(id);
        String jadxTypeAndName = index.jadxResourceNames().get(id);
        String androidFramework = AndroidResourcesMap.getResName(id);

        if (arscGroup == null && rField == null && jadxTypeAndName == null && androidFramework == null) {
            return null;
        }
        return buildMatchedResource(id, arscGroup, rField, jadxTypeAndName, androidFramework, index.appPackage());
    }

    private static void collectNameMatches(NameQuery nameQuery,
                                           String effectiveType,
                                           String configFilterLower,
                                           boolean exact,
                                           WorkspaceResourceIndex index,
                                           Map<Integer, LiveRField> liveRFields,
                                           List<MatchedResource> sink) {
        String targetName = nameQuery.name();
        String targetLower = targetName.toLowerCase(Locale.ROOT);
        Set<Integer> seenIds = new LinkedHashSet<>();

        if (!nameQuery.androidOnly()) {
            for (Map.Entry<Integer, IndexedArscGroup> entry : index.byId().entrySet()) {
                ToolCancellation.checkCancelled();
                int id = entry.getKey();
                IndexedArscGroup group = entry.getValue();
                LiveRField rField = liveRFields.get(id);
                String jadxEntry = index.jadxResourceNames().get(id);
                MatchedResource candidate = buildMatchedResource(id, group, rField, jadxEntry, null, index.appPackage());
                if (!matchesTypeAndConfig(candidate, effectiveType, configFilterLower)) {
                    continue;
                }
                if (matchesName(candidate, targetName, targetLower, exact)) {
                    seenIds.add(id);
                    sink.add(candidate);
                }
            }

            // Include R-class or ConstStorage entries that lack an ARSC entry (e.g. DEX-only workspaces).
            Set<Integer> extraIds = new LinkedHashSet<>(liveRFields.keySet());
            extraIds.addAll(index.jadxResourceNames().keySet());
            for (Integer id : extraIds) {
                if (seenIds.contains(id) || index.byId().containsKey(id)) {
                    continue;
                }
                MatchedResource candidate = buildMatchedResource(
                        id,
                        null,
                        liveRFields.get(id),
                        index.jadxResourceNames().get(id),
                        null,
                        index.appPackage()
                );
                if (!matchesTypeAndConfig(candidate, effectiveType, configFilterLower)) {
                    continue;
                }
                if (matchesName(candidate, targetName, targetLower, exact)) {
                    seenIds.add(id);
                    sink.add(candidate);
                }
            }
        }

        if (nameQuery.androidOnly() || sink.isEmpty()) {
            for (Map.Entry<Integer, String> fw : AndroidResourcesMap.getMap().entrySet()) {
                int id = fw.getKey();
                if (seenIds.contains(id)) {
                    continue;
                }
                MatchedResource candidate = buildMatchedResource(id, null, null, null, fw.getValue(), "android");
                if (!matchesTypeAndConfig(candidate, effectiveType, configFilterLower)) {
                    continue;
                }
                if (matchesName(candidate, targetName, targetLower, exact)) {
                    seenIds.add(id);
                    sink.add(candidate);
                }
            }
        }

        sink.sort(Comparator.comparingInt(m -> m.id()));
    }

    private static boolean matchesName(MatchedResource candidate,
                                       String targetName,
                                       String targetLower,
                                       boolean exact) {
        if (exact) {
            return targetName.equals(candidate.name())
                    || targetName.equals(candidate.rawName())
                    || (candidate.rFieldAlias() != null && targetName.equals(candidate.rFieldAlias()))
                    || targetLower.equals(candidate.name().toLowerCase(Locale.ROOT))
                    || targetLower.equals(candidate.rawName().toLowerCase(Locale.ROOT));
        }
        return candidate.name().toLowerCase(Locale.ROOT).contains(targetLower)
                || candidate.rawName().toLowerCase(Locale.ROOT).contains(targetLower)
                || (candidate.rFieldAlias() != null
                && candidate.rFieldAlias().toLowerCase(Locale.ROOT).contains(targetLower));
    }

    private static boolean matchesTypeAndConfig(MatchedResource candidate,
                                                String typeFilterLower,
                                                String configFilterLower) {
        if (typeFilterLower != null && !typeFilterLower.equals(candidate.type().toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (configFilterLower == null || configFilterLower.isEmpty()) {
            return true;
        }
        if (candidate.arscGroup() == null || candidate.arscGroup().variants().isEmpty()) {
            return "default".contains(configFilterLower);
        }
        for (TableVariant v : candidate.arscGroup().variants()) {
            if (matchesConfigQualifier(v.entry().getConfig(), configFilterLower)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesConfigQualifier(String rawQualifier, String filterLower) {
        String display = displayConfigName(rawQualifier).toLowerCase(Locale.ROOT);
        String raw = rawQualifier != null ? rawQualifier.toLowerCase(Locale.ROOT) : "";
        return display.contains(filterLower) || raw.contains(filterLower);
    }

    private static MatchedResource buildMatchedResource(int id,
                                                        IndexedArscGroup arscGroup,
                                                        LiveRField rField,
                                                        String jadxTypeAndName,
                                                        String androidFrameworkEntry,
                                                        String fallbackAppPkg) {
        int pkgId = (id >>> 24) & 0xFF;
        boolean framework = pkgId == 0x01 || (arscGroup == null && rField == null && jadxTypeAndName == null && androidFrameworkEntry != null);

        String jadxType = null;
        String jadxName = null;
        if (jadxTypeAndName != null) {
            int slash = jadxTypeAndName.indexOf('/');
            if (slash > 0 && slash + 1 < jadxTypeAndName.length()) {
                jadxType = jadxTypeAndName.substring(0, slash);
                jadxName = jadxTypeAndName.substring(slash + 1);
            }
        }

        String fwType = null;
        String fwName = null;
        if (androidFrameworkEntry != null) {
            int slash = androidFrameworkEntry.indexOf('/');
            if (slash > 0 && slash + 1 < androidFrameworkEntry.length()) {
                fwType = androidFrameworkEntry.substring(0, slash);
                fwName = androidFrameworkEntry.substring(slash + 1);
            }
        }

        String type = arscGroup != null ? arscGroup.typeName()
                : (rField != null ? rField.type()
                        : (jadxType != null ? jadxType
                                : (fwType != null ? fwType : "unknown")));

        String rawName = arscGroup != null ? arscGroup.rawKeyName()
                : (rField != null ? rField.rawFieldName()
                        : (jadxName != null ? jadxName
                                : (fwName != null ? fwName : String.format("res_0x%08x", id))));

        String liveName = rField != null ? rField.alias()
                : (jadxName != null ? jadxName : rawName);

        String pkgName;
        if (framework) {
            pkgName = "android";
        } else if (arscGroup != null && arscGroup.pkgName() != null && !arscGroup.pkgName().isBlank()) {
            pkgName = arscGroup.pkgName();
        } else if (rField != null && rField.packageName() != null && !rField.packageName().isBlank()) {
            pkgName = rField.packageName();
        } else {
            pkgName = fallbackAppPkg;
        }

        return new MatchedResource(
                id,
                pkgId,
                pkgName,
                type,
                liveName,
                rawName,
                rField != null ? rField.alias() : null,
                rField != null ? rField.qualifiedField() : null,
                framework,
                arscGroup
        );
    }

    private static JsonObject serializeMatch(MatchedResource item,
                                             String configFilterLower,
                                             int maxConfigs,
                                             WorkspaceResourceIndex index,
                                             Map<Integer, LiveRField> liveRFields) {
        int id = item.id();
        JsonObject obj = new JsonObject();
        obj.addProperty("res_id_hex", String.format("0x%08x", id));
        obj.addProperty("res_id_dec", id);
        obj.addProperty("res_id_uint", Integer.toUnsignedLong(id));
        obj.addProperty("package_id", item.packageId());
        if (item.packageName() != null && !item.packageName().isBlank()) {
            obj.addProperty("package_name", item.packageName());
        } else {
            obj.add("package_name", JsonNull.INSTANCE);
        }
        obj.addProperty("type_id", (id >>> 16) & 0xFF);
        obj.addProperty("entry_id", id & 0xFFFF);
        obj.addProperty("type", item.type());
        obj.addProperty("name", item.name());
        obj.addProperty("raw_name", item.rawName());
        String rPrefix = item.frameworkResource() ? "android.R." : "R.";
        obj.addProperty("full_name", rPrefix + item.type() + "." + item.name());
        obj.addProperty("xml_ref", "@" + (item.frameworkResource() ? "android:" : "") + item.type() + "/" + item.rawName());
        if (item.qualifiedRField() != null) {
            obj.addProperty("r_class_field", item.qualifiedRField());
        }
        obj.addProperty("source", item.arscGroup() != null
                ? "arsc_table"
                : (item.frameworkResource() ? "android_framework_map" : "r_const_field"));

        List<TableVariant> allVariants = item.arscGroup() != null ? item.arscGroup().variants() : List.of();
        List<TableVariant> filteredVariants;
        if (configFilterLower == null || configFilterLower.isEmpty()) {
            filteredVariants = allVariants;
        } else {
            filteredVariants = allVariants.stream()
                    .filter(v -> matchesConfigQualifier(v.entry().getConfig(), configFilterLower))
                    .toList();
        }

        int totalConfigCount = allVariants.size();
        int matchingConfigCount = filteredVariants.size();
        int sliceEnd = Math.min(matchingConfigCount, maxConfigs);

        JsonArray configsArr = new JsonArray();
        String defaultValue = null;
        String firstValue = null;

        for (int i = 0; i < sliceEnd; i++) {
            TableVariant variant = filteredVariants.get(i);
            JsonObject cfgObj = serializeVariant(variant, index, liveRFields);
            configsArr.add(cfgObj);
            if (cfgObj.has("value") && !cfgObj.get("value").isJsonNull()) {
                String vStr = cfgObj.get("value").getAsString();
                if (firstValue == null) {
                    firstValue = vStr;
                }
                if (variant.entry().getConfig().isEmpty() && defaultValue == null) {
                    defaultValue = vStr;
                }
            }
        }
        if (defaultValue == null) {
            // If default config wasn't in the filtered slice, check unfiltered default variant if no config_filter was set.
            defaultValue = firstValue;
        }

        if (defaultValue != null) {
            obj.addProperty("default_value", defaultValue);
        } else {
            obj.add("default_value", JsonNull.INSTANCE);
        }
        obj.addProperty("total_config_count", totalConfigCount);
        obj.addProperty("config_count", matchingConfigCount);
        obj.addProperty("returned_config_count", sliceEnd);
        obj.addProperty("configs_truncated", sliceEnd < matchingConfigCount);
        obj.add("configurations", configsArr);
        return obj;
    }

    private static JsonObject serializeVariant(TableVariant variant,
                                               WorkspaceResourceIndex index,
                                               Map<Integer, LiveRField> liveRFields) {
        ResourceEntry entry = variant.entry();
        ValuesParser vp = variant.valuesParser();
        String rawQualifier = entry.getConfig() != null ? entry.getConfig() : "";

        JsonObject cfg = new JsonObject();
        cfg.addProperty("config", displayConfigName(rawQualifier));
        cfg.addProperty("qualifier", rawQualifier);
        if (!variant.sourceTablePath().isEmpty()) {
            cfg.addProperty("source_table", variant.sourceTablePath());
        }

        ProtoValue proto = entry.getProtoValue();
        RawValue simple = entry.getSimpleValue();
        List<RawNamedValue> namedValues = entry.getNamedValues();

        if (proto != null) {
            if (proto.getNamedValues() != null && !proto.getNamedValues().isEmpty()) {
                cfg.addProperty("kind", "bag");
                cfg.addProperty("data_type", "proto_bag");
                if (proto.getParent() != null && !proto.getParent().isBlank()) {
                    cfg.addProperty("parent_ref", proto.getParent());
                }
                JsonArray items = new JsonArray();
                List<ProtoValue> pList = proto.getNamedValues();
                int cap = Math.min(pList.size(), MAX_BAG_ITEMS);
                for (int i = 0; i < cap; i++) {
                    ProtoValue pv = pList.get(i);
                    JsonObject itemObj = new JsonObject();
                    if (pv.getName() != null) {
                        itemObj.addProperty("name", pv.getName());
                    } else {
                        itemObj.add("name", JsonNull.INSTANCE);
                    }
                    if (pv.getValue() != null) {
                        itemObj.addProperty("value", pv.getValue());
                    } else {
                        itemObj.add("value", JsonNull.INSTANCE);
                    }
                    items.add(itemObj);
                }
                cfg.addProperty("value", vp.getValueString(entry));
                cfg.addProperty("item_count", pList.size());
                cfg.addProperty("items_truncated", pList.size() > cap);
                cfg.add("items", items);
            } else {
                String val = proto.getValue();
                FileLinkInfo fileLink = findFileLink(val, index);
                cfg.addProperty("kind", fileLink != null ? "file" : "simple");
                cfg.addProperty("data_type", "proto");
                if (val != null) {
                    cfg.addProperty("value", val);
                } else {
                    cfg.add("value", JsonNull.INSTANCE);
                }
                if (fileLink != null) {
                    cfg.add("file", fileLink.toJson());
                }
            }
        } else if (simple != null) {
            int dt = simple.getDataType();
            int rawData = simple.getData();
            String decoded = vp.decodeValue(simple);
            FileLinkInfo fileLink = dt == RES_TYPE_STRING ? findFileLink(decoded, index) : null;
            boolean isRef = dt == RES_TYPE_REFERENCE
                    || dt == RES_TYPE_DYNAMIC_REFERENCE
                    || dt == RES_TYPE_ATTRIBUTE
                    || dt == RES_TYPE_DYNAMIC_ATTRIBUTE;

            cfg.addProperty("kind", fileLink != null ? "file" : (isRef ? "reference" : "simple"));
            cfg.addProperty("data_type", describeDataType(dt));
            cfg.addProperty("raw_data_hex", String.format("0x%08x", rawData));
            if (decoded != null) {
                cfg.addProperty("value", decoded);
            } else {
                cfg.add("value", JsonNull.INSTANCE);
            }
            if (fileLink != null) {
                cfg.add("file", fileLink.toJson());
            }
            if (isRef && rawData != 0) {
                JsonObject deref = resolveReferenceChain(rawData, rawQualifier, index, liveRFields);
                if (deref != null) {
                    cfg.add("resolved_reference", deref);
                }
            }
        } else if (namedValues != null && !namedValues.isEmpty()) {
            cfg.addProperty("kind", "bag");
            cfg.addProperty("data_type", "bag");
            if (entry.getParentRef() != 0) {
                cfg.addProperty("parent_ref_hex", String.format("0x%08x", entry.getParentRef()));
                String parentDecoded = vp.decodeValue(RES_TYPE_REFERENCE, entry.getParentRef());
                if (parentDecoded != null) {
                    cfg.addProperty("parent_ref", parentDecoded);
                }
            }
            JsonArray items = new JsonArray();
            int cap = Math.min(namedValues.size(), MAX_BAG_ITEMS);
            for (int i = 0; i < cap; i++) {
                RawNamedValue nv = namedValues.get(i);
                JsonObject itemObj = new JsonObject();
                String nameStr = vp.decodeNameRef(nv.getNameRef());
                String valStr = nv.getRawValue() != null ? vp.decodeValue(nv.getRawValue()) : null;
                if (nameStr != null) {
                    itemObj.addProperty("name", nameStr);
                } else {
                    itemObj.add("name", JsonNull.INSTANCE);
                }
                itemObj.addProperty("name_ref_hex", String.format("0x%08x", nv.getNameRef()));
                if (valStr != null) {
                    itemObj.addProperty("value", valStr);
                } else {
                    itemObj.add("value", JsonNull.INSTANCE);
                }
                items.add(itemObj);
            }
            cfg.addProperty("value", vp.getValueString(entry));
            cfg.addProperty("item_count", namedValues.size());
            cfg.addProperty("items_truncated", namedValues.size() > cap);
            cfg.add("items", items);
        } else {
            cfg.addProperty("kind", "empty");
            cfg.addProperty("data_type", "null");
            cfg.add("value", JsonNull.INSTANCE);
        }

        if (!FILE_BASED_RES_TYPES.contains(entry.getTypeName())) {
            cfg.addProperty("values_xml_path", computeValuesXmlPath(entry));
        }
        return cfg;
    }

    private static JsonObject resolveReferenceChain(int startTargetId,
                                                    String preferredQualifier,
                                                    WorkspaceResourceIndex index,
                                                    Map<Integer, LiveRField> liveRFields) {
        int currentId = startTargetId;
        Set<Integer> visited = new LinkedHashSet<>();
        MatchedResource terminalMatch = null;
        String terminalValue = null;
        FileLinkInfo terminalFile = null;

        for (int hop = 0; hop < MAX_REF_HOPS; hop++) {
            if (!visited.add(currentId)) {
                break;
            }
            MatchedResource target = lookupById(currentId, index, liveRFields);
            if (target == null) {
                break;
            }
            terminalMatch = target;
            IndexedArscGroup group = target.arscGroup();
            if (group == null || group.variants().isEmpty()) {
                break;
            }
            TableVariant chosen = selectBestVariant(group.variants(), preferredQualifier);
            RawValue sv = chosen.entry().getSimpleValue();
            if (sv != null && (sv.getDataType() == RES_TYPE_REFERENCE || sv.getDataType() == RES_TYPE_DYNAMIC_REFERENCE)
                    && sv.getData() != 0) {
                terminalValue = chosen.valuesParser().decodeValue(sv);
                currentId = sv.getData();
                continue;
            }
            terminalValue = chosen.valuesParser().getValueString(chosen.entry());
            terminalFile = findFileLink(terminalValue, index);
            break;
        }

        if (terminalMatch == null) {
            return null;
        }
        JsonObject ref = new JsonObject();
        ref.addProperty("res_id_hex", String.format("0x%08x", terminalMatch.id()));
        String prefix = terminalMatch.frameworkResource() ? "android.R." : "R.";
        ref.addProperty("full_name", prefix + terminalMatch.type() + "." + terminalMatch.name());
        if (terminalValue != null) {
            ref.addProperty("value", terminalValue);
        } else {
            ref.add("value", JsonNull.INSTANCE);
        }
        if (terminalFile != null) {
            ref.add("file", terminalFile.toJson());
        }
        return ref;
    }

    private static TableVariant selectBestVariant(List<TableVariant> variants, String preferredQualifier) {
        if (preferredQualifier != null && !preferredQualifier.isEmpty()) {
            for (TableVariant v : variants) {
                if (preferredQualifier.equals(v.entry().getConfig())) {
                    return v;
                }
            }
        }
        for (TableVariant v : variants) {
            if (v.entry().getConfig().isEmpty()) {
                return v;
            }
        }
        return variants.getFirst();
    }

    private static FileLinkInfo findFileLink(String value, WorkspaceResourceIndex index) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String norm = ResourceSupport.normalizePath(value);
        FileLinkInfo byOrig = index.filesByOriginalPath().get(norm);
        if (byOrig != null) {
            return byOrig;
        }
        return index.filesByDeobfPath().get(norm);
    }

    private static String computeValuesXmlPath(ResourceEntry entry) {
        StringBuilder sb = new StringBuilder("res/values");
        String qualifiers = entry.getConfig();
        if (qualifiers != null && !qualifiers.isEmpty()) {
            sb.append(qualifiers);
        }
        sb.append('/').append(entry.getTypeName());
        if (!entry.getTypeName().endsWith("s")) {
            sb.append('s');
        }
        sb.append(".xml");
        return sb.toString();
    }

    private static String displayConfigName(String qualifier) {
        if (qualifier == null || qualifier.isEmpty()) {
            return "default";
        }
        return qualifier.startsWith("-") ? qualifier.substring(1) : qualifier;
    }

    private static String describeDataType(int dt) {
        return switch (dt) {
            case RES_TYPE_NULL -> "null";
            case RES_TYPE_REFERENCE -> "reference";
            case RES_TYPE_ATTRIBUTE -> "attribute";
            case RES_TYPE_STRING -> "string";
            case RES_TYPE_FLOAT -> "float";
            case RES_TYPE_DIMENSION -> "dimension";
            case RES_TYPE_FRACTION -> "fraction";
            case RES_TYPE_DYNAMIC_REFERENCE -> "dynamic_reference";
            case RES_TYPE_DYNAMIC_ATTRIBUTE -> "dynamic_attribute";
            case RES_TYPE_INT_DEC -> "int_dec";
            case RES_TYPE_INT_HEX -> "int_hex";
            case RES_TYPE_INT_BOOLEAN -> "boolean";
            case RES_TYPE_INT_COLOR_ARGB8 -> "color_argb8";
            case RES_TYPE_INT_COLOR_RGB8 -> "color_rgb8";
            case RES_TYPE_INT_COLOR_ARGB4 -> "color_argb4";
            case RES_TYPE_INT_COLOR_RGB4 -> "color_rgb4";
            default -> String.format("type_0x%02x", dt);
        };
    }

    private record ParsedNumeric(long value, String exprKind) {}

    private record NumericQuery(String rawInputText, int resolvedId, String interpretation) {}

    private record NameQuery(boolean androidOnly, String type, String name) {}

    private record FileLinkInfo(String path, String originalPath, String resourceType, long sizeBytes) {
        JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("path", path);
            obj.addProperty("original_path", originalPath);
            obj.addProperty("resource_type", resourceType);
            if (sizeBytes >= 0) {
                obj.addProperty("size_bytes", sizeBytes);
            }
            return obj;
        }
    }

    private record TableVariant(ResourceEntry entry, ValuesParser valuesParser, String sourceTablePath) {}

    private record IndexedArscGroup(
            int id,
            String pkgName,
            String typeName,
            String rawKeyName,
            List<TableVariant> variants
    ) {}

    private record LiveRField(
            int id,
            String packageName,
            String type,
            String alias,
            String rawFieldName,
            String qualifiedField
    ) {}

    private record MatchedResource(
            int id,
            int packageId,
            String packageName,
            String type,
            String name,
            String rawName,
            String rFieldAlias,
            String qualifiedRField,
            boolean frameworkResource,
            IndexedArscGroup arscGroup
    ) {}

    private record WorkspaceResourceIndex(
            boolean androidWorkspace,
            int arscTableCount,
            String appPackage,
            Map<Integer, IndexedArscGroup> byId,
            Map<Integer, String> jadxResourceNames,
            Map<String, FileLinkInfo> filesByOriginalPath,
            Map<String, FileLinkInfo> filesByDeobfPath
    ) {
        boolean hasArscTables() {
            return arscTableCount > 0;
        }
    }
}
