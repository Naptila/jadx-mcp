package me.naptila.jadxmcp.mcp.util;

import jadx.api.JavaClass;
import jadx.api.plugins.input.data.ICodeReader;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.MethodNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Builds a crash-proof basic-block control-flow graph directly from raw JVM {@code .class} {@code Code} attributes
 * without invoking JADX's {@code JavaCodeReader} or {@code MethodNode.load()}.
 *
 * <p>Used as a safe fallback for {@code get_method_cfg} on poison-flagged JVM classes (such as {@code Debug.jar}'s
 * {@code anp}) or methods whose JADX IR decoding failed.
 */
public final class RawJvmCfgScanner {
    private static final int CLASS_MAGIC = 0xCAFEBABE;
    private static final int MAX_SWITCH_CASES_CAP = 4096;

    private RawJvmCfgScanner() {
    }

    public static RawCfgResult buildForMethod(JadxSessionContext session, JavaClass cls, MethodNode mthNode) {
        if (mthNode == null || mthNode.isNoCode()) {
            return null;
        }
        ClassNode ownerNode = mthNode.getParentClass() != null ? mthNode.getParentClass() : cls.getClassNode();
        byte[] classBytes = JvmBytecodeOffsetScanner.extractJvmClassBytes(session, ownerNode);
        if (classBytes == null && ownerNode != cls.getClassNode()) {
            classBytes = JvmBytecodeOffsetScanner.extractJvmClassBytes(session, cls.getClassNode());
        }
        if (classBytes == null) {
            return null;
        }
        MethodInfo info = mthNode.getMethodInfo();
        ICodeReader reader = mthNode.getCodeReader();
        int hintOffset = reader != null ? JvmBytecodeOffsetScanner.safeCodeOffset(reader) : -1;
        return scanRawClassMethodCfg(
                classBytes,
                info.getName(),
                JvmBytecodeOffsetScanner.extractJvmDescriptor(info.getShortId()),
                hintOffset
        );
    }

