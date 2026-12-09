package me.naptila.jadxmcp.mcp.util;

import jadx.api.JavaClass;
import jadx.api.plugins.input.data.IClassData;
import jadx.api.plugins.input.data.ICodeReader;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.InsnNode;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.JadxSessionContext.PoisonClassRecord;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Crash-proof bytecode instruction offset resolver for {@code get_class_smali} and {@code comment_node}.
 *
 * <p>Whenever JADX {@link MethodNode} instructions are unloaded/unavailable or the declaring class is marked as a
 * poison class, this utility falls back to scanning raw JVM {@code .class} {@code Code}-attribute opcodes directly
 * without allocating switch payload arrays, mutating JADX's shared {@code DataReader}, or invoking
 * {@code JavaCodeReader} / {@code ClassNode} reloads.
 */
public final class JvmBytecodeOffsetScanner {
    public static final int DEFAULT_MAX_SAMPLED_OFFSETS = 512;

    private static final int CLASS_MAGIC = 0xCAFEBABE;
    private static final int OPCODE_TABLESWITCH = 0xAA;
    private static final int OPCODE_LOOKUPSWITCH = 0xAB;
    private static final int OPCODE_WIDE = 0xC4;
    private static final int OPCODE_IINC = 0x84;
    private static final int OPCODE_RET = 0xA9;

    /**
     * Fixed byte lengths for JVM opcodes {@code 0x00..0xFF}:
     * {@code > 0} = exact instruction width in bytes, {@code 0} = variable-width ({@code wide}, {@code tableswitch},
     * {@code lookupswitch}), {@code -1} = undefined/reserved opcode.
     */
    private static final byte[] FIXED_OPCODE_LENGTHS = buildFixedOpcodeLengths();

    private JvmBytecodeOffsetScanner() {
    }

    public static MethodOffsetScan scanForMetadata(JadxSessionContext session,
                                                   JavaClass cls,
                                                   MethodNode mthNode,
                                                   int maxSampledOffsets) {
        return scanForMetadata(session, cls, mthNode, 0, maxSampledOffsets);
    }

    public static MethodOffsetScan scanForMetadata(JadxSessionContext session,
                                                   JavaClass cls,
                                                   MethodNode mthNode,
                                                   int offsetsStartIndex,
                                                   int maxSampledOffsets) {
        return scanMethodInternal(
                session,
                cls,
                mthNode,
                Math.max(0, offsetsStartIndex),
                Math.max(0, maxSampledOffsets),
                -1
        );
    }

    public static MethodOffsetScan probeTargetOffset(JadxSessionContext session,
                                                     JavaClass cls,
                                                     MethodNode mthNode,
                                                     int targetOffset) {
        return scanMethodInternal(session, cls, mthNode, 0, 0, targetOffset);
    }

