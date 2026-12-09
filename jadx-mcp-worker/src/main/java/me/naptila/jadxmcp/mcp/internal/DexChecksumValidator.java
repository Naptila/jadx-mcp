package me.naptila.jadxmcp.mcp.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.zip.Adler32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Enforces strict DEX Adler32 checksum validation when {@code verify_dex_checksum=true} so invalid
 * DEX inputs fail fast instead of being silently skipped by JADX's {@code DexFileLoader}.
 */
public final class DexChecksumValidator {
    private static final int STREAM_CHUNK = 65_536;
    private static final int SMALL_ZIP_ENTRY_PROBE_CAP = 256;

    private DexChecksumValidator() {
    }

    public static void validateStrict(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        byte[] prefix = readPrefix(file, 120);
        if (isDexMagic(prefix)) {
            verifyStandaloneDexFile(file, prefix);
            return;
        }
        if (isZipMagic(prefix) || hasZipExtension(file.getFileName().toString())) {
            verifyZipArchiveDexEntries(file);
        }
    }

    private static void verifyStandaloneDexFile(Path file, byte[] prefix) throws IOException {
        long actualFileLen = Files.size(file);
        if (actualFileLen < 36 || prefix.length < 36) {
            throw new IOException(String.format(
                    "dex_checksum_mismatch: truncated DEX header (%d bytes) in %s",
                    actualFileLen,
                    file
            ));
        }

        List<Long> subDexOffsets = new ArrayList<>(2);
        long headerSize = readU4LE(prefix, 36);
        if (prefix.length >= 120 && headerSize >= 120L) {
            long firstLen = readU4LE(prefix, 32);
            long containerSize = Math.min(readU4LE(prefix, 112), actualFileLen);
            try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
                long start = 0L;
                long end = firstLen;
                while (true) {
                    subDexOffsets.add(start);
                    start = end;
                    if (start >= containerSize) {
                        break;
                    }
                    if (start + 36L > actualFileLen) {
                        throw new IOException("dex_checksum_mismatch: truncated DEX v41 sub-DEX header in " + file);
                    }
                    byte[] subHdr = new byte[36];
                    raf.seek(start);
                    raf.readFully(subHdr);
                    long nextLen = readU4LE(subHdr, 32);
                    if (nextLen < 36L) {
                        throw new IOException("dex_checksum_mismatch: invalid DEX v41 sub-DEX length in " + file);
                    }
                    end = start + nextLen;
                }
            }
        } else {
            subDexOffsets.add(0L);
        }

        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            byte[] buf = new byte[STREAM_CHUNK];
            for (long offset : subDexOffsets) {
                if (offset + 36L > actualFileLen) {
                    throw new IOException("dex_checksum_mismatch: truncated DEX header in " + file);
                }
                byte[] hdr = new byte[36];
                raf.seek(offset);
                raf.readFully(hdr);
                long expectedChecksum = readU4LE(hdr, 8);
                long declaredLen = readU4LE(hdr, 32);
                if (declaredLen < 36L || offset + declaredLen > actualFileLen) {
                    throw new IOException(String.format(
                            "dex_checksum_mismatch: DEX declared file_size=%d exceeds available size=%d in %s",
                            declaredLen,
                            actualFileLen - offset,
                            file
                    ));
                }
                Adler32 adler = new Adler32();
                raf.seek(offset + 12L);
                long remaining = declaredLen - 12L;
                while (remaining > 0L) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    int r = raf.read(buf, 0, toRead);
                    if (r < 0) {
                        throw new IOException("dex_checksum_mismatch: unexpected EOF reading " + file);
                    }
                    adler.update(buf, 0, r);
                    remaining -= r;
                }
                long calculated = adler.getValue() & 0xFFFF_FFFFL;
                if (calculated != expectedChecksum) {
                    throw new IOException(String.format(
                            "dex_checksum_mismatch: bad DEX Adler32 checksum in %s (calculated=0x%08x, expected=0x%08x)",
                            file,
                            calculated,
                            expectedChecksum
                    ));
                }
            }
        }
    }

    private static void verifyZipArchiveDexEntries(Path archive) throws IOException {
        try (ZipFile zf = new ZipFile(archive.toFile())) {
            boolean probeNonDexNames = zf.size() <= SMALL_ZIP_ENTRY_PROBE_CAP;
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                boolean namedDex = name.toLowerCase(Locale.ROOT).endsWith(".dex");
                if (!namedDex && !probeNonDexNames) {
                    continue;
                }
                verifySingleZipEntryIfDex(zf, entry, archive + "!/" + name, namedDex);
            }
        } catch (IOException ex) {
            if (ex.getMessage() != null && ex.getMessage().startsWith("dex_checksum_mismatch:")) {
                throw ex;
            }
            // Ignore non-ZIP files carrying misleading extensions; JADX plugins handle their own formats.
        }
    }

    private static void verifySingleZipEntryIfDex(ZipFile zf,
                                                  ZipEntry entry,
                                                  String label,
                                                  boolean namedDex) throws IOException {
        try (InputStream in = zf.getInputStream(entry)) {
            byte[] header = readNBytes(in, 120);
            if (!isDexMagic(header)) {
                return;
            }
            if (header.length < 36) {
                throw new IOException("dex_checksum_mismatch: truncated DEX entry header in " + label);
            }
            long headerSize = header.length >= 40 ? readU4LE(header, 36) : 0L;
            if (header.length >= 120 && headerSize >= 120L) {
                // DEX v41 multi-container inside ZIP entry: buffer entry bytes to check sub-DEX headers.
                byte[] rest = in.readAllBytes();
                byte[] all = new byte[header.length + rest.length];
                System.arraycopy(header, 0, all, 0, header.length);
                System.arraycopy(rest, 0, all, header.length, rest.length);
                verifyInMemoryDexV41(all, label);
                return;
            }

            long expectedChecksum = readU4LE(header, 8);
            long declaredLen = readU4LE(header, 32);
            if (declaredLen < 36L) {
                throw new IOException("dex_checksum_mismatch: invalid DEX file_size=" + declaredLen + " in " + label);
            }

            Adler32 adler = new Adler32();
            int initialPayload = (int) Math.min(header.length - 12, declaredLen - 12L);
            adler.update(header, 12, initialPayload);
            long remaining = (declaredLen - 12L) - initialPayload;
            byte[] buf = new byte[STREAM_CHUNK];
            while (remaining > 0L) {
                int toRead = (int) Math.min(buf.length, remaining);
                int r = in.read(buf, 0, toRead);
                if (r < 0) {
                    throw new IOException(String.format(
                            "dex_checksum_mismatch: truncated DEX entry %s (declared file_size=%d)",
                            label,
                            declaredLen
                    ));
                }
                adler.update(buf, 0, r);
                remaining -= r;
            }
            long calculated = adler.getValue() & 0xFFFF_FFFFL;
            if (calculated != expectedChecksum) {
                throw new IOException(String.format(
                        "dex_checksum_mismatch: bad DEX Adler32 checksum in %s (calculated=0x%08x, expected=0x%08x)",
                        label,
                        calculated,
                        expectedChecksum
                ));
            }
        }
    }

    private static void verifyInMemoryDexV41(byte[] content, String label) throws IOException {
        long firstLen = readU4LE(content, 32);
        long limit = Math.min(readU4LE(content, 112), content.length);
        long start = 0L;
        long end = firstLen;
        while (true) {
            if (start + 36L > content.length) {
                throw new IOException("dex_checksum_mismatch: truncated DEX v41 sub-DEX header in " + label);
            }
            int off = (int) start;
            long expected = readU4LE(content, off + 8);
            long len = readU4LE(content, off + 32);
            if (len < 36L || start + len > content.length) {
                throw new IOException("dex_checksum_mismatch: truncated DEX v41 sub-DEX body in " + label);
            }
            Adler32 adler = new Adler32();
            adler.update(content, off + 12, (int) (len - 12L));
            long calculated = adler.getValue() & 0xFFFF_FFFFL;
            if (calculated != expected) {
                throw new IOException(String.format(
                        "dex_checksum_mismatch: bad DEX Adler32 checksum in %s@0x%x (calculated=0x%08x, expected=0x%08x)",
                        label,
                        off,
                        calculated,
                        expected
                ));
            }
            start = end;
            if (start >= limit) {
                break;
            }
            if (start + 36L > content.length) {
                throw new IOException("dex_checksum_mismatch: truncated DEX v41 sub-DEX header in " + label);
            }
            end = start + readU4LE(content, (int) start + 32);
        }
    }

    private static byte[] readPrefix(Path file, int maxBytes) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return readNBytes(in, maxBytes);
        }
    }

    private static byte[] readNBytes(InputStream in, int maxBytes) throws IOException {
        byte[] buf = new byte[maxBytes];
        int total = 0;
        while (total < maxBytes) {
            int r = in.read(buf, total, maxBytes - total);
            if (r < 0) {
                break;
            }
            total += r;
        }
        if (total == maxBytes) {
            return buf;
        }
        byte[] trimmed = new byte[total];
        System.arraycopy(buf, 0, trimmed, 0, total);
        return trimmed;
    }

    private static boolean isDexMagic(byte[] bytes) {
        return bytes != null
                && bytes.length >= 4
                && bytes[0] == 'd'
                && bytes[1] == 'e'
                && bytes[2] == 'x'
                && bytes[3] == '\n';
    }

    private static boolean isZipMagic(byte[] bytes) {
        return bytes != null
                && bytes.length >= 4
                && bytes[0] == 'P'
                && bytes[1] == 'K'
                && bytes[2] == 0x03
                && bytes[3] == 0x04;
    }

    private static boolean hasZipExtension(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        return low.endsWith(".apk")
                || low.endsWith(".zip")
                || low.endsWith(".jar")
                || low.endsWith(".aar")
                || low.endsWith(".aab")
                || low.endsWith(".xapk")
                || low.endsWith(".apks")
                || low.endsWith(".apkm");
    }

    private static long readU4LE(byte[] buf, int offset) {
        return ((long) (buf[offset] & 0xFF))
                | ((long) (buf[offset + 1] & 0xFF) << 8)
                | ((long) (buf[offset + 2] & 0xFF) << 16)
                | ((long) (buf[offset + 3] & 0xFF) << 24);
    }
}