    public static RawCfgResult scanRawClassMethodCfg(byte[] classBytes,
                                                     String rawMethodName,
                                                     String jvmDescriptor,
                                                     int hintCodeOffset) {
        if (classBytes == null || classBytes.length < 10 || readS4(classBytes, 0) != CLASS_MAGIC) {
            return null;
        }
        int cpCount = readU2(classBytes, 8);
        if (cpCount < 1) {
            return null;
        }

        int[] utf8Starts = new int[cpCount];
        int[] utf8Lengths = new int[cpCount];
        int[] classNameUtf8Indices = new int[cpCount];
        Arrays.fill(utf8Starts, -1);
        Arrays.fill(classNameUtf8Indices, -1);

        int cursor = 10;
        int cpIndex = 1;
        while (cpIndex < cpCount) {
            if (cursor >= classBytes.length) {
                return null;
            }
            int tag = classBytes[cursor++] & 0xFF;
            switch (tag) {
                case 1 -> {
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
                case 7 -> { // CONSTANT_Class
                    if (cursor + 2 > classBytes.length) {
                        return null;
                    }
                    classNameUtf8Indices[cpIndex] = readU2(classBytes, cursor);
                    cursor += 2;
                    cpIndex++;
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> {
                    if (cursor + 4 > classBytes.length) {
                        return null;
                    }
                    cursor += 4;
                    cpIndex++;
                }
                case 5, 6 -> {
                    if (cursor + 8 > classBytes.length) {
                        return null;
                    }
                    cursor += 8;
                    cpIndex += 2;
                }
                case 8, 16, 19, 20 -> {
                    if (cursor + 2 > classBytes.length) {
                        return null;
                    }
                    cursor += 2;
                    cpIndex++;
                }
                case 15 -> {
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
                    && rawMethodName.equals(readUtf8(classBytes, utf8Starts, utf8Lengths, nameIdx))
                    && jvmDescriptor.equals(readUtf8(classBytes, utf8Starts, utf8Lengths, descIdx));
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
                if ("Code".equals(readUtf8(classBytes, utf8Starts, utf8Lengths, attrNameIdx))) {
                    return buildCfgFromCodeAttribute(
                            classBytes,
                            attrBodyStart,
                            attrLen,
                            utf8Starts,
                            utf8Lengths,
                            classNameUtf8Indices
                    );
                }
                cursor = attrBodyStart + (int) attrLen;
            }
            return null;
        }

        if (hintCodeOffset >= 6 && hintCodeOffset + 8 <= classBytes.length) {
            int attrNameIdx = readU2(classBytes, hintCodeOffset - 6);
            long attrLen = readU4Unsigned(classBytes, hintCodeOffset - 4);
            if ("Code".equals(readUtf8(classBytes, utf8Starts, utf8Lengths, attrNameIdx))
                    && hintCodeOffset + attrLen <= classBytes.length) {
                return buildCfgFromCodeAttribute(
                        classBytes,
                        hintCodeOffset,
                        attrLen,
                        utf8Starts,
                        utf8Lengths,
                        classNameUtf8Indices
                );
            }
        }
        return null;
    }

    private static RawCfgResult buildCfgFromCodeAttribute(byte[] bytes,
                                                          int codeAttrBodyStart,
                                                          long attrLen,
                                                          int[] utf8Starts,
                                                          int[] utf8Lengths,
                                                          int[] classNameUtf8Indices) {
        if (codeAttrBodyStart < 0 || attrLen < 8 || codeAttrBodyStart + attrLen > bytes.length) {
            return null;
        }
        long rawCodeLen = readU4Unsigned(bytes, codeAttrBodyStart + 4);
        int codeStart = codeAttrBodyStart + 8;
        if (rawCodeLen <= 0 || rawCodeLen > attrLen - 8 || codeStart + rawCodeLen > bytes.length) {
            return null;
        }
        int codeLen = (int) rawCodeLen;

        // Parse exception_table right after code[codeLen] if present.
        List<RawExceptionEntry> rawExceptions = new ArrayList<>();
        int excTablePos = codeStart + codeLen;
        long attrEnd = codeAttrBodyStart + attrLen;
        if (excTablePos + 2 <= attrEnd) {
            int excCount = readU2(bytes, excTablePos);
            excTablePos += 2;
            if (excTablePos + (long) excCount * 8L <= attrEnd) {
                for (int i = 0; i < excCount; i++) {
                    int startPc = readU2(bytes, excTablePos);
                    int endPc = readU2(bytes, excTablePos + 2);
                    int handlerPc = readU2(bytes, excTablePos + 4);
                    int catchTypeIdx = readU2(bytes, excTablePos + 6);
                    excTablePos += 8;
                    String catchType = "java.lang.Throwable";
                    boolean catchAll = catchTypeIdx == 0;
                    if (catchTypeIdx > 0 && catchTypeIdx < classNameUtf8Indices.length) {
                        String internal = readUtf8(bytes, utf8Starts, utf8Lengths, classNameUtf8Indices[catchTypeIdx]);
                        if (internal != null && !internal.isBlank()) {
                            catchType = internal.replace('/', '.');
                            catchAll = "java.lang.Throwable".equals(catchType);
                        }
                    }
                    if (startPc < codeLen && handlerPc < codeLen && endPc > startPc) {
                        rawExceptions.add(new RawExceptionEntry(startPc, Math.min(endPc, codeLen), handlerPc, catchType, catchAll));
                    }
                }
            }
        }

        // Linearly scan instructions.
        List<RawInsn> insns = new ArrayList<>();
        Set<Integer> validPcs = new LinkedHashSet<>();
        int pc = 0;
        while (pc < codeLen) {
            int len = JvmBytecodeOffsetScanner.computeInstructionLength(bytes, codeStart, codeLen, pc);
            if (len <= 0) {
                return null;
            }
            int opcode = bytes[codeStart + pc] & 0xFF;
            insns.add(decodeRawInsn(bytes, codeStart, codeLen, pc, len, opcode));
            validPcs.add(pc);
            pc += len;
        }
        if (pc != codeLen || insns.isEmpty()) {
            return null;
        }

        TreeSet<Integer> leaders = new TreeSet<>();
        leaders.add(0);
        for (RawInsn insn : insns) {
            int nextPc = insn.offset() + insn.length();
            switch (insn.kind()) {
                case "if" -> {
                    if (validPcs.contains(insn.branchTarget())) {
                        leaders.add(insn.branchTarget());
                    }
                    if (nextPc < codeLen && validPcs.contains(nextPc)) {
                        leaders.add(nextPc);
                    }
                }
                case "goto", "jsr" -> {
                    if (validPcs.contains(insn.branchTarget())) {
                        leaders.add(insn.branchTarget());
                    }
                    if (nextPc < codeLen && validPcs.contains(nextPc)) {
                        leaders.add(nextPc);
                    }
                }
                case "switch" -> {
                    if (insn.switchDefaultTarget() >= 0 && validPcs.contains(insn.switchDefaultTarget())) {
                        leaders.add(insn.switchDefaultTarget());
                    }
                    for (RawSwitchCase sc : insn.switchCases()) {
                        if (validPcs.contains(sc.targetOffset())) {
                            leaders.add(sc.targetOffset());
                        }
                    }
                    if (nextPc < codeLen && validPcs.contains(nextPc)) {
                        leaders.add(nextPc);
                    }
                }
                case "return", "throw", "ret" -> {
                    if (nextPc < codeLen && validPcs.contains(nextPc)) {
                        leaders.add(nextPc);
                    }
                }
                default -> {
                    // Normal sequential instruction.
                }
            }
        }
        for (RawExceptionEntry exc : rawExceptions) {
            if (validPcs.contains(exc.startPc())) {
                leaders.add(exc.startPc());
            }
            if (exc.endPc() < codeLen && validPcs.contains(exc.endPc())) {
                leaders.add(exc.endPc());
            }
            if (validPcs.contains(exc.handlerPc())) {
                leaders.add(exc.handlerPc());
            }
        }

        // Group instructions into basic blocks.
        List<Integer> leaderList = new ArrayList<>(leaders);
        NavigableMap<Integer, Integer> offsetToBlockIdx = new TreeMap<>();
        for (int i = 0; i < leaderList.size(); i++) {
            offsetToBlockIdx.put(leaderList.get(i), i);
        }

        int blockCount = leaderList.size();
        List<List<RawInsn>> blockInsns = new ArrayList<>(blockCount);
        for (int i = 0; i < blockCount; i++) {
            blockInsns.add(new ArrayList<>());
        }
        for (RawInsn insn : insns) {
            Map.Entry<Integer, Integer> floor = offsetToBlockIdx.floorEntry(insn.offset());
            int bIdx = floor != null ? floor.getValue() : 0;
            blockInsns.get(bIdx).add(insn);
        }

        List<Set<Integer>> succSets = new ArrayList<>(blockCount);
        List<Set<Integer>> cleanSuccSets = new ArrayList<>(blockCount);
        List<Set<Integer>> predSets = new ArrayList<>(blockCount);
        boolean[] isExcHandler = new boolean[blockCount];
        for (int i = 0; i < blockCount; i++) {
            succSets.add(new LinkedHashSet<>());
            cleanSuccSets.add(new LinkedHashSet<>());
            predSets.add(new LinkedHashSet<>());
        }

        for (int bIdx = 0; bIdx < blockCount; bIdx++) {
            List<RawInsn> bList = blockInsns.get(bIdx);
            if (bList.isEmpty()) {
                continue;
            }
            RawInsn last = bList.getLast();
            int nextPc = last.offset() + last.length();
            switch (last.kind()) {
                case "if" -> {
                    addEdge(bIdx, offsetToBlockIdx.get(last.branchTarget()), succSets, cleanSuccSets, predSets, true);
                    if (nextPc < codeLen) {
                        addEdge(bIdx, offsetToBlockIdx.get(nextPc), succSets, cleanSuccSets, predSets, true);
                    }
                }
                case "goto" -> addEdge(bIdx, offsetToBlockIdx.get(last.branchTarget()), succSets, cleanSuccSets, predSets, true);
                case "jsr" -> {
                    addEdge(bIdx, offsetToBlockIdx.get(last.branchTarget()), succSets, cleanSuccSets, predSets, true);
                    if (nextPc < codeLen) {
                        addEdge(bIdx, offsetToBlockIdx.get(nextPc), succSets, cleanSuccSets, predSets, true);
                    }
                }
                case "switch" -> {
                    if (last.switchDefaultTarget() >= 0) {
                        addEdge(bIdx, offsetToBlockIdx.get(last.switchDefaultTarget()), succSets, cleanSuccSets, predSets, true);
                    }
                    for (RawSwitchCase sc : last.switchCases()) {
                        addEdge(bIdx, offsetToBlockIdx.get(sc.targetOffset()), succSets, cleanSuccSets, predSets, true);
                    }
                }
                case "return", "throw", "ret" -> {
                    // Terminal block; no normal fallthrough.
                }
                default -> {
                    if (nextPc < codeLen) {
                        addEdge(bIdx, offsetToBlockIdx.get(nextPc), succSets, cleanSuccSets, predSets, true);
                    }
                }
            }
        }

        // Attach exception edges from covered blocks to handler blocks.
        List<RawResolvedException> resolvedExceptions = new ArrayList<>();
        for (RawExceptionEntry exc : rawExceptions) {
            Integer handlerIdx = offsetToBlockIdx.get(exc.handlerPc());
            if (handlerIdx == null) {
                continue;
            }
            isExcHandler[handlerIdx] = true;
            List<String> coveredIds = new ArrayList<>();
            for (int bIdx = 0; bIdx < blockCount; bIdx++) {
                List<RawInsn> bList = blockInsns.get(bIdx);
                if (bList.isEmpty()) {
                    continue;
                }
                int bStart = bList.getFirst().offset();
                if (bStart >= exc.startPc() && bStart < exc.endPc()) {
                    coveredIds.add("B" + bIdx);
                    addEdge(bIdx, handlerIdx, succSets, cleanSuccSets, predSets, false);
                }
            }
            resolvedExceptions.add(new RawResolvedException(
                    "B" + handlerIdx,
                    exc.handlerPc(),
                    exc.startPc(),
                    exc.endPc(),
                    exc.catchType(),
                    exc.catchAll(),
                    coveredIds
            ));
        }

        // Reachability BFS from entry block 0.
        boolean[] reachable = new boolean[blockCount];
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        reachable[0] = true;
        queue.add(0);
        while (!queue.isEmpty()) {
            int cur = queue.poll();
            for (Integer nxt : succSets.get(cur)) {
                if (!reachable[nxt]) {
                    reachable[nxt] = true;
                    queue.add(nxt);
                }
            }
        }

        List<RawBlock> blocks = new ArrayList<>(blockCount);
        List<RawSwitchTable> switches = new ArrayList<>();
        List<String> exitBlockIds = new ArrayList<>();
        int unreachableCount = 0;

        for (int bIdx = 0; bIdx < blockCount; bIdx++) {
            List<RawInsn> bList = blockInsns.get(bIdx);
            int startOff = bList.isEmpty() ? leaderList.get(bIdx) : bList.getFirst().offset();
            int endOff = bList.isEmpty() ? startOff : bList.getLast().offset();
            RawInsn last = bList.isEmpty() ? null : bList.getLast();
            String terminator = last != null ? last.kind() : "empty";
            if ("normal".equals(terminator)) {
                terminator = "fallthrough";
            }
            boolean isExit = "return".equals(terminator) || "throw".equals(terminator) || succSets.get(bIdx).isEmpty();
            if (isExit) {
                exitBlockIds.add("B" + bIdx);
            }
            if (!reachable[bIdx]) {
                unreachableCount++;
            }

            RawSwitchTable switchTable = null;
            if (last != null && "switch".equals(last.kind())) {
                Integer defIdx = offsetToBlockIdx.get(last.switchDefaultTarget());
                String defBlockId = defIdx != null ? "B" + defIdx : null;
                List<Map<String, Object>> cases = new ArrayList<>(last.switchCases().size());
                for (RawSwitchCase sc : last.switchCases()) {
                    Integer tIdx = offsetToBlockIdx.get(sc.targetOffset());
                    Map<String, Object> caseItem = new LinkedHashMap<>();
                    caseItem.put("key", sc.key());
                    caseItem.put("target_offset", sc.targetOffset());
                    caseItem.put("target_block", tIdx != null ? "B" + tIdx : null);
                    cases.add(caseItem);
                }
                switchTable = new RawSwitchTable(
                        "B" + bIdx,
                        last.offset(),
                        last.packedSwitch(),
                        defBlockId,
                        last.switchDefaultTarget(),
                        last.totalSwitchCases(),
                        last.switchCasesTruncated(),
                        cases
                );
                switches.add(switchTable);
            }

            List<String> preds = predSets.get(bIdx).stream().map(i -> "B" + i).toList();
            List<String> succs = succSets.get(bIdx).stream().map(i -> "B" + i).toList();
            List<String> cleanSuccs = cleanSuccSets.get(bIdx).stream().map(i -> "B" + i).toList();
            List<String> summaries = bList.stream()
                    .map(in -> String.format("0x%04x: %s", in.offset(), in.summary()))
                    .toList();

            Integer trueTargetIdx = last != null && "if".equals(last.kind())
                    ? offsetToBlockIdx.get(last.branchTarget())
                    : null;
            Integer falseTargetIdx = last != null && "if".equals(last.kind())
                    ? offsetToBlockIdx.get(last.offset() + last.length())
                    : null;

            blocks.add(new RawBlock(
                    "B" + bIdx,
                    bIdx,
                    startOff,
                    endOff,
                    bList.size(),
                    bIdx == 0,
                    isExit,
                    "return".equals(terminator),
                    isExcHandler[bIdx],
                    !reachable[bIdx],
                    terminator,
                    trueTargetIdx != null ? "B" + trueTargetIdx : null,
                    falseTargetIdx != null ? "B" + falseTargetIdx : null,
                    preds,
                    succs,
                    cleanSuccs,
                    summaries,
                    switchTable
            ));
        }

        return new RawCfgResult(
                codeLen,
                insns.size(),
                "B0",
                exitBlockIds,
                unreachableCount,
                blocks,
                switches,
                resolvedExceptions
        );
    }

    private static void addEdge(int fromIdx,
                                Integer toIdx,
                                List<Set<Integer>> succSets,
                                List<Set<Integer>> cleanSuccSets,
                                List<Set<Integer>> predSets,
                                boolean clean) {
        if (toIdx == null || toIdx < 0 || toIdx >= succSets.size()) {
            return;
        }
        succSets.get(fromIdx).add(toIdx);
        if (clean) {
            cleanSuccSets.get(fromIdx).add(toIdx);
        }
        predSets.get(toIdx).add(fromIdx);
    }

    private static RawInsn decodeRawInsn(byte[] bytes, int codeStart, int codeLen, int pc, int len, int opcode) {
        String mnemonic = opcodeMnemonic(opcode);
        // Conditional branches: ifeq(0x99)..if_acmpne(0xA6), ifnull(0xC6), ifnonnull(0xC7)
        if ((opcode >= 0x99 && opcode <= 0xA6) || opcode == 0xC6 || opcode == 0xC7) {
            int rel = readS2(bytes, codeStart + pc + 1);
            int target = pc + rel;
            return new RawInsn(pc, len, "if", String.format("%s 0x%04x", mnemonic, target),
                    target, false, -1, 0, false, List.of());
        }
        // Unconditional goto / goto_w
        if (opcode == 0xA7 || opcode == 0xC8) {
            int rel = opcode == 0xA7 ? readS2(bytes, codeStart + pc + 1) : readS4(bytes, codeStart + pc + 1);
            int target = pc + rel;
            return new RawInsn(pc, len, "goto", String.format("%s 0x%04x", mnemonic, target),
                    target, false, -1, 0, false, List.of());
        }
        // jsr / jsr_w
        if (opcode == 0xA8 || opcode == 0xC9) {
            int rel = opcode == 0xA8 ? readS2(bytes, codeStart + pc + 1) : readS4(bytes, codeStart + pc + 1);
            int target = pc + rel;
            return new RawInsn(pc, len, "jsr", String.format("%s 0x%04x", mnemonic, target),
                    target, false, -1, 0, false, List.of());
        }
        // ret / wide ret
        if (opcode == 0xA9 || (opcode == 0xC4 && len >= 2 && (bytes[codeStart + pc + 1] & 0xFF) == 0xA9)) {
            return new RawInsn(pc, len, "ret", mnemonic, -1, false, -1, 0, false, List.of());
        }
        // tableswitch (0xAA)
        if (opcode == 0xAA) {
            int pad = 3 - (pc & 3);
            int base = codeStart + pc + 1 + pad;
            int defTarget = pc + readS4(bytes, base);
            int low = readS4(bytes, base + 4);
            int high = readS4(bytes, base + 8);
            int total = (int) ((long) high - (long) low + 1L);
            int cap = Math.min(total, MAX_SWITCH_CASES_CAP);
            List<RawSwitchCase> cases = new ArrayList<>(cap);
            for (int i = 0; i < cap; i++) {
                int target = pc + readS4(bytes, base + 12 + i * 4);
                cases.add(new RawSwitchCase(low + i, target));
            }
            String summary = String.format("tableswitch [%d..%d] default=0x%04x", low, high, defTarget);
            return new RawInsn(pc, len, "switch", summary, -1, true, defTarget, total, total > cap,
                    Collections.unmodifiableList(cases));
        }
        // lookupswitch (0xAB)
        if (opcode == 0xAB) {
            int pad = 3 - (pc & 3);
            int base = codeStart + pc + 1 + pad;
            int defTarget = pc + readS4(bytes, base);
            int npairs = readS4(bytes, base + 4);
            int cap = Math.min(npairs, MAX_SWITCH_CASES_CAP);
            List<RawSwitchCase> cases = new ArrayList<>(cap);
            for (int i = 0; i < cap; i++) {
                int key = readS4(bytes, base + 8 + i * 8);
                int target = pc + readS4(bytes, base + 12 + i * 8);
                cases.add(new RawSwitchCase(key, target));
            }
            String summary = String.format("lookupswitch (%d cases) default=0x%04x", npairs, defTarget);
            return new RawInsn(pc, len, "switch", summary, -1, false, defTarget, npairs, npairs > cap,
                    Collections.unmodifiableList(cases));
        }
        // ireturn..return (0xAC..0xB1)
        if (opcode >= 0xAC && opcode <= 0xB1) {
            return new RawInsn(pc, len, "return", mnemonic, -1, false, -1, 0, false, List.of());
        }
        // athrow (0xBF)
        if (opcode == 0xBF) {
            return new RawInsn(pc, len, "throw", "athrow", -1, false, -1, 0, false, List.of());
        }
        return new RawInsn(pc, len, "normal", mnemonic, -1, false, -1, 0, false, List.of());
    }

    private static String opcodeMnemonic(int opcode) {
        return switch (opcode) {
            case 0x00 -> "nop";
            case 0x01 -> "aconst_null";
            case 0x02 -> "iconst_m1";
            case 0x03, 0x04, 0x05, 0x06, 0x07, 0x08 -> "iconst_" + (opcode - 0x03);
            case 0x09, 0x0A -> "lconst_" + (opcode - 0x09);
            case 0x0B, 0x0C, 0x0D -> "fconst_" + (opcode - 0x0B);
            case 0x0E, 0x0F -> "dconst_" + (opcode - 0x0E);
            case 0x10 -> "bipush";
            case 0x11 -> "sipush";
            case 0x12 -> "ldc";
            case 0x13 -> "ldc_w";
            case 0x14 -> "ldc2_w";
            case 0x15 -> "iload";
            case 0x16 -> "lload";
            case 0x17 -> "fload";
            case 0x18 -> "dload";
            case 0x19 -> "aload";
            case 0x2A, 0x2B, 0x2C, 0x2D -> "aload_" + (opcode - 0x2A);
            case 0x36 -> "istore";
            case 0x37 -> "lstore";
            case 0x38 -> "fstore";
            case 0x39 -> "dstore";
            case 0x3A -> "astore";
            case 0x57 -> "pop";
            case 0x58 -> "pop2";
            case 0x59 -> "dup";
            case 0x5F -> "swap";
            case 0x60 -> "iadd";
            case 0x64 -> "isub";
            case 0x68 -> "imul";
            case 0x82 -> "ixor";
            case 0x83 -> "lxor";
            case 0x84 -> "iinc";
            case 0x99 -> "ifeq";
            case 0x9A -> "ifne";
            case 0x9B -> "iflt";
            case 0x9C -> "ifge";
            case 0x9D -> "ifgt";
            case 0x9E -> "ifle";
            case 0x9F -> "if_icmpeq";
            case 0xA0 -> "if_icmpne";
            case 0xA1 -> "if_icmplt";
            case 0xA2 -> "if_icmpge";
            case 0xA3 -> "if_icmpgt";
            case 0xA4 -> "if_icmple";
            case 0xA5 -> "if_acmpeq";
            case 0xA6 -> "if_acmpne";
            case 0xA7 -> "goto";
            case 0xA8 -> "jsr";
            case 0xA9 -> "ret";
            case 0xAA -> "tableswitch";
            case 0xAB -> "lookupswitch";
            case 0xAC -> "ireturn";
            case 0xAD -> "lreturn";
            case 0xAE -> "freturn";
            case 0xAF -> "dreturn";
            case 0xB0 -> "areturn";
            case 0xB1 -> "return";
            case 0xB2 -> "getstatic";
            case 0xB3 -> "putstatic";
            case 0xB4 -> "getfield";
            case 0xB5 -> "putfield";
            case 0xB6 -> "invokevirtual";
            case 0xB7 -> "invokespecial";
            case 0xB8 -> "invokestatic";
            case 0xB9 -> "invokeinterface";
            case 0xBA -> "invokedynamic";
            case 0xBB -> "new";
            case 0xBC -> "newarray";
            case 0xBD -> "anewarray";
            case 0xBE -> "arraylength";
            case 0xBF -> "athrow";
            case 0xC0 -> "checkcast";
            case 0xC1 -> "instanceof";
            case 0xC2 -> "monitorenter";
            case 0xC3 -> "monitorexit";
            case 0xC4 -> "wide";
            case 0xC5 -> "multianewarray";
            case 0xC6 -> "ifnull";
            case 0xC7 -> "ifnonnull";
            case 0xC8 -> "goto_w";
            case 0xC9 -> "jsr_w";
            default -> String.format("op_0x%02x", opcode);
        };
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

    private static String readUtf8(byte[] bytes, int[] starts, int[] lengths, int cpIdx) {
        if (cpIdx <= 0 || cpIdx >= starts.length || starts[cpIdx] < 0) {
            return null;
        }
        return new String(bytes, starts[cpIdx], lengths[cpIdx], StandardCharsets.UTF_8);
    }

    private static int readU2(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
    }

    private static int readS2(byte[] bytes, int offset) {
        return (short) readU2(bytes, offset);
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

    public record RawSwitchCase(int key, int targetOffset) {}

    private record RawInsn(
            int offset,
            int length,
            String kind,
            String summary,
            int branchTarget,
            boolean packedSwitch,
            int switchDefaultTarget,
            int totalSwitchCases,
            boolean switchCasesTruncated,
            List<RawSwitchCase> switchCases
    ) {}

    private record RawExceptionEntry(
            int startPc,
            int endPc,
            int handlerPc,
            String catchType,
            boolean catchAll
    ) {}

    public record RawSwitchTable(
            String blockId,
            int insnOffset,
            boolean packed,
            String defaultTargetBlock,
            int defaultTargetOffset,
            int totalCases,
            boolean casesTruncated,
            List<Map<String, Object>> cases
    ) {}

    public record RawResolvedException(
            String handlerBlockId,
            int handlerOffset,
            int startOffset,
            int endOffset,
            String catchType,
            boolean catchAll,
            List<String> coveredBlocks
    ) {}

    public record RawBlock(
            String blockId,
            int cid,
            int startOffset,
            int endOffset,
            int insnCount,
            boolean isEntry,
            boolean isExit,
            boolean isReturn,
            boolean isExcHandler,
            boolean unreachable,
            String terminator,
            String trueTargetBlock,
            String falseTargetBlock,
            List<String> predecessors,
            List<String> successors,
            List<String> cleanSuccessors,
            List<String> instructions,
            RawSwitchTable switchTable
    ) {}

    public record RawCfgResult(
            int codeUnitsCount,
            int totalInstructions,
            String entryBlockId,
            List<String> exitBlockIds,
            int unreachableBlockCount,
            List<RawBlock> blocks,
            List<RawSwitchTable> switches,
            List<RawResolvedException> exceptionHandlers
    ) {}
}
