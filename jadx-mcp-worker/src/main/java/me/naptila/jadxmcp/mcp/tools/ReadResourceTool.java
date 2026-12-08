package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.tools.ResourceSupport.LoadedResourceContent;
import me.naptila.jadxmcp.mcp.util.ConditionalReadSupport;
import me.naptila.jadxmcp.mcp.util.Hashing;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads decoded XML/ARSC resources, plain text assets, or paginated base64 binary entries
 * with explicit page vs full-resource SHA-256 digests, next_offset cursors, and magic-header detection.
 */
public final class ReadResourceTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "path",
            "encoding",
            "offset",
            "max_bytes",
            ConditionalReadSupport.ARGUMENT
    );
    private static final Set<String> ENCODINGS = Set.of("auto", "text", "base64");

    private final JadxSessionContext session;

    public ReadResourceTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "read_resource";
    }

    @Override
    public String description() {
        return "Read a workspace resource file or decoded resources.arsc virtual subfile (supports 1-byte+ header slices, explicit page_sha256 vs resource_sha256 digests, next_offset cursor, and binary format sniffing).";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("path", JsonSchemas.nonEmptyString("Resource path as returned by list_resources (e.g. 'AndroidManifest.xml' or 'res/values/strings.xml')."));
        props.put("encoding", JsonSchemas.enumString(
                List.of("auto", "text", "base64"),
                "auto",
                "Output encoding: 'auto' returns UTF-8 text when valid/decoded and base64 for binary resources."
        ));
        props.put("offset", JsonSchemas.integer(0, Integer.MAX_VALUE, 0, "Zero-based byte offset for binary/large reads."));
        props.put("max_bytes", JsonSchemas.integer(1, 2 * 1024 * 1024, 262_144, "Maximum bytes to return in this page."));
        props.put(ConditionalReadSupport.ARGUMENT, ConditionalReadSupport.schemaProperty());
        return JsonSchemas.object(props, List.of("path"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String path = ToolArguments.requiredString(arguments, "path");
        String encoding = ToolArguments.enumString(arguments, "encoding", "auto", ENCODINGS);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, Integer.MAX_VALUE);
        int maxBytes = ToolArguments.integer(arguments, "max_bytes", 262_144, 1, 2 * 1024 * 1024);
        String ifSha256 = ConditionalReadSupport.parse(arguments);

        JadxDecompiler decompiler = session.requireDecompiler();
        LoadedResourceContent loaded;
        try {
            loaded = ResourceSupport.loadByPath(decompiler, path);
        } catch (Exception ex) {
            return ToolErrors.error(
                    "resource_read_failed",
                    "Failed to read resource " + path + ": " + ToolErrors.safeExceptionMessage(ex)
            );
        }
        if (loaded == null) {
            return ToolErrors.error("resource_not_found", "Resource not found: " + path);
        }

        String text = loaded.textContent();
        byte[] fullBytes = text != null
                ? text.getBytes(StandardCharsets.UTF_8)
                : (loaded.binaryBytes() != null ? loaded.binaryBytes() : new byte[0]);
        if (text == null && !"base64".equals(encoding)) {
            text = ResourceSupport.tryDecodeUtf8Text(fullBytes);
        }

        if ("text".equals(encoding) && text == null) {
            return ToolErrors.error(
                    "binary_resource",
                    "Resource is binary and cannot be decoded as UTF-8 text; use encoding='auto' or 'base64'."
            );
        }

        String resourceSha256 = Hashing.sha256(fullBytes);
        String detectedFormat = sniffFormat(fullBytes, text, loaded.decodedXmlOrTable());
        boolean returnAsText = !"base64".equals(encoding) && text != null;

        if (fullBytes.length > 0 && offset > fullBytes.length) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "offset_out_of_range");
            err.addProperty("message", "Requested offset " + offset + " exceeds resource total_bytes (" + fullBytes.length + ").");
            err.addProperty("path", loaded.path());
            err.addProperty("total_bytes", fullBytes.length);
            err.addProperty("requested_offset", offset);
            return McpTool.errorResult(err.get("message").getAsString(), err);
        }

        int start = Math.min(offset, fullBytes.length);
        int end = Math.min(fullBytes.length, start + maxBytes);
        byte[] slice = Arrays.copyOfRange(fullBytes, start, end);
        String pageSha256 = Hashing.sha256(slice);
        boolean hasMore = end < fullBytes.length;
        boolean truncated = start > 0 || hasMore;

        JsonObject structured = new JsonObject();
        structured.addProperty("path", loaded.path());
        structured.addProperty("type", loaded.type());
        structured.addProperty("detected_format", detectedFormat);
        structured.addProperty("decoded", loaded.decodedXmlOrTable());
        structured.addProperty("total_bytes", fullBytes.length);
        structured.addProperty("offset", start);
        structured.addProperty("page_bytes", slice.length);
        structured.addProperty("returned_bytes", slice.length);
        structured.addProperty("has_more", hasMore);
        structured.addProperty("truncated", truncated);
        if (hasMore) {
            structured.addProperty("next_offset", end);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        structured.addProperty("sha256", resourceSha256);
        structured.addProperty("resource_sha256", resourceSha256);
        structured.addProperty("sha256_scope", "full_resource");
        structured.addProperty("page_sha256", pageSha256);
        structured.addProperty("unchanged", false);

        if (ConditionalReadSupport.matches(ifSha256, resourceSha256)) {
            structured.addProperty("unchanged", true);
            structured.addProperty("page_bytes", 0);
            structured.addProperty("returned_bytes", 0);
            structured.addProperty("has_more", false);
            structured.addProperty("truncated", false);
            structured.add("next_offset", JsonNull.INSTANCE);
            structured.remove("page_sha256");
            return McpTool.successResult(
                    String.format("Resource %s is unchanged (resource_sha256=%s).", loaded.path(), resourceSha256),
                    structured
            );
        }

        if (returnAsText) {
            String textOut = (start == 0 && !hasMore)
                    ? text
                    : new String(slice, StandardCharsets.UTF_8);
            structured.addProperty("encoding", "text");
            structured.addProperty("content_text", textOut);
        } else {
            structured.addProperty("encoding", "base64");
            structured.addProperty("content_base64", Base64.getEncoder().encodeToString(slice));
        }

        return McpTool.successResult(
                String.format("Read resource %s (%d/%d bytes, offset=%d, encoding=%s, format=%s).",
                        loaded.path(),
                        slice.length,
                        fullBytes.length,
                        start,
                        structured.get("encoding").getAsString(),
                        detectedFormat),
                structured
        );
    }

    private static String sniffFormat(byte[] data, String decodedText, boolean decodedXml) {
        if (data == null || data.length == 0) {
            return "empty";
        }
        // ELF magic: 7F 'E' 'L' 'F'
        if (data.length >= 20 && data[0] == 0x7F && data[1] == 'E' && data[2] == 'L' && data[3] == 'F') {
            int elfClass = data[4] & 0xFF;
            return elfClass == 2 ? "elf64" : (elfClass == 1 ? "elf32" : "elf");
        }
        // MZ / PE header
        if (data.length >= 0x40 && data[0] == 'M' && data[1] == 'Z') {
            int peOffset = ByteBuffer.wrap(data, 0x3C, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (peOffset >= 0 && peOffset + 26 <= data.length
                    && data[peOffset] == 'P' && data[peOffset + 1] == 'E'
                    && data[peOffset + 2] == 0 && data[peOffset + 3] == 0) {
                int characteristics = ByteBuffer.wrap(data, peOffset + 22, 2).order(ByteOrder.LITTLE_ENDIAN).getShort() & 0xFFFF;
                int optMagic = ByteBuffer.wrap(data, peOffset + 24, 2).order(ByteOrder.LITTLE_ENDIAN).getShort() & 0xFFFF;
                boolean isDll = (characteristics & 0x2000) != 0;
                if (optMagic == 0x020B) {
                    return isDll ? "pe32+_dll" : "pe32+_exe";
                }
                if (optMagic == 0x010B) {
                    return isDll ? "pe32_dll" : "pe32_exe";
                }
                return isDll ? "pe_dll" : "pe_exe";
            }
            return "mz_executable";
        }
        // JVM classfile: CA FE BA BE
        if (data.length >= 4 && (data[0] & 0xFF) == 0xCA && (data[1] & 0xFF) == 0xFE
                && (data[2] & 0xFF) == 0xBA && (data[3] & 0xFF) == 0xBE) {
            return "jvm_class";
        }
        // Dalvik DEX / ODEX
        if (data.length >= 4 && data[0] == 'd' && data[1] == 'e' && (data[2] == 'x' || data[2] == 'y') && data[3] == '\n') {
            return "dex";
        }
        // ZIP / JAR / APK
        if (data.length >= 4 && data[0] == 'P' && data[1] == 'K' && data[2] == 3 && data[3] == 4) {
            return "zip_archive";
        }
        // PNG
        if (data.length >= 8 && (data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') {
            return "png";
        }
        if (decodedXml) {
            return "xml";
        }
        if (decodedText != null) {
            String trimmed = decodedText.stripLeading();
            if (trimmed.startsWith("<?xml") || trimmed.startsWith("<")) {
                return "xml";
            }
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                return "json";
            }
            return "utf8_text";
        }
        return "binary";
    }
}
