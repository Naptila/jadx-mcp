package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.JavaMethod;
import jadx.api.plugins.input.data.IClassData;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.util.ConditionalReadSupport;
import me.naptila.jadxmcp.mcp.util.Hashing;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.JvmBytecodeOffsetScanner;
import me.naptila.jadxmcp.mcp.util.JvmBytecodeOffsetScanner.MethodOffsetScan;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.ClassLookupResult;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.MethodLookupResult;
import me.naptila.jadxmcp.mcp.util.SourcePagingSupport;
import me.naptila.jadxmcp.mcp.util.SourcePagingSupport.PageRequest;
import me.naptila.jadxmcp.mcp.util.SourcePagingSupport.PageSlice;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Generates bytecode disassembly (Dalvik Smali for DEX/APK inputs or Raung JVM bytecode assembly for JVM .class/.jar inputs)
 * for a whole class or a single selected method, with accurate dialect reporting and pagination.
 */
public final class GetClassSmaliTool implements McpTool {
    private static final int MAX_INSN_OFFSETS_LIMIT = 10_000;
    private static final int MAX_INSN_OFFSETS_CURSOR = 500_000;
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "class_name",
            "method_name",
            "method_short_id",
            "insn_offsets_offset",
            "max_insn_offsets",
            "start_line",
            "max_lines",
            "max_chars",
            ConditionalReadSupport.ARGUMENT
    );

    private final JadxSessionContext session;

    public GetClassSmaliTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "get_class_smali";
    }

    @Override
    public String description() {
        return "Get bytecode disassembly for a class or a single method (emits Dalvik Smali for DEX/APK inputs and JVM bytecode assembly for pure JAR/.class inputs, reporting assembly_dialect).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("class_name", JsonSchemas.nonEmptyString("Target class name (dot, slash, raw, or alias form)."));
        props.put("method_name", JsonSchemas.string("Optional method name to extract only one method's assembly block."));
        props.put("method_short_id", JsonSchemas.string("Optional exact JADX method short ID to disambiguate overloaded methods."));
        props.put("insn_offsets_offset", JsonSchemas.integer(
                0,
                MAX_INSN_OFFSETS_CURSOR,
                0,
                "Zero-based pagination cursor into 'insn_offsets' when inspecting a single method."
        ));
        props.put("max_insn_offsets", JsonSchemas.integer(
                1,
                MAX_INSN_OFFSETS_LIMIT,
                JvmBytecodeOffsetScanner.DEFAULT_MAX_SAMPLED_OFFSETS,
                "Maximum bytecode instruction offsets returned in 'insn_offsets' per method call."
        ));
        SourcePagingSupport.addSchemaProperties(props);
        props.put(ConditionalReadSupport.ARGUMENT, ConditionalReadSupport.schemaProperty());
        return JsonSchemas.object(props, List.of("class_name"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String className = ToolArguments.requiredString(arguments, "class_name");
        String methodName = ToolArguments.optionalString(arguments, "method_name");
        String methodShortId = ToolArguments.optionalString(arguments, "method_short_id");
        int insnOffsetsOffset = ToolArguments.integer(arguments, "insn_offsets_offset", 0, 0, MAX_INSN_OFFSETS_CURSOR);
        int maxInsnOffsets = ToolArguments.integer(
                arguments,
                "max_insn_offsets",
                JvmBytecodeOffsetScanner.DEFAULT_MAX_SAMPLED_OFFSETS,
                1,
                MAX_INSN_OFFSETS_LIMIT
        );
        PageRequest pageRequest = SourcePagingSupport.parse(arguments);
        String ifSha256 = ConditionalReadSupport.parse(arguments);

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
        JavaMethod targetMethod = null;
        if (methodName != null || methodShortId != null) {
            MethodLookupResult methodLookup = NodeLookupSupport.findMethod(decompiler, cls, methodName, methodShortId);
            if (methodLookup.isAmbiguous()) {
                JsonObject err = new JsonObject();
                err.addProperty("error", "ambiguous_method");
                err.addProperty(
                        "message",
                        "Multiple overloaded methods matched in " + cls.getFullName()
                                + "; pass method_short_id to disambiguate."
                );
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
            targetMethod = methodLookup.method();
        }

        String fullDisassembly;
        try {
            fullDisassembly = cls.getSmali();
        } catch (Exception ex) {
            return ToolErrors.error(
                    "smali_unavailable",
                    "Bytecode disassembly failed for " + cls.getFullName() + ": "
                            + ToolErrors.safeExceptionMessage(ex)
            );
        }
        if (fullDisassembly == null || fullDisassembly.isBlank()) {
            return ToolErrors.error(
                    "smali_unavailable",
                    "Bytecode disassembly is empty or unsupported for " + cls.getFullName()
            );
        }

        String dialect = detectAssemblyDialect(cls, fullDisassembly);
        String dialectLabel = "jvm_bytecode".equals(dialect) ? "JVM bytecode assembly" : "Dalvik Smali";

        String targetDisassembly = fullDisassembly;
        String matchedShortId = null;
        String matchedDisplayMethod = null;
        String matchedRawMethod = null;
        if (targetMethod != null) {
            MethodInfo info = targetMethod.getMethodNode().getMethodInfo();
            matchedShortId = info.getShortId();
            matchedDisplayMethod = targetMethod.getMethodNode().getAlias();
            matchedRawMethod = info.getName();
            String extracted = extractMethodBlock(fullDisassembly, info.getName(), matchedShortId, dialect);
            if (extracted == null) {
                return ToolErrors.error(
                        "smali_method_not_found",
                        "Could not locate .method block for " + matchedShortId + " in " + cls.getRawName()
                );
            }
            targetDisassembly = extracted;
        }

        String fullSha256 = Hashing.sha256(targetDisassembly);
        PageSlice page = SourcePagingSupport.paginate(targetDisassembly, pageRequest);

        JsonObject structured = new JsonObject();
        structured.addProperty("class_name", cls.getFullName());
        structured.addProperty("display_class_name", cls.getFullName());
        structured.addProperty("raw_class_name", cls.getRawName());
        structured.addProperty("assembly_dialect", dialect);
        if (matchedShortId != null) {
            structured.addProperty("method_short_id", matchedShortId);
            structured.addProperty("method_name", matchedDisplayMethod);
            structured.addProperty("raw_method_name", matchedRawMethod);
            populateMethodOffsetMetadata(
                    structured,
                    cls,
                    targetMethod.getMethodNode(),
                    insnOffsetsOffset,
                    maxInsnOffsets
            );
        } else {
            structured.add("method_short_id", JsonNull.INSTANCE);
            structured.add("method_name", JsonNull.INSTANCE);
            structured.add("raw_method_name", JsonNull.INSTANCE);
        }
        SourcePagingSupport.applyMetadata(structured, page, fullSha256);
        structured.addProperty("unchanged", false);
        structured.addProperty("smali", page.text());

        if (ConditionalReadSupport.matches(ifSha256, fullSha256)) {
            ConditionalReadSupport.markUnchanged(structured, "smali");
            return McpTool.successResult(
                    String.format("%s for %s is unchanged (sha256=%s).", dialectLabel, cls.getFullName(), fullSha256),
                    structured
            );
        }

        String pageNote = page.truncated()
                ? String.format(" [lines %d..%d of %d, next_line=%s]",
                        page.startLine(), page.endLine(), page.totalLines(),
                        page.nextLine() != null ? page.nextLine().toString() : "none")
                : "";
        return McpTool.successResult(
                String.format("Generated %s for %s (%d lines)%s.",
                        dialectLabel,
                        matchedShortId != null ? cls.getFullName() + "#" + matchedShortId : cls.getFullName(),
                        page.totalLines(),
                        pageNote),
                structured
        );
    }

    private static String detectAssemblyDialect(JavaClass cls, String disassembly) {
        if (disassembly.startsWith(".version ") || disassembly.contains("\n.version ")) {
            return "jvm_bytecode";
        }
        if (disassembly.contains("\n    .registers ") || disassembly.contains("\n    .locals ")) {
            return "dalvik_smali";
        }
        IClassData clsData = cls.getClassNode().getClsData();
        if (clsData != null && clsData.getInputFileName() != null) {
            String inputName = clsData.getInputFileName().toLowerCase(Locale.ROOT);
            if (inputName.endsWith(".class") || inputName.endsWith(".jar")) {
                return "jvm_bytecode";
            }
        }
        return "dalvik_smali";
    }

    private void populateMethodOffsetMetadata(JsonObject structured,
                                              JavaClass cls,
                                              MethodNode mthNode,
                                              int insnOffsetsOffset,
                                              int maxInsnOffsets) {
        MethodOffsetScan scan = JvmBytecodeOffsetScanner.scanForMetadata(
                session,
                cls,
                mthNode,
                insnOffsetsOffset,
                maxInsnOffsets
        );
        if (scan == null) {
            structured.add("max_insn_offset", JsonNull.INSTANCE);
            return;
        }
        if (scan.codeUnitsCount() > 0) {
            structured.addProperty("code_units_count", scan.codeUnitsCount());
        }
        if (scan.hasInstructionOffsets()) {
            int totalInsns = scan.insnCount();
            List<Integer> sampled = scan.sampledOffsets();
            int nextCursor = Math.min(insnOffsetsOffset, totalInsns) + sampled.size();
            boolean hasMore = nextCursor < totalInsns;

            structured.addProperty("insn_count", totalInsns);
            structured.addProperty("max_insn_offset", scan.maxInsnOffset());
            structured.addProperty("insn_offsets_offset", insnOffsetsOffset);
            structured.addProperty("max_insn_offsets", maxInsnOffsets);
            structured.addProperty("returned_insn_offsets", sampled.size());
            JsonArray arr = new JsonArray();
            for (Integer off : sampled) {
                arr.add(off);
            }
            structured.add("insn_offsets", arr);
            structured.addProperty("has_more_insn_offsets", hasMore);
            structured.addProperty("insn_offsets_truncated", hasMore);
            if (hasMore) {
                structured.addProperty("next_insn_offsets_offset", nextCursor);
            } else {
                structured.add("next_insn_offsets_offset", JsonNull.INSTANCE);
            }
        } else {
            structured.add("max_insn_offset", JsonNull.INSTANCE);
        }
    }

    private static String extractMethodBlock(String disassembly,
                                             String rawMethodName,
                                             String shortId,
                                             String dialect) {
        int paren = shortId.indexOf('(');
        String descriptor = paren >= 0 ? shortId.substring(paren) : "";
        String spacedHeaderSuffix = rawMethodName + " " + descriptor;

        String[] lines = disassembly.split("\r?\n");
        StringBuilder block = new StringBuilder();
        boolean capturing = false;

        for (String line : lines) {
            String trimmed = line.trim();
            if (!capturing) {
                if (trimmed.startsWith(".method ")
                        && (trimmed.endsWith(" " + shortId)
                        || trimmed.contains(" " + shortId + " ")
                        || (!descriptor.isEmpty() && (trimmed.endsWith(" " + spacedHeaderSuffix)
                        || trimmed.contains(" " + spacedHeaderSuffix + " "))))) {
                    capturing = true;
                    block.append(line).append('\n');
                }
            } else {
                // Guard against malformed blocks missing '.end method' before the next top-level member directive.
                if (!line.isEmpty()
                        && !Character.isWhitespace(line.charAt(0))
                        && (trimmed.startsWith(".method ") || trimmed.startsWith(".field "))) {
                    return block.toString().stripTrailing();
                }
                block.append(line).append('\n');
                // Both Dalvik Baksmali and Raung JVM assembly terminate methods with '.end method'
                // (while Raung uses '.end stack', '.end annotation', '.end switch', '.end inner' inside bodies).
                if (trimmed.equals(".end method")
                        || (!line.isEmpty() && !Character.isWhitespace(line.charAt(0)) && trimmed.equals(".end"))) {
                    return block.toString().stripTrailing();
                }
            }
        }
        return capturing ? block.toString().stripTrailing() : null;
    }
}
