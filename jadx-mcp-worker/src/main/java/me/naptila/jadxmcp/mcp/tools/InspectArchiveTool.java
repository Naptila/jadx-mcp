package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.util.Hashing;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.PatternSyntaxException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Inspects container-level ZIP/APK/JAR structure, ZIP64/EOCD comments, APK Signing Block v2/v3 ID-value pairs
 * (including custom channel/packer blocks such as NetEase CPS, Meituan Walle, and Tencent VasDolly),
 * central-directory compression metadata ({@code STORED} vs {@code DEFLATED}), and embedded nested archives.
 */
public final class InspectArchiveTool implements McpTool {
    private static final byte[] APK_SIG_BLOCK_MAGIC = "APK Sig Block 42".getBytes(StandardCharsets.US_ASCII);
    private static final int EOCD_SIGNATURE = 0x06054b50;
    private static final int ZIP64_LOCATOR_SIGNATURE = 0x07064b50;
    private static final int ZIP64_EOCD_SIGNATURE = 0x06064b50;
    private static final long MAX_NESTED_SPOOL_BYTES = 256L * 1024L * 1024L;
    private static final int MAX_CUSTOM_BLOCK_PAYLOAD_BYTES = 65_536;
    private static final int MAX_INLINE_BASE64_BLOCK_BYTES = 16_384;

    private static final Set<String> ALLOWED_ARGS = Set.of(
            "file_index",
            "nested_archive_path",
            "entry_filter",
            "regex",
            "include_entries",
            "include_block_payloads",
            "offset",
            "limit"
    );

    private final JadxSessionContext session;