    private static MethodOffsetScan scanMethodInternal(JadxSessionContext session,
                                                       JavaClass cls,
                                                       MethodNode mthNode,
                                                       int offsetsStartIndex,
                                                       int maxSampledOffsets,
                                                       int probeTargetOffset) {
        if (mthNode == null || mthNode.isNoCode()) {
            return null;
        }
        ClassNode ownerNode = mthNode.getParentClass() != null ? mthNode.getParentClass() : cls.getClassNode();
        boolean poisoned = isClassPoisoned(session, cls, ownerNode);
        InsnNode[] loadedInsns = mthNode.getInstructions();
        boolean insnsUnloaded = loadedInsns == null || loadedInsns.length == 0;
        ICodeReader reader = mthNode.getCodeReader();

        if (!poisoned && !insnsUnloaded && reader != null) {
            MethodOffsetScan readerScan = scanViaCodeReader(
                    reader,
                    offsetsStartIndex,
                    maxSampledOffsets,
                    probeTargetOffset
            );
            if (readerScan != null && readerScan.hasInstructionOffsets()) {
                return readerScan;
            }
        }

        byte[] classBytes = extractJvmClassBytes(session, ownerNode);
        if (classBytes == null && ownerNode != cls.getClassNode()) {
            classBytes = extractJvmClassBytes(session, cls.getClassNode());
        }
        if (classBytes != null) {
            MethodInfo info = mthNode.getMethodInfo();
            String rawMethodName = info.getName();
            String jvmDescriptor = extractJvmDescriptor(info.getShortId());
            int hintCodeOffset = reader != null ? safeCodeOffset(reader) : -1;
            MethodOffsetScan rawScan = scanRawClassBytes(
                    classBytes,
                    rawMethodName,
                    jvmDescriptor,
                    hintCodeOffset,
                    offsetsStartIndex,
                    maxSampledOffsets,
                    probeTargetOffset
            );
            if (rawScan != null) {
                return rawScan;
            }
        }

        if (reader != null) {
            if (!isBytecodeDecodePoison(session, cls, ownerNode)) {
                MethodOffsetScan dexReaderScan = scanViaCodeReader(
                        reader,
                        offsetsStartIndex,
                        maxSampledOffsets,
                        probeTargetOffset
                );
                if (dexReaderScan != null) {
                    return dexReaderScan;
                }
            }
            int units = safeUnitsCount(reader);
            if (units > 0) {
                return new MethodOffsetScan(units, 0, -1, List.of(), false, false, -1, false);
            }
        }
        return null;
    }

    /**
     * Parses a raw JVM {@code .class} file buffer, locates the target method's {@code Code} attribute by
     * {@code (rawMethodName, jvmDescriptor)} (with {@code hintCodeOffset} verification fallback), and linearly scans
     * its bytecode opcode offsets without allocating switch arrays.
     */
    public static MethodOffsetScan scanRawClassBytes(byte[] classBytes,
                                                     String rawMethodName,
                                                     String jvmDescriptor,
                                                     int hintCodeOffset,
                                                     int maxSampledOffsets,
                                                     int probeTargetOffset) {
        return scanRawClassBytes(
                classBytes,
                rawMethodName,
                jvmDescriptor,
                hintCodeOffset,
                0,
                maxSampledOffsets,
                probeTargetOffset
        );
    }

