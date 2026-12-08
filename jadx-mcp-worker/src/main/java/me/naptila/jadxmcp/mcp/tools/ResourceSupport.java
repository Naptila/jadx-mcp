package me.naptila.jadxmcp.mcp.tools;

import jadx.api.ICodeInfo;
import jadx.api.JadxDecompiler;
import jadx.api.ResourceFile;
import jadx.api.ResourceType;
import jadx.core.xmlgen.ResContainer;
import jadx.zip.IZipEntry;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared helpers for enumerating, decoding, and reading JADX resources (including ARSC sub-entries).
 */
final class ResourceSupport {
    private ResourceSupport() {
    }

    record VirtualResourceEntry(
            String path,
            String originalPath,
            String type,
            boolean virtualArscEntry,
            long compressedSize,
            ResourceFile backingFile,
            ResContainer arscSubContainer
    ) {}

    record LoadedResourceContent(
            String path,
            String type,
            boolean decodedXmlOrTable,
            String textContent,
            byte[] binaryBytes
    ) {}

    static List<VirtualResourceEntry> collectEntries(JadxDecompiler decompiler, boolean expandArsc) {
        List<VirtualResourceEntry> entries = new ArrayList<>();
        for (ResourceFile rf : decompiler.getResources()) {
            ToolCancellation.checkCancelled();
            IZipEntry zipEntry = rf.getZipEntry();
            long size = zipEntry != null ? zipEntry.getUncompressedSize() : -1L;
            if (size < 0 && zipEntry != null) {
                size = zipEntry.getCompressedSize();
            }
            entries.add(new VirtualResourceEntry(
                    normalizePath(rf.getDeobfName()),
                    normalizePath(rf.getOriginalName()),
                    rf.getType().name(),
                    false,
                    size,
                    rf,
                    null
            ));

            if (expandArsc && rf.getType() == ResourceType.ARSC) {
                try {
                    ResContainer root = rf.loadContent();
                    if (root != null) {
                        collectArscSubEntries(rf, root, entries);
                    }
                } catch (Exception ignored) {
                    // Leave raw ARSC entry listed even if sub-table decoding fails.
                }
            }
        }
        return entries;
    }

    private static void collectArscSubEntries(ResourceFile parent,
                                              ResContainer container,
                                              List<VirtualResourceEntry> sink) {
        List<ResContainer> subs = container.getSubFiles();
        if (subs == null || subs.isEmpty()) {
            return;
        }
        for (ResContainer sub : subs) {
            ToolCancellation.checkCancelled();
            String subPath = normalizePath(sub.getFileName() != null ? sub.getFileName() : sub.getName());
            if (sub.getDataType() == ResContainer.DataType.TEXT
                    || sub.getDataType() == ResContainer.DataType.DECODED_DATA) {
                sink.add(new VirtualResourceEntry(
                        subPath,
                        subPath,
                        "ARSC_SUBFILE",
                        true,
                        -1L,
                        parent,
                        sub
                ));
            }
            collectArscSubEntries(parent, sub, sink);
        }
    }

    static LoadedResourceContent loadByPath(JadxDecompiler decompiler, String requestedPath) {
        String target = normalizePath(requestedPath);

        for (ResourceFile rf : decompiler.getResources()) {
            String deobf = normalizePath(rf.getDeobfName());
            String orig = normalizePath(rf.getOriginalName());
            if (target.equals(deobf) || target.equals(orig)) {
                return readResourceFile(rf, deobf);
            }
        }

        // Fall back to searching virtual ARSC subfiles (e.g. res/values/strings.xml).
        for (ResourceFile rf : decompiler.getResources()) {
            if (rf.getType() != ResourceType.ARSC) {
                continue;
            }
            ResContainer root = rf.loadContent();
            if (root != null) {
                ResContainer found = findSubContainer(root, target);
                if (found != null) {
                    return extractContainerContent(target, "ARSC_SUBFILE", found, null);
                }
            }
        }
        return null;
    }