    public InspectArchiveTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "inspect_archive";
    }

    @Override
    public String description() {
        return "Inspect container-level APK/ZIP/JAR metadata: APK Signing Block v2/v3 ID-value pairs and custom channel blocks, ZIP EOCD comment, DEX/ABI/signature summary, central-directory STORED/DEFLATED entry sizes, and embedded nested .apk/.zip/.jar archives.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("file_index", JsonSchemas.integer(0, 256, 0, "Zero-based index into workspace loaded_files."));
        props.put("nested_archive_path", JsonSchemas.string("Optional path of an embedded .apk/.zip/.jar entry inside the container (e.g. 'assets/plugin.apk') to inspect."));
        props.put("entry_filter", JsonSchemas.string("Optional case-insensitive substring or regex filter on ZIP entry paths."));
        props.put("regex", JsonSchemas.bool(false, "Interpret entry_filter as a regular expression."));
        props.put("include_entries", JsonSchemas.bool(true, "Include paginated central-directory ZIP entries."));
        props.put("include_block_payloads", JsonSchemas.bool(true, "Extract UTF-8 text previews and base64 payloads for custom non-signature APK Signing Block entries (<= 64 KiB)."));
        props.put("offset", JsonSchemas.integer(0, 1_000_000, 0, "Zero-based pagination offset into matching ZIP entries."));
        props.put("limit", JsonSchemas.integer(1, 1000, 100, "Maximum ZIP entries to return."));
        return JsonSchemas.object(props, List.of());
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        int fileIndex = ToolArguments.integer(arguments, "file_index", 0, 0, 256);
        String nestedPath = ToolArguments.optionalString(arguments, "nested_archive_path");
        String entryFilter = ToolArguments.optionalString(arguments, "entry_filter");
        boolean regex = ToolArguments.bool(arguments, "regex", false);
        boolean includeEntries = ToolArguments.bool(arguments, "include_entries", true);
        boolean includeBlockPayloads = ToolArguments.bool(arguments, "include_block_payloads", true);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, 1_000_000);
        int limit = ToolArguments.integer(arguments, "limit", 100, 1, 1000);

        Predicate<String> entryMatcher;
        try {
            entryMatcher = ListPackagesTool.buildMatcher(entryFilter, regex);
        } catch (PatternSyntaxException ex) {
            return ToolErrors.error("invalid_regex", "Invalid entry_filter regex: " + ex.getDescription());
        }

        session.requireDecompiler();
        List<Path> loadedFiles = session.loadedBinaryPaths();
        if (loadedFiles.isEmpty() || fileIndex >= loadedFiles.size()) {
            return ToolErrors.error(
                    "invalid_file_index",
                    "file_index " + fileIndex + " is out of bounds (loaded_files=" + loadedFiles.size() + ")."
            );
        }

        Path outerFile = loadedFiles.get(fileIndex);
        if (!isZipLikeFile(outerFile)) {
            if (nestedPath != null) {
                return ToolErrors.error("not_zip_container", "Loaded input is not a ZIP/APK/JAR container: " + outerFile.getFileName());
            }
            return inspectNonZipInput(outerFile);
        }

        if (nestedPath != null) {
            return inspectNestedArchive(
                    outerFile,
                    ResourceSupport.normalizePath(nestedPath),
                    entryMatcher,
                    includeEntries,
                    includeBlockPayloads,
                    offset,
                    limit
            );
        }

        try {
            JsonObject structured = inspectZipContainerFile(
                    outerFile,
                    outerFile.toString(),
                    null,
                    entryMatcher,
                    includeEntries,
                    includeBlockPayloads,
                    offset,
                    limit
            );
            String summary = buildSummaryText(outerFile.getFileName().toString(), structured);
            return McpTool.successResult(summary, structured);
        } catch (Exception ex) {
            return ToolErrors.error(
                    "archive_inspect_failed",
                    "Failed to inspect archive " + outerFile.getFileName() + ": " + ToolErrors.safeExceptionMessage(ex)
            );
        }
    }

    private JsonObject inspectNestedArchive(Path outerFile,
                                            String normalizedNestedPath,
                                            Predicate<String> entryMatcher,
                                            boolean includeEntries,
                                            boolean includeBlockPayloads,
                                            int offset,
                                            int limit) {
        Path tempSpool = null;
        try (ZipFile outerZip = new ZipFile(outerFile.toFile(), StandardCharsets.UTF_8)) {
            ZipEntry nestedEntry = outerZip.getEntry(normalizedNestedPath);
            if (nestedEntry == null) {
                return ToolErrors.error(
                        "nested_archive_not_found",
                        "Nested archive entry not found in " + outerFile.getFileName() + ": " + normalizedNestedPath
                );
            }
            long uncompressed = nestedEntry.getSize();
            if (uncompressed >= 0 && uncompressed <= MAX_NESTED_SPOOL_BYTES) {
                tempSpool = session.sessionDataDir().resolve("nested-inspect-" + UUID.randomUUID() + ".apk");
                long copied = copyBounded(outerZip.getInputStream(nestedEntry), tempSpool, MAX_NESTED_SPOOL_BYTES);
                if (copied >= 0 && isZipLikeFile(tempSpool)) {
                    JsonObject structured = inspectZipContainerFile(
                            tempSpool,
                            outerFile.toString(),
                            normalizedNestedPath,
                            entryMatcher,
                            includeEntries,
                            includeBlockPayloads,
                            offset,
                            limit
                    );
                    String summary = buildSummaryText(normalizedNestedPath, structured);
                    return McpTool.successResult(summary, structured);
                }
            }
            // Fallback to pure streaming ZipInputStream when nested archive exceeds spool budget.
            JsonObject streamed = inspectNestedZipStream(
                    outerFile,
                    normalizedNestedPath,
                    outerZip.getInputStream(nestedEntry),
                    entryMatcher,
                    includeEntries,
                    offset,
                    limit
            );
            return McpTool.successResult(buildSummaryText(normalizedNestedPath, streamed), streamed);
        } catch (Exception ex) {
            return ToolErrors.error(
                    "nested_archive_inspect_failed",
                    "Failed to inspect nested archive " + normalizedNestedPath + ": " + ToolErrors.safeExceptionMessage(ex)
            );
        } finally {
            if (tempSpool != null) {
                try {
                    Files.deleteIfExists(tempSpool);
                } catch (IOException ignored) {
                    // Best-effort temp cleanup.
                }
            }
        }
    }

    private static JsonObject inspectZipContainerFile(Path zipPath,
                                                      String outerPathDisplay,
                                                      String nestedArchivePath,
                                                      Predicate<String> entryMatcher,
                                                      boolean includeEntries,
                                                      boolean includeBlockPayloads,
                                                      int offset,
                                                      int limit) throws IOException {
        long fileSize = Files.size(zipPath);
        JsonObject structured = new JsonObject();
        structured.addProperty("archive_path", outerPathDisplay);
        if (nestedArchivePath != null) {
            structured.addProperty("nested_archive_path", nestedArchivePath);
        } else {
            structured.add("nested_archive_path", JsonNull.INSTANCE);
        }
        structured.addProperty("container_format", "zip");
        structured.addProperty("file_size_bytes", fileSize);

        parseEocdAndApkSigningBlock(zipPath, fileSize, includeBlockPayloads, structured);

        int totalEntries = 0;
        int dexCount = 0;
        Set<String> abis = new TreeSet<>();
        List<String> signatureEntries = new ArrayList<>();
        List<String> nestedArchives = new ArrayList<>();
        List<ZipEntrySummary> matchedEntries = new ArrayList<>();

        try (ZipFile zf = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8)) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ToolCancellation.checkCancelled();
                ZipEntry ze = entries.nextElement();
                totalEntries++;
                String name = ze.getName();
                String lower = name.toLowerCase(Locale.ROOT);

                if (!ze.isDirectory()) {
                    if (isRootDexName(lower)) {
                        dexCount++;
                    }
                    if (name.startsWith("lib/") && lower.endsWith(".so")) {
                        int secondSlash = name.indexOf('/', 4);
                        if (secondSlash > 4) {
                            abis.add(name.substring(4, secondSlash));
                        }
                    }
                    if (lower.startsWith("meta-inf/")
                            && (lower.endsWith(".rsa") || lower.endsWith(".dsa") || lower.endsWith(".ec") || lower.endsWith(".sf"))) {
                        if (signatureEntries.size() < 32) {
                            signatureEntries.add(name);
                        }
                    }
                    if ((lower.endsWith(".apk") || lower.endsWith(".jar") || lower.endsWith(".zip") || lower.endsWith(".dex"))
                            && !isRootDexName(lower)
                            && nestedArchives.size() < 50) {
                        nestedArchives.add(name);
                    }
                }

                if (entryMatcher.test(name)) {
                    matchedEntries.add(new ZipEntrySummary(
                            name,
                            ze.isDirectory(),
                            ze.getMethod() == ZipEntry.STORED ? "STORED" : (ze.getMethod() == ZipEntry.DEFLATED ? "DEFLATED" : String.valueOf(ze.getMethod())),
                            ze.getCompressedSize(),
                            ze.getSize(),
                            ze.getCrc()
                    ));
                }
            }
        }

        structured.addProperty("total_zip_entries", totalEntries);
        structured.addProperty("dex_entry_count", dexCount);
        structured.add("native_lib_abis", toStringArray(abis));
        structured.add("v1_signature_files", toStringArray(signatureEntries));
        structured.add("embedded_code_or_archive_entries", toStringArray(nestedArchives));

        int totalMatching = matchedEntries.size();
        int end = includeEntries ? Math.min(totalMatching, offset + limit) : offset;
        List<ZipEntrySummary> slice = (includeEntries && offset < totalMatching)
                ? matchedEntries.subList(offset, end)
                : List.of();
        boolean hasMore = includeEntries && end < totalMatching;

        structured.addProperty("total_matching_entries", totalMatching);
        structured.addProperty("offset", offset);
        structured.addProperty("limit", limit);
        structured.addProperty("returned_entries", slice.size());
        structured.addProperty("has_more", hasMore);
        structured.addProperty("truncated", hasMore);
        if (hasMore) {
            structured.addProperty("next_offset", end);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        if (includeEntries) {
            JsonArray arr = new JsonArray();
            for (ZipEntrySummary item : slice) {
                arr.add(item.toJson());
            }
            structured.add("entries", arr);
        }
        return structured;
    }

    private static JsonObject inspectNestedZipStream(Path outerFile,
                                                     String nestedPath,
                                                     InputStream rawIn,
                                                     Predicate<String> entryMatcher,
                                                     boolean includeEntries,
                                                     int offset,
                                                     int limit) throws IOException {
        JsonObject structured = new JsonObject();
        structured.addProperty("archive_path", outerFile.toString());
        structured.addProperty("nested_archive_path", nestedPath);
        structured.addProperty("container_format", "zip_stream");

        int totalEntries = 0;
        int dexCount = 0;
        Set<String> abis = new TreeSet<>();
        List<ZipEntrySummary> matchedEntries = new ArrayList<>();

        try (ZipInputStream zis = new ZipInputStream(rawIn, StandardCharsets.UTF_8)) {
            ZipEntry ze;
            while ((ze = zis.getNextEntry()) != null) {
                ToolCancellation.checkCancelled();
                totalEntries++;
                String name = ze.getName();
                String lower = name.toLowerCase(Locale.ROOT);
                if (!ze.isDirectory()) {
                    if (isRootDexName(lower)) {
                        dexCount++;
                    }
                    if (name.startsWith("lib/") && lower.endsWith(".so")) {
                        int secondSlash = name.indexOf('/', 4);
                        if (secondSlash > 4) {
                            abis.add(name.substring(4, secondSlash));
                        }
                    }
                }
                if (entryMatcher.test(name)) {
                    matchedEntries.add(new ZipEntrySummary(
                            name,
                            ze.isDirectory(),
                            ze.getMethod() == ZipEntry.STORED ? "STORED" : (ze.getMethod() == ZipEntry.DEFLATED ? "DEFLATED" : "UNKNOWN"),
                            ze.getCompressedSize(),
                            ze.getSize(),
                            ze.getCrc()
                    ));
                }
                zis.closeEntry();
            }
        }

        structured.addProperty("total_zip_entries", totalEntries);
        structured.addProperty("dex_entry_count", dexCount);
        structured.add("native_lib_abis", toStringArray(abis));
        int totalMatching = matchedEntries.size();
        int end = includeEntries ? Math.min(totalMatching, offset + limit) : offset;
        List<ZipEntrySummary> slice = (includeEntries && offset < totalMatching)
                ? matchedEntries.subList(offset, end)
                : List.of();
        boolean hasMore = includeEntries && end < totalMatching;
        structured.addProperty("total_matching_entries", totalMatching);
        structured.addProperty("offset", offset);
        structured.addProperty("limit", limit);
        structured.addProperty("returned_entries", slice.size());
        structured.addProperty("has_more", hasMore);
        structured.addProperty("truncated", hasMore);
        if (hasMore) {
            structured.addProperty("next_offset", end);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        if (includeEntries) {
            JsonArray arr = new JsonArray();
            for (ZipEntrySummary item : slice) {
                arr.add(item.toJson());
            }
            structured.add("entries", arr);
        }
        return structured;
    }

    private static JsonObject inspectNonZipInput(Path inputFile) {
        try {
            long size = Files.size(inputFile);
            byte[] head;
            try (InputStream in = Files.newInputStream(inputFile)) {
                head = in.readNBytes(64);
            }
            String format = "unknown";
            if (head.length >= 4 && head[0] == 'd' && head[1] == 'e' && (head[2] == 'x' || head[2] == 'y') && head[3] == '\n') {
                format = "dex";
            } else if (head.length >= 4 && (head[0] & 0xFF) == 0xCA && (head[1] & 0xFF) == 0xFE
                    && (head[2] & 0xFF) == 0xBA && (head[3] & 0xFF) == 0xBE) {
                format = "jvm_class";
            }
            JsonObject structured = new JsonObject();
            structured.addProperty("archive_path", inputFile.toString());
            structured.add("nested_archive_path", JsonNull.INSTANCE);
            structured.addProperty("container_format", format);
            structured.addProperty("file_size_bytes", size);
            structured.addProperty("apk_signing_block_present", false);
            return McpTool.successResult(
                    String.format("Inspected non-ZIP input %s (format=%s, %d bytes).", inputFile.getFileName(), format, size),
                    structured
            );
        } catch (IOException ex) {
            return ToolErrors.error("archive_inspect_failed", ToolErrors.safeExceptionMessage(ex));
        }
    }

    private static void parseEocdAndApkSigningBlock(Path zipPath,
                                                    long fileSize,
                                                    boolean includeBlockPayloads,
                                                    JsonObject out) throws IOException {
        if (fileSize < 22) {
            out.addProperty("apk_signing_block_present", false);
            return;
        }
        int tailLen = (int) Math.min(fileSize, 65_535L + 22L + 20L);
        byte[] tail = new byte[tailLen];
        long tailStartOffset = fileSize - tailLen;

        try (RandomAccessFile raf = new RandomAccessFile(zipPath.toFile(), "r")) {
            raf.seek(tailStartOffset);
            raf.readFully(tail);

            int eocdRel = findEocdOffset(tail);
            if (eocdRel < 0) {
                out.addProperty("apk_signing_block_present", false);
                return;
            }

            ByteBuffer tailBuf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
            long cdSize = Integer.toUnsignedLong(tailBuf.getInt(eocdRel + 12));
            long cdOffset = Integer.toUnsignedLong(tailBuf.getInt(eocdRel + 16));
            int commentLen = Short.toUnsignedInt(tailBuf.getShort(eocdRel + 20));

            out.addProperty("eocd_comment_length", commentLen);
            if (commentLen > 0 && eocdRel + 22 + commentLen <= tail.length) {
                byte[] commentBytes = new byte[commentLen];
                System.arraycopy(tail, eocdRel + 22, commentBytes, 0, commentLen);
                String utf8 = ResourceSupport.tryDecodeUtf8Text(commentBytes);
                if (utf8 != null) {
                    out.addProperty("eocd_comment_text", utf8);
                } else {
                    String preview = extractPrintablePreview(commentBytes, 512);
                    if (!preview.isEmpty()) {
                        out.addProperty("eocd_comment_printable_preview", preview);
                    }
                    out.addProperty("eocd_comment_base64", Base64.getEncoder().encodeToString(commentBytes));
                }
            } else {
                out.add("eocd_comment_text", JsonNull.INSTANCE);
            }

            // Handle ZIP64 Central Directory offset when 32-bit field is 0xFFFFFFFF.
            long absEocdOffset = tailStartOffset + eocdRel;
            if ((cdOffset == 0xFFFF_FFFFL || cdSize == 0xFFFF_FFFFL) && absEocdOffset >= 20) {
                byte[] loc = new byte[20];
                raf.seek(absEocdOffset - 20);
                raf.readFully(loc);
                ByteBuffer locBuf = ByteBuffer.wrap(loc).order(ByteOrder.LITTLE_ENDIAN);
                if (locBuf.getInt(0) == ZIP64_LOCATOR_SIGNATURE) {
                    long zip64EocdOffset = locBuf.getLong(8);
                    if (zip64EocdOffset >= 0 && zip64EocdOffset + 56 <= fileSize) {
                        byte[] z64 = new byte[56];
                        raf.seek(zip64EocdOffset);
                        raf.readFully(z64);
                        ByteBuffer z64Buf = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN);
                        if (z64Buf.getInt(0) == ZIP64_EOCD_SIGNATURE) {
                            cdSize = z64Buf.getLong(40);
                            cdOffset = z64Buf.getLong(48);
                        }
                    }
                }
            }

            out.addProperty("central_directory_offset", cdOffset);
            out.addProperty("central_directory_size_bytes", cdSize);

            if (cdOffset < 32 || cdOffset > fileSize) {
                out.addProperty("apk_signing_block_present", false);
                return;
            }

            byte[] footer = new byte[24];
            raf.seek(cdOffset - 24);
            raf.readFully(footer);
            for (int i = 0; i < 16; i++) {
                if (footer[8 + i] != APK_SIG_BLOCK_MAGIC[i]) {
                    out.addProperty("apk_signing_block_present", false);
                    return;
                }
            }

            long blockSizeFooter = ByteBuffer.wrap(footer, 0, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
            if (blockSizeFooter < 24 || blockSizeFooter > cdOffset - 8) {
                out.addProperty("apk_signing_block_present", false);
                return;
            }
            long totalSigBlockBytes = blockSizeFooter + 8L;
            long sigBlockStart = cdOffset - totalSigBlockBytes;

            byte[] headerSizeBytes = new byte[8];
            raf.seek(sigBlockStart);
            raf.readFully(headerSizeBytes);
            long blockSizeHeader = ByteBuffer.wrap(headerSizeBytes).order(ByteOrder.LITTLE_ENDIAN).getLong();
            if (blockSizeHeader != blockSizeFooter) {
                out.addProperty("apk_signing_block_present", false);
                out.addProperty("apk_signing_block_warning", "Header/footer size mismatch in APK Signing Block");
                return;
            }

            out.addProperty("apk_signing_block_present", true);
            out.addProperty("apk_signing_block_offset", sigBlockStart);
            out.addProperty("apk_signing_block_size_bytes", totalSigBlockBytes);

            JsonArray blocksArr = new JsonArray();
            Set<String> schemes = new LinkedHashSet<>();
            long cursor = sigBlockStart + 8L;
            long pairsLimit = cdOffset - 24L;
            int pairGuard = 0;

            byte[] pairHeader = new byte[12];
            while (cursor + 12L <= pairsLimit && pairGuard < 128) {
                pairGuard++;
                raf.seek(cursor);
                raf.readFully(pairHeader);
                ByteBuffer ph = ByteBuffer.wrap(pairHeader).order(ByteOrder.LITTLE_ENDIAN);
                long pairLen = ph.getLong(0);
                if (pairLen < 4L || cursor + 8L + pairLen > pairsLimit) {
                    break;
                }
                int idSigned = ph.getInt(8);
                long idUnsigned = Integer.toUnsignedLong(idSigned);
                String idHex = String.format("0x%08x", idUnsigned);
                long valueLen = pairLen - 4L;
                long valueOffset = cursor + 12L;
                String knownType = classifySigningBlockId(idSigned);
                if (knownType.startsWith("apk_signature_scheme_")) {
                    schemes.add(knownType);
                }

                JsonObject blk = new JsonObject();
                blk.addProperty("id_hex", idHex);
                blk.addProperty("id_int32", idSigned);
                blk.addProperty("id_uint32", idUnsigned);
                blk.addProperty("type", knownType);
                blk.addProperty("value_offset", valueOffset);
                blk.addProperty("value_size_bytes", valueLen);

                boolean isStandardSigOrPadding = "apk_signature_scheme_v2".equals(knownType)
                        || "apk_signature_scheme_v3".equals(knownType)
                        || "apk_signature_scheme_v31".equals(knownType)
                        || "verity_padding".equals(knownType);

                if (includeBlockPayloads && !isStandardSigOrPadding && valueLen > 0 && valueLen <= MAX_CUSTOM_BLOCK_PAYLOAD_BYTES) {
                    byte[] payload = new byte[(int) valueLen];
                    raf.seek(valueOffset);
                    raf.readFully(payload);
                    blk.addProperty("value_sha256", Hashing.sha256(payload));
                    String utf8 = ResourceSupport.tryDecodeUtf8Text(payload);
                    if (utf8 != null) {
                        blk.addProperty("value_utf8", utf8);
                    } else {
                        String preview = extractPrintablePreview(payload, 1024);
                        if (!preview.isEmpty()) {
                            blk.addProperty("value_printable_preview", preview);
                        }
                    }
                    if (payload.length <= MAX_INLINE_BASE64_BLOCK_BYTES) {
                        blk.addProperty("value_base64", Base64.getEncoder().encodeToString(payload));
                    }
                }
                blocksArr.add(blk);
                cursor += 8L + pairLen;
            }

            out.add("signature_schemes", toStringArray(schemes));
            out.add("apk_signing_blocks", blocksArr);
        }
    }

    private static String classifySigningBlockId(int idSigned) {
        return switch (idSigned) {
            case 0x7109871a -> "apk_signature_scheme_v2";
            case 0xf05368c0 -> "apk_signature_scheme_v3";
            case 0x1b93ad61 -> "apk_signature_scheme_v31";
            case 0x42726577, 0x42726578 -> "verity_padding";
            case 0x6dff800d -> "source_stamp_v1";
            case 0x2146444e -> "source_stamp_v2";
            case 0x504b4453 -> "dependency_info_block";
            case 0x71777777 -> "meituan_walle_channel";
            case 0x881155ff -> "tencent_vasdolly_channel";
            case 0xff163163 -> "netease_cps_channel";
            default -> "custom_block";
        };
    }

    private static int findEocdOffset(byte[] tail) {
        for (int i = tail.length - 22; i >= 0; i--) {
            if ((tail[i] & 0xFF) == 0x50
                    && (tail[i + 1] & 0xFF) == 0x4b
                    && (tail[i + 2] & 0xFF) == 0x05
                    && (tail[i + 3] & 0xFF) == 0x06) {
                int commentLen = ((tail[i + 20] & 0xFF) | ((tail[i + 21] & 0xFF) << 8));
                if (i + 22 + commentLen == tail.length) {
                    return i;
                }
            }
        }
        // Lenient fallback if trailing padding bytes follow EOCD comment.
        for (int i = tail.length - 22; i >= 0; i--) {
            int sig = ByteBuffer.wrap(tail, i, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (sig == EOCD_SIGNATURE) {
                return i;
            }
        }
        return -1;
    }

    private static String extractPrintablePreview(byte[] data, int maxChars) {
        StringBuilder sb = new StringBuilder();
        int runStart = -1;
        for (int i = 0; i <= data.length; i++) {
            int b = i < data.length ? (data[i] & 0xFF) : 0;
            boolean printable = (b >= 32 && b <= 126) || b == '\t' || b == '\n';
            if (printable) {
                if (runStart < 0) {
                    runStart = i;
                }
            } else if (runStart >= 0) {
                int runLen = i - runStart;
                if (runLen >= 3) {
                    if (!sb.isEmpty()) {
                        sb.append(" | ");
                    }
                    sb.append(new String(data, runStart, runLen, StandardCharsets.US_ASCII).strip());
                    if (sb.length() >= maxChars) {
                        return sb.substring(0, maxChars);
                    }
                }
                runStart = -1;
            }
        }
        return sb.toString();
    }

    private static boolean isZipLikeFile(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] magic = in.readNBytes(4);
            return magic.length == 4
                    && magic[0] == 'P'
                    && magic[1] == 'K'
                    && (magic[2] == 3 || magic[2] == 5 || magic[2] == 7);
        } catch (IOException ex) {
            return false;
        }
    }

    private static boolean isRootDexName(String lowerName) {
        if (!lowerName.endsWith(".dex") || lowerName.contains("/")) {
            return false;
        }
        return lowerName.equals("classes.dex") || lowerName.startsWith("classes");
    }

    private static long copyBounded(InputStream in, Path dest, long maxBytes) throws IOException {
        long total = 0L;
        byte[] buf = new byte[65_536];
        try (InputStream src = in; OutputStream out = Files.newOutputStream(dest)) {
            int n;
            while ((n = src.read(buf)) >= 0) {
                ToolCancellation.checkCancelled();
                total += n;
                if (total > maxBytes) {
                    return -1L;
                }
                out.write(buf, 0, n);
            }
        }
        return total;
    }

    private static JsonArray toStringArray(Iterable<String> items) {
        JsonArray arr = new JsonArray();
        for (String item : items) {
            arr.add(item);
        }
        return arr;
    }

    private static String buildSummaryText(String label, JsonObject structured) {
        int entries = structured.has("total_zip_entries") ? structured.get("total_zip_entries").getAsInt() : 0;
        int dex = structured.has("dex_entry_count") ? structured.get("dex_entry_count").getAsInt() : 0;
        boolean hasSigBlock = structured.has("apk_signing_block_present")
                && structured.get("apk_signing_block_present").getAsBoolean();
        int sigBlockCount = (hasSigBlock && structured.has("apk_signing_blocks"))
                ? structured.getAsJsonArray("apk_signing_blocks").size()
                : 0;
        return String.format(
                "Inspected archive %s (%d ZIP entries, %d root DEX file(s), apk_signing_block=%s%s).",
                label,
                entries,
                dex,
                hasSigBlock,
                hasSigBlock ? " [" + sigBlockCount + " block(s)]" : ""
        );
    }

    private record ZipEntrySummary(
            String path,
            boolean isDirectory,
            String compressionMethod,
            long compressedBytes,
            long uncompressedBytes,
            long crc32
    ) {
        JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("path", path);
            obj.addProperty("is_directory", isDirectory);
            obj.addProperty("compression_method", compressionMethod);
            obj.addProperty("compressed_bytes", compressedBytes);
            obj.addProperty("uncompressed_bytes", uncompressedBytes);
            if (crc32 >= 0) {
                obj.addProperty("crc32_hex", String.format("0x%08x", crc32));
            } else {
                obj.add("crc32_hex", JsonNull.INSTANCE);
            }
            return obj;
        }
    }
}