    public static MethodOffsetScan scanRawClassBytes(byte[] classBytes,
                                                     String rawMethodName,
                                                     String jvmDescriptor,
                                                     int hintCodeOffset,
                                                     int offsetsStartIndex,
                                                     int maxSampledOffsets,
                                                     int probeTargetOffset) {
        if (!isValidClassHeader(classBytes)) {
            return null;
        }
        int cpCount = readU2(classBytes, 8);
        if (cpCount < 1) {
            return null;
        }

        int[] utf8Starts = new int[cpCount];
        int[] utf8Lengths = new int[cpCount];
        Arrays.fill(utf8Starts, -1);

        int cursor = 10;
        int cpIndex = 1;
        while (cpIndex < cpCount) {
            if (cursor >= classBytes.length) {
                return null;
            }
            int tag = classBytes[cursor++] & 0xFF;
            switch (tag) {
                case 1 -> { // CONSTANT_Utf8
                    if (cursor + 2 > classBytes.length) {
                        return null;
                    }
                    int len = readU2(classBytes, cursor);
                    cursor += 2;
                    if (cursor + len > classBytes.length) {
                        return null;
                    }
                    utf8Starts[cpIndex] = cursor;
                    utf8Lengths[cpIndex] = len;
                    cursor += len;
                    cpIndex++;
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> {
                    if (cursor + 4 > classBytes.length) {
                        return null;
                    }
                    cursor += 4;
                    cpIndex++;
                }
                case 5, 6 -> { // CONSTANT_Long / CONSTANT_Double occupy two constant-pool slots
                    if (cursor + 8 > classBytes.length) {
                        return null;
                    }
                    cursor += 8;
                    cpIndex += 2;
                }
                case 7, 8, 16, 19, 20 -> {
                    if (cursor + 2 > classBytes.length) {
                        return null;
                    }
                    cursor += 2;
                    cpIndex++;
                }
                case 15 -> { // CONSTANT_MethodHandle
                    if (cursor + 3 > classBytes.length) {
                        return null;
                    }
                    cursor += 3;
                    cpIndex++;
                }
                default -> {
                    return null;
                }
            }
        }

        // access_flags (2) + this_class (2) + super_class (2) + interfaces_count (2)
        if (cursor + 8 > classBytes.length) {
            return null;
        }
        int interfacesCount = readU2(classBytes, cursor + 6);
        cursor += 8;
        long interfacesBytes = (long) interfacesCount * 2L;
        if (cursor + interfacesBytes > classBytes.length) {
            return null;
        }
        cursor += (int) interfacesBytes;

        // Skip fields[]
        if (cursor + 2 > classBytes.length) {
            return null;
        }
        int fieldsCount = readU2(classBytes, cursor);
        cursor += 2;
        for (int i = 0; i < fieldsCount; i++) {
            if (cursor + 8 > classBytes.length) {
                return null;
            }
            int attrsCount = readU2(classBytes, cursor + 6);
            cursor += 8;
            cursor = skipAttributes(classBytes, cursor, attrsCount);
            if (cursor < 0) {
                return null;
            }
        }

        // Scan methods[]
        if (cursor + 2 > classBytes.length) {
            return null;
        }
        int methodsCount = readU2(classBytes, cursor);
        cursor += 2;
        for (int i = 0; i < methodsCount; i++) {
            if (cursor + 8 > classBytes.length) {
                return null;
            }
            int nameIdx = readU2(classBytes, cursor + 2);
            int descIdx = readU2(classBytes, cursor + 4);
            int attrsCount = readU2(classBytes, cursor + 6);
            cursor += 8;

            boolean matched = rawMethodName != null
                    && jvmDescriptor != null
                    && utf8Equals(classBytes, utf8Starts, utf8Lengths, nameIdx, rawMethodName)
                    && utf8Equals(classBytes, utf8Starts, utf8Lengths, descIdx, jvmDescriptor);

            if (!matched) {
                cursor = skipAttributes(classBytes, cursor, attrsCount);
                if (cursor < 0) {
                    return null;
                }
                continue;
            }

            for (int a = 0; a < attrsCount; a++) {
                if (cursor + 6 > classBytes.length) {
                    return null;
                }
                int attrNameIdx = readU2(classBytes, cursor);
                long attrLen = readU4Unsigned(classBytes, cursor + 2);
                int attrBodyStart = cursor + 6;
                if (attrBodyStart + attrLen > classBytes.length) {
                    return null;
                }
                if (isAsciiCodeUtf8(classBytes, utf8Starts, utf8Lengths, attrNameIdx)) {
                    return scanCodeAttributeBody(
                            classBytes,
                            attrBodyStart,
                            attrLen,
                            offsetsStartIndex,
                            maxSampledOffsets,
                            probeTargetOffset
                    );
                }
                cursor = attrBodyStart + (int) attrLen;
            }
            return null;
        }

        // Secondary fallback via verified ICodeReader hintCodeOffset if descriptor normalization differed.
        if (hintCodeOffset >= 6 && hintCodeOffset + 8 <= classBytes.length) {
            int attrNameIdx = readU2(classBytes, hintCodeOffset - 6);
            long attrLen = readU4Unsigned(classBytes, hintCodeOffset - 4);
            if (isAsciiCodeUtf8(classBytes, utf8Starts, utf8Lengths, attrNameIdx)
                    && hintCodeOffset + attrLen <= classBytes.length) {
                return scanCodeAttributeBody(
                        classBytes,
                        hintCodeOffset,
                        attrLen,
                        offsetsStartIndex,
                        maxSampledOffsets,
                        probeTargetOffset
                );
            }
        }
        return null;
    }

    /**
     * Scans a JVM {@code Code_attribute} body starting at {@code max_stack} ({@code codeAttrBodyStart}):
     * {@code u2 max_stack; u2 max_locals; u4 code_length; u1 code[code_length]; ...}.
     */
    public static MethodOffsetScan scanCodeAttributeBody(byte[] bytes,
                                                         int codeAttrBodyStart,
                                                         long attrLen,
                                                         int maxSampledOffsets,
                                                         int probeTargetOffset) {
        return scanCodeAttributeBody(bytes, codeAttrBodyStart, attrLen, 0, maxSampledOffsets, probeTargetOffset);
    }

    public static MethodOffsetScan scanCodeAttributeBody(byte[] bytes,
                                                         int codeAttrBodyStart,
                                                         long attrLen,
                                                         int offsetsStartIndex,
                                                         int maxSampledOffsets,
                                                         int probeTargetOffset) {
        if (bytes == null || codeAttrBodyStart < 0 || attrLen < 8 || codeAttrBodyStart + attrLen > bytes.length) {
            return null;
        }
        long rawCodeLen = readU4Unsigned(bytes, codeAttrBodyStart + 4);
        int codeStart = codeAttrBodyStart + 8;
        if (rawCodeLen <= 0 || rawCodeLen > attrLen - 8 || codeStart + rawCodeLen > bytes.length) {
            return null;
        }
        int codeLen = (int) rawCodeLen;
        return scanJvmInstructionBytes(bytes, codeStart, codeLen, offsetsStartIndex, maxSampledOffsets, probeTargetOffset);
    }

    /**
     * Linearly scans raw JVM bytecode instruction bytes {@code bytes[codeStart .. codeStart + codeLen)}
     * without allocating switch jump tables.
     */
    public static MethodOffsetScan scanJvmInstructionBytes(byte[] bytes,
                                                           int codeStart,
                                                           int codeLen,
                                                           int maxSampledOffsets,
                                                           int probeTargetOffset) {
        return scanJvmInstructionBytes(bytes, codeStart, codeLen, 0, maxSampledOffsets, probeTargetOffset);
    }

    public static MethodOffsetScan scanJvmInstructionBytes(byte[] bytes,
                                                           int codeStart,
                                                           int codeLen,
                                                           int offsetsStartIndex,
                                                           int maxSampledOffsets,
                                                           int probeTargetOffset) {
        if (bytes == null || codeStart < 0 || codeLen <= 0 || (long) codeStart + (long) codeLen > bytes.length) {
            return null;
        }
        int startIdx = Math.max(0, offsetsStartIndex);
        int cap = Math.max(0, maxSampledOffsets);
        List<Integer> sampled = cap > 0 ? new ArrayList<>(Math.min(cap, 64)) : List.of();
        int insnCount = 0;
        int maxOffset = -1;
        boolean exactMatch = false;
        int nearestOffset = -1;
        int nearestDist = Integer.MAX_VALUE;

        int pc = 0;
        while (pc < codeLen) {
            int step = computeInstructionLength(bytes, codeStart, codeLen, pc);
            if (step <= 0) {
                // Malformed or truncated instruction stream: keep code_units_count for bounds checks, omit corrupt offsets.
                return new MethodOffsetScan(codeLen, 0, -1, List.of(), false, false, -1, true);
            }
            int currentIdx = insnCount;
            insnCount++;
            maxOffset = pc;
            if (cap > 0 && currentIdx >= startIdx && sampled.size() < cap) {
                sampled.add(pc);
            }
            if (probeTargetOffset >= 0) {
                if (pc == probeTargetOffset) {
                    exactMatch = true;
                    nearestOffset = pc;
                    nearestDist = 0;
                } else if (!exactMatch) {
                    int dist = Math.abs(pc - probeTargetOffset);
                    if (dist < nearestDist) {
                        nearestDist = dist;
                        nearestOffset = pc;
                    }
                }
            }
            pc += step;
        }

        if (pc != codeLen) {
            return new MethodOffsetScan(codeLen, 0, -1, List.of(), false, false, -1, true);
        }
        List<Integer> immutableSampled = sampled.isEmpty() ? List.of() : Collections.unmodifiableList(sampled);
        boolean hasMoreAfterSlice = Math.min(startIdx, insnCount) + immutableSampled.size() < insnCount;
        return new MethodOffsetScan(
                codeLen,
                insnCount,
                maxOffset,
                immutableSampled,
                hasMoreAfterSlice,
                exactMatch,
                nearestOffset,
                true
        );
    }

    public static int computeInstructionLength(byte[] bytes, int codeStart, int codeLen, int pc) {
        int remaining = codeLen - pc;
        if (remaining <= 0) {
            return -1;
        }
        int opcode = bytes[codeStart + pc] & 0xFF;
        int fixed = FIXED_OPCODE_LENGTHS[opcode];
        if (fixed > 0) {
            return fixed <= remaining ? fixed : -1;
        }
        if (fixed < 0) {
            return -1;
        }
        return switch (opcode) {
            case OPCODE_WIDE -> {
                if (remaining < 2) {
                    yield -1;
                }
                int sub = bytes[codeStart + pc + 1] & 0xFF;
                if (sub == OPCODE_IINC) {
                    yield remaining >= 6 ? 6 : -1;
                }
                if ((sub >= 0x15 && sub <= 0x19)
                        || (sub >= 0x36 && sub <= 0x3A)
                        || sub == OPCODE_RET) {
                    yield remaining >= 4 ? 4 : -1;
                }
                yield -1;
            }
            case OPCODE_TABLESWITCH -> {
                int pad = 3 - (pc & 3);
                int headerLen = 1 + pad + 12;
                if (remaining < headerLen) {
                    yield -1;
                }
                int base = codeStart + pc + 1 + pad;
                int low = readS4(bytes, base + 4);
                int high = readS4(bytes, base + 8);
                long count = (long) high - (long) low + 1L;
                int afterHeaderRemaining = remaining - headerLen;
                if (count <= 0L || count > (afterHeaderRemaining / 4)) {
                    yield -1;
                }
                yield headerLen + (int) (count * 4L);
            }
            case OPCODE_LOOKUPSWITCH -> {
                int pad = 3 - (pc & 3);
                int headerLen = 1 + pad + 8;
                if (remaining < headerLen) {
                    yield -1;
                }
                int base = codeStart + pc + 1 + pad;
                int npairs = readS4(bytes, base + 4);
                int afterHeaderRemaining = remaining - headerLen;
                if (npairs < 0 || (long) npairs > (afterHeaderRemaining / 8)) {
                    yield -1;
                }
                yield headerLen + (npairs * 8);
            }
            default -> -1;
        };
    }

    private static MethodOffsetScan scanViaCodeReader(ICodeReader reader,
                                                      int offsetsStartIndex,
                                                      int maxSampledOffsets,
                                                      int probeTargetOffset) {
        int unitsCount = safeUnitsCount(reader);
        int startIdx = Math.max(0, offsetsStartIndex);
        int cap = Math.max(0, maxSampledOffsets);
        List<Integer> sampled = cap > 0 ? new ArrayList<>(Math.min(cap, 64)) : List.of();
        int[] stats = {0, -1, 0, -1, Integer.MAX_VALUE};
        try {
            reader.copy().visitInstructions(insn -> {
                if (insn == null) {
                    return;
                }
                int off = insn.getOffset();
                if (off < 0) {
                    return;
                }
                int currentIdx = stats[0];
                stats[0]++;
                if (off > stats[1]) {
                    stats[1] = off;
                }
                if (cap > 0 && currentIdx >= startIdx && sampled.size() < cap) {
                    sampled.add(off);
                }
                if (probeTargetOffset >= 0) {
                    if (off == probeTargetOffset) {
                        stats[2] = 1;
                        stats[3] = off;
                        stats[4] = 0;
                    } else if (stats[2] == 0) {
                        int dist = Math.abs(off - probeTargetOffset);
                        if (dist < stats[4]) {
                            stats[4] = dist;
                            stats[3] = off;
                        }
                    }
                }
            });
            List<Integer> immutableSampled = sampled.isEmpty() ? List.of() : Collections.unmodifiableList(sampled);
            boolean hasMoreAfterSlice = Math.min(startIdx, stats[0]) + immutableSampled.size() < stats[0];
            return new MethodOffsetScan(
                    unitsCount,
                    stats[0],
                    stats[1],
                    immutableSampled,
                    hasMoreAfterSlice,
                    stats[2] == 1,
                    stats[3],
                    false
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static byte[] extractJvmClassBytes(JadxSessionContext session, ClassNode clsNode) {
        if (clsNode == null) {
            return null;
        }
        IClassData clsData = clsNode.getClsData();
        if (clsData != null) {
            byte[] reflected = extractBytesFromJavaClassData(clsData);
            if (isValidClassHeader(reflected)) {
                return reflected;
            }
        }
        return loadClassBytesFromInputs(session, clsNode, clsData);
    }

    private static byte[] extractBytesFromJavaClassData(IClassData clsData) {
        try {
            Method getClsReader = clsData.getClass().getMethod("getClsReader");
            Object clsReader = getClsReader.invoke(clsData);
            if (clsReader != null) {
                Method getData = clsReader.getClass().getMethod("getData");
                Object raw = getData.invoke(clsReader);
                if (raw instanceof byte[] bytes) {
                    return bytes;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Fall through to DataReader / archive lookup.
        }
        try {
            Method getData = clsData.getClass().getMethod("getData");
            Object dataReader = getData.invoke(clsData);
            if (dataReader != null) {
                Method getBytes = dataReader.getClass().getMethod("getBytes");
                Object raw = getBytes.invoke(dataReader);
                if (raw instanceof byte[] bytes) {
                    return bytes;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Not a jadx-java-input JavaClassData instance (e.g. Dalvik DexClassData).
        }
        return null;
    }

    private static byte[] loadClassBytesFromInputs(JadxSessionContext session,
                                                   ClassNode clsNode,
                                                   IClassData clsData) {
        if (session == null || session.loadedBinaryPaths() == null) {
            return null;
        }
        String internalName = null;
        if (clsData != null) {
            String desc = clsData.getType();
            if (desc != null && desc.length() > 2 && desc.charAt(0) == 'L' && desc.charAt(desc.length() - 1) == ';') {
                internalName = desc.substring(1, desc.length() - 1);
            }
        }
        if (internalName == null || internalName.isBlank()) {
            internalName = clsNode.getClassInfo().getRawName().replace('.', '/');
        }
        String entryName = internalName + ".class";

        for (Path input : session.loadedBinaryPaths()) {
            if (input == null || !Files.isRegularFile(input)) {
                continue;
            }
            String lower = input.getFileName().toString().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".class")) {
                try {
                    byte[] bytes = Files.readAllBytes(input);
                    if (isValidClassHeader(bytes)) {
                        return bytes;
                    }
                } catch (IOException ignored) {
                    // Continue searching remaining inputs.
                }
            } else if (lower.endsWith(".jar") || lower.endsWith(".zip") || lower.endsWith(".war")) {
                try (ZipFile zf = new ZipFile(input.toFile())) {
                    ZipEntry entry = zf.getEntry(entryName);
                    if (entry != null && !entry.isDirectory() && entry.getSize() <= 32L * 1024L * 1024L) {
                        try (InputStream in = zf.getInputStream(entry)) {
                            byte[] bytes = in.readAllBytes();
                            if (isValidClassHeader(bytes)) {
                                return bytes;
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // Continue searching remaining inputs.
                }
            }
        }
        return null;
    }

    private static boolean isClassPoisoned(JadxSessionContext session, JavaClass cls, ClassNode ownerNode) {
        return findPoisonRecord(session, cls, ownerNode) != null;
    }

    private static boolean isBytecodeDecodePoison(JadxSessionContext session, JavaClass cls, ClassNode ownerNode) {
        PoisonClassRecord rec = findPoisonRecord(session, cls, ownerNode);
        return rec != null && "bytecode_decode_oom".equals(rec.failureKind());
    }

    public static PoisonClassRecord findPoisonRecord(JadxSessionContext session, JavaClass cls, ClassNode ownerNode) {
        if (session == null) {
            return null;
        }
        if (ownerNode != null) {
            PoisonClassRecord rec = session.getPoisonClass(ownerNode.getClassInfo().getRawName());
            if (rec != null) {
                return rec;
            }
            ClassNode topOwner = ownerNode.getTopParentClass();
            if (topOwner != null) {
                rec = session.getPoisonClass(topOwner.getClassInfo().getRawName());
                if (rec != null) {
                    return rec;
                }
            }
        }
        if (cls != null) {
            PoisonClassRecord rec = session.getPoisonClass(cls.getRawName());
            if (rec != null) {
                return rec;
            }
            JavaClass top = cls.getTopParentClass();
            if (top != null) {
                return session.getPoisonClass(top.getRawName());
            }
        }
        return null;
    }

    public static String extractJvmDescriptor(String shortId) {
        if (shortId == null) {
            return null;
        }
        int paren = shortId.indexOf('(');
        return paren >= 0 ? shortId.substring(paren) : null;
    }

    private static int safeUnitsCount(ICodeReader reader) {
        try {
            return reader.getUnitsCount();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public static int safeCodeOffset(ICodeReader reader) {
        try {
            return reader.getCodeOffset();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static int skipAttributes(byte[] bytes, int start, int attrsCount) {
        int cursor = start;
        for (int i = 0; i < attrsCount; i++) {
            if (cursor + 6 > bytes.length) {
                return -1;
            }
            long attrLen = readU4Unsigned(bytes, cursor + 2);
            long next = (long) cursor + 6L + attrLen;
            if (next > bytes.length) {
                return -1;
            }
            cursor = (int) next;
        }
        return cursor;
    }

    private static boolean isAsciiCodeUtf8(byte[] bytes, int[] utf8Starts, int[] utf8Lengths, int cpIdx) {
        if (cpIdx <= 0 || cpIdx >= utf8Starts.length) {
            return false;
        }
        int start = utf8Starts[cpIdx];
        int len = utf8Lengths[cpIdx];
        return start >= 0
                && len == 4
                && bytes[start] == 'C'
                && bytes[start + 1] == 'o'
                && bytes[start + 2] == 'd'
                && bytes[start + 3] == 'e';
    }

    private static boolean utf8Equals(byte[] bytes,
                                      int[] utf8Starts,
                                      int[] utf8Lengths,
                                      int cpIdx,
                                      String expected) {
        if (expected == null || cpIdx <= 0 || cpIdx >= utf8Starts.length) {
            return false;
        }
        int start = utf8Starts[cpIdx];
        if (start < 0) {
            return false;
        }
        int len = utf8Lengths[cpIdx];
        if (isPureAscii(bytes, start, len)) {
            if (expected.length() != len) {
                return false;
            }
            for (int i = 0; i < len; i++) {
                if (expected.charAt(i) != (char) (bytes[start + i] & 0x7F)) {
                    return false;
                }
            }
            return true;
        }
        String decoded = decodeModifiedUtf8(bytes, start, len);
        return expected.equals(decoded);
    }

    private static boolean isPureAscii(byte[] bytes, int start, int len) {
        int end = start + len;
        for (int i = start; i < end; i++) {
            if ((bytes[i] & 0x80) != 0) {
                return false;
            }
        }
        return true;
    }

    private static String decodeModifiedUtf8(byte[] bytes, int start, int len) {
        int end = start + len;
        StringBuilder sb = new StringBuilder(len);
        int i = start;
        while (i < end) {
            int x = bytes[i] & 0xFF;
            if ((x & 0x80) == 0) {
                sb.append((char) x);
                i++;
            } else if ((x & 0xE0) == 0xC0 && i + 1 < end) {
                int y = bytes[i + 1] & 0xFF;
                sb.append((char) (((x & 0x1F) << 6) | (y & 0x3F)));
                i += 2;
            } else if ((x & 0xF0) == 0xE0 && i + 2 < end) {
                int y = bytes[i + 1] & 0xFF;
                int z = bytes[i + 2] & 0xFF;
                sb.append((char) (((x & 0x0F) << 12) | ((y & 0x3F) << 6) | (z & 0x3F)));
                i += 3;
            } else if ((x & 0xF8) == 0xF0 && i + 3 < end) {
                int y = bytes[i + 1] & 0xFF;
                int z = bytes[i + 2] & 0xFF;
                int w = bytes[i + 3] & 0xFF;
                int cp = ((x & 0x07) << 18) | ((y & 0x3F) << 12) | ((z & 0x3F) << 6) | (w & 0x3F);
                if (Character.isValidCodePoint(cp)) {
                    sb.appendCodePoint(cp);
                } else {
                    sb.append('\uFFFD');
                }
                i += 4;
            } else {
                return new String(bytes, start, len, StandardCharsets.UTF_8);
            }
        }
        return sb.toString();
    }

    private static boolean isValidClassHeader(byte[] bytes) {
        return bytes != null && bytes.length >= 10 && readS4(bytes, 0) == CLASS_MAGIC;
    }

    private static int readU2(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
    }

    private static int readS4(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24)
                | ((bytes[offset + 1] & 0xFF) << 16)
                | ((bytes[offset + 2] & 0xFF) << 8)
                | (bytes[offset + 3] & 0xFF);
    }

    private static long readU4Unsigned(byte[] bytes, int offset) {
        return Integer.toUnsignedLong(readS4(bytes, offset));
    }

    private static byte[] buildFixedOpcodeLengths() {
        byte[] table = new byte[256];
        Arrays.fill(table, (byte) -1);

        Arrays.fill(table, 0x00, 0x10, (byte) 1); // nop .. dconst_1
        table[0x10] = 2; // bipush
        table[0x11] = 3; // sipush
        table[0x12] = 2; // ldc
        table[0x13] = 3; // ldc_w
        table[0x14] = 3; // ldc2_w
        Arrays.fill(table, 0x15, 0x1A, (byte) 2); // iload .. aload
        Arrays.fill(table, 0x1A, 0x36, (byte) 1); // iload_0 .. saload
        Arrays.fill(table, 0x36, 0x3B, (byte) 2); // istore .. astore
        Arrays.fill(table, 0x3B, 0x84, (byte) 1); // istore_0 .. lxor
        table[0x84] = 3; // iinc
        Arrays.fill(table, 0x85, 0x99, (byte) 1); // i2l .. dcmpg
        Arrays.fill(table, 0x99, 0xA9, (byte) 3); // ifeq .. jsr
        table[0xA9] = 2; // ret
        table[OPCODE_TABLESWITCH] = 0; // variable
        table[OPCODE_LOOKUPSWITCH] = 0; // variable
        Arrays.fill(table, 0xAC, 0xB2, (byte) 1); // ireturn .. return
        Arrays.fill(table, 0xB2, 0xB9, (byte) 3); // getstatic .. invokestatic
        table[0xB9] = 5; // invokeinterface
        table[0xBA] = 5; // invokedynamic
        table[0xBB] = 3; // new
        table[0xBC] = 2; // newarray
        table[0xBD] = 3; // anewarray
        table[0xBE] = 1; // arraylength
        table[0xBF] = 1; // athrow
        table[0xC0] = 3; // checkcast
        table[0xC1] = 3; // instanceof
        table[0xC2] = 1; // monitorenter
        table[0xC3] = 1; // monitorexit
        table[OPCODE_WIDE] = 0; // variable
        table[0xC5] = 4; // multianewarray
        table[0xC6] = 3; // ifnull
        table[0xC7] = 3; // ifnonnull
        table[0xC8] = 5; // goto_w
        table[0xC9] = 5; // jsr_w
        return table;
    }

    public record MethodOffsetScan(
            int codeUnitsCount,
            int insnCount,
            int maxInsnOffset,
            List<Integer> sampledOffsets,
            boolean offsetsTruncated,
            boolean exactTargetMatch,
            int nearestTargetOffset,
            boolean usedRawJvmFallback
    ) {
        public boolean hasInstructionOffsets() {
            return insnCount > 0 && maxInsnOffset >= 0;
        }
    }
}