    static ResourceFile findManifestFile(JadxDecompiler decompiler) {
        for (ResourceFile rf : decompiler.getResources()) {
            if (rf.getType() == ResourceType.MANIFEST
                    || "AndroidManifest.xml".equalsIgnoreCase(normalizePath(rf.getOriginalName()))
                    || "AndroidManifest.xml".equalsIgnoreCase(normalizePath(rf.getDeobfName()))) {
                return rf;
            }
        }
        return null;
    }

    static LoadedResourceContent readResourceFile(ResourceFile rf, String displayPath) {
        ResContainer container = null;
        try {
            container = rf.loadContent();
        } catch (Exception ignored) {
            // Fall back to raw zip entry bytes below.
        }
        if (container != null) {
            return extractContainerContent(displayPath, rf.getType().name(), container, rf);
        }
        byte[] raw = readRawZipBytes(rf);
        if (raw != null) {
            return new LoadedResourceContent(displayPath, rf.getType().name(), false, null, raw);
        }
        throw new IllegalStateException("Resource content could not be loaded: " + displayPath);
    }

    private static LoadedResourceContent extractContainerContent(String displayPath,
                                                                 String typeName,
                                                                 ResContainer container,
                                                                 ResourceFile backingFile) {
        ResContainer.DataType dataType = container.getDataType();
        if (dataType == ResContainer.DataType.TEXT || dataType == ResContainer.DataType.RES_TABLE) {
            ICodeInfo text = container.getText();
            if (text != null && text.getCodeStr() != null && !text.getCodeStr().isEmpty()) {
                return new LoadedResourceContent(displayPath, typeName, true, text.getCodeStr(), null);
            }
            if (dataType == ResContainer.DataType.RES_TABLE) {
                StringBuilder summary = new StringBuilder();
                summary.append("<!-- resources.arsc virtual subfiles (pass any path below to read_resource): -->\n");
                appendSubPaths(container, summary);
                return new LoadedResourceContent(displayPath, typeName, true, summary.toString(), null);
            }
        }
        if (dataType == ResContainer.DataType.DECODED_DATA && container.getDecodedData() != null) {
            return new LoadedResourceContent(displayPath, typeName, false, null, container.getDecodedData());
        }
        if (dataType == ResContainer.DataType.RES_LINK && container.getResLink() != null) {
            byte[] linkedBytes = readRawZipBytes(container.getResLink());
            if (linkedBytes != null) {
                return new LoadedResourceContent(displayPath, typeName, false, null, linkedBytes);
            }
        }
        if (backingFile != null) {
            byte[] raw = readRawZipBytes(backingFile);
            if (raw != null) {
                return new LoadedResourceContent(displayPath, typeName, false, null, raw);
            }
        }
        return new LoadedResourceContent(displayPath, typeName, true, "", null);
    }

    private static void appendSubPaths(ResContainer container, StringBuilder sb) {
        List<ResContainer> subs = container.getSubFiles();
        if (subs == null) {
            return;
        }
        for (ResContainer sub : subs) {
            String p = normalizePath(sub.getFileName() != null ? sub.getFileName() : sub.getName());
            if (sub.getDataType() == ResContainer.DataType.TEXT
                    || sub.getDataType() == ResContainer.DataType.DECODED_DATA) {
                sb.append(p).append('\n');
            }
            appendSubPaths(sub, sb);
        }
    }

    private static ResContainer findSubContainer(ResContainer container, String targetPath) {
        List<ResContainer> subs = container.getSubFiles();
        if (subs == null) {
            return null;
        }
        for (ResContainer sub : subs) {
            String fileName = sub.getFileName() != null ? normalizePath(sub.getFileName()) : null;
            String name = sub.getName() != null ? normalizePath(sub.getName()) : null;
            if (targetPath.equals(fileName) || targetPath.equals(name)) {
                return sub;
            }
            ResContainer nested = findSubContainer(sub, targetPath);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private static byte[] readRawZipBytes(ResourceFile rf) {
        IZipEntry entry = rf.getZipEntry();
        if (entry == null) {
            return null;
        }
        return entry.getBytes();
    }

    static String tryDecodeUtf8Text(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        for (byte b : bytes) {
            if (b == 0) {
                return null;
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ex) {
            return null;
        }
    }

    static String normalizePath(String path) {
        if (path == null) {
            return "";
        }
        String normalized = path.trim().replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }
}
