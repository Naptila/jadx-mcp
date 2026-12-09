package me.naptila.jadxmcp.mcp.internal;

import jadx.api.deobf.IAliasProvider;
import jadx.api.plugins.input.data.annotations.EncodedValue;
import jadx.api.plugins.input.data.attributes.JadxAttrType;
import jadx.core.dex.attributes.AFlag;
import jadx.core.dex.attributes.AType;
import jadx.core.dex.attributes.AttrNode;
import jadx.core.dex.attributes.nodes.RenameReasonAttr;
import jadx.core.dex.info.AccessInfo;
import jadx.core.dex.info.ClassInfo;
import jadx.core.dex.info.FieldInfo;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.FieldNode;
import jadx.core.dex.nodes.MethodNode;
import jadx.core.dex.nodes.PackageNode;
import jadx.core.dex.nodes.ProcessState;
import jadx.core.dex.nodes.RootNode;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Captures the deterministic post-{@code runPreDecompileStage} workspace baseline (before any user renames
 * or class decompilations run) so that:
 * <ul>
 *   <li>{@code rename_symbol} / {@code reset=true} / {@code apply_mappings} restore initial auto-deobfuscator
 *       aliases, {@link RenameReasonAttr} descriptions, field ordering, and {@code DeobfAliasProvider} counters
 *       without state drift across unrelated classes;</li>
 *   <li>Classes evicted from {@link BoundedLruCodeCache} (or re-decompiled with per-call pipeline overrides)
 *       recover the pre-decompile {@link AFlag}s ({@code DONT_GENERATE}, {@code ANONYMOUS_CONSTRUCTOR},
 *       {@code METHOD_CANDIDATE_FOR_INLINE}, {@code DONT_RENAME}, etc.) and {@link RenameReasonAttr}s that
 *       JADX's {@code ClassNode.unload()} wipes after {@code CodeGen.generate(cls)}.</li>
 * </ul>
 */
public final class WorkspaceBaseline {
    private static final AFlag[] ALL_FLAGS = AFlag.values();
    private static final FieldNode[] EMPTY_FIELDS = new FieldNode[0];
    private static final MethodNode[] EMPTY_METHODS = new MethodNode[0];

    private final int baselinePkgIndex;
    private final int baselineClsIndex;
    private final int baselineFldIndex;
    private final int baselineMthIndex;
    private final boolean hasAliasProviderIndexes;
    private final Map<PackageNode, String> packageLeafAliases;
    private final Map<ClassNode, ClassBaseline> classBaselines;

    private WorkspaceBaseline(int baselinePkgIndex,
                              int baselineClsIndex,
                              int baselineFldIndex,
                              int baselineMthIndex,
                              boolean hasAliasProviderIndexes,
                              Map<PackageNode, String> packageLeafAliases,
                              Map<ClassNode, ClassBaseline> classBaselines) {
        this.baselinePkgIndex = baselinePkgIndex;
        this.baselineClsIndex = baselineClsIndex;
        this.baselineFldIndex = baselineFldIndex;
        this.baselineMthIndex = baselineMthIndex;
        this.hasAliasProviderIndexes = hasAliasProviderIndexes;
        this.packageLeafAliases = packageLeafAliases;
        this.classBaselines = classBaselines;
    }

    public static WorkspaceBaseline capture(RootNode root) {
        Objects.requireNonNull(root, "root");
        IAliasProvider provider = root.getArgs().getAliasProvider();
        int[] indexes = readAliasProviderIndexes(provider);

        List<PackageNode> pkgs = root.getPackages();
        Map<PackageNode, String> pkgMap = new IdentityHashMap<>(pkgs.size());
        for (PackageNode pkg : pkgs) {
            pkgMap.put(pkg, pkg.hasAlias() ? pkg.getAliasPkgInfo().getName() : null);
        }

        List<ClassNode> allClasses = root.getClasses(true);
        Map<ClassNode, ClassBaseline> clsMap = new IdentityHashMap<>(allClasses.size());
        for (ClassNode cls : allClasses) {
            clsMap.put(cls, ClassBaseline.capture(cls));
        }

        return new WorkspaceBaseline(
                indexes != null ? indexes[0] : 0,
                indexes != null ? indexes[1] : 0,
                indexes != null ? indexes[2] : 0,
                indexes != null ? indexes[3] : 0,
                indexes != null,
                pkgMap,
                clsMap
        );
    }

    /**
     * Resets all package, class, field, and method aliases, {@link RenameReasonAttr}s, field ordering,
     * and {@link IAliasProvider} counters back to the load-time baseline right before
     * {@code JadxDecompiler.reloadCodeData()} applies the current {@code ICodeData} user renames.
     */
    public void resetAliasesBeforeRenameReload(RootNode root) {
        if (root == null) {
            return;
        }
        if (hasAliasProviderIndexes) {
            IAliasProvider provider = root.getArgs().getAliasProvider();
            if (provider != null) {
                provider.initIndexes(baselinePkgIndex, baselineClsIndex, baselineFldIndex, baselineMthIndex);
            }
        }

        for (PackageNode pkg : root.getPackages()) {
            String baselineLeaf = packageLeafAliases.get(pkg);
            String targetLeaf = baselineLeaf != null ? baselineLeaf : pkg.getPkgInfo().getName();
            pkg.setLeafAlias(targetLeaf, false);
        }
        root.runPackagesUpdate();

        for (Map.Entry<ClassNode, ClassBaseline> entry : classBaselines.entrySet()) {
            entry.getValue().restoreBaselineAliasesAndFieldOrder(entry.getKey());
        }
    }

    /**
     * Restores pre-decompile flags, field ordering, constant values, access flags, and {@link RenameReasonAttr}s
     * across {@code topClass} and all its recursive inner/inlined anonymous classes so subsequent re-decompilation
     * produces deterministic output without calling {@code deepUnload()} or losing {@code @Override}.
     */
    public void prepareTopClassForRedecompile(ClassNode topClass) {
        if (topClass == null) {
            return;
        }
        ClassNode rootTop = topClass.getTopParentClass();
        Set<ClassNode> cluster = new LinkedHashSet<>();
        cluster.add(rootTop);
        rootTop.getInnerAndInlinedClassesRecursive(cluster);

        for (ClassNode cls : cluster) {
            ClassBaseline cb = classBaselines.get(cls);
            if (cb != null) {
                cb.restorePreDecompileState(cls);
            }
        }
    }

    private static int[] readAliasProviderIndexes(IAliasProvider provider) {
        if (provider == null) {
            return null;
        }
        try {
            Class<?> c = provider.getClass();
            Field pkgF = c.getDeclaredField("pkgIndex");
            Field clsF = c.getDeclaredField("clsIndex");
            Field fldF = c.getDeclaredField("fldIndex");
            Field mthF = c.getDeclaredField("mthIndex");
            pkgF.setAccessible(true);
            clsF.setAccessible(true);
            fldF.setAccessible(true);
            mthF.setAccessible(true);
            return new int[]{
                    pkgF.getInt(provider),
                    clsF.getInt(provider),
                    fldF.getInt(provider),
                    mthF.getInt(provider)
            };
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private static long captureFlagsMask(AttrNode node) {
        long mask = 0L;
        for (AFlag flag : ALL_FLAGS) {
            if (node.contains(flag)) {
                mask |= (1L << flag.ordinal());
            }
        }
        return mask;
    }

    private static void restoreFlagsMask(AttrNode node, long mask) {
        for (AFlag flag : ALL_FLAGS) {
            boolean shouldHave = (mask & (1L << flag.ordinal())) != 0L;
            if (shouldHave) {
                if (!node.contains(flag)) {
                    node.add(flag);
                }
            } else if (node.contains(flag)) {
                node.remove(flag);
            }
        }
    }

    private static void applyRenameReason(AttrNode node, String reason) {
        if (reason != null && !reason.isEmpty()) {
            node.addAttr(new RenameReasonAttr(reason));
        } else {
            node.remove(AType.RENAME_REASON);
        }
    }

    private static final class ClassBaseline {
        private final String shortAlias;
        private final String pkgAlias;
        private final String classRenameReason;
        private final long classFlagsMask;
        private final AccessInfo classAccess;

        private final FieldNode[] fieldOrder;
        private final String[] fieldAliases;
        private final String[] fieldRenameReasons;
        private final long[] fieldFlagsMasks;
        private final AccessInfo[] fieldAccess;
        private final EncodedValue[] fieldConstValues;

        private final MethodNode[] methodNodes;
        private final String[] methodAliases;
        private final String[] methodRenameReasons;
        private final long[] methodFlagsMasks;
        private final AccessInfo[] methodAccess;

        private ClassBaseline(String shortAlias,
                              String pkgAlias,
                              String classRenameReason,
                              long classFlagsMask,
                              AccessInfo classAccess,
                              FieldNode[] fieldOrder,
                              String[] fieldAliases,
                              String[] fieldRenameReasons,
                              long[] fieldFlagsMasks,
                              AccessInfo[] fieldAccess,
                              EncodedValue[] fieldConstValues,
                              MethodNode[] methodNodes,
                              String[] methodAliases,
                              String[] methodRenameReasons,
                              long[] methodFlagsMasks,
                              AccessInfo[] methodAccess) {
            this.shortAlias = shortAlias;
            this.pkgAlias = pkgAlias;
            this.classRenameReason = classRenameReason;
            this.classFlagsMask = classFlagsMask;
            this.classAccess = classAccess;
            this.fieldOrder = fieldOrder;
            this.fieldAliases = fieldAliases;
            this.fieldRenameReasons = fieldRenameReasons;
            this.fieldFlagsMasks = fieldFlagsMasks;
            this.fieldAccess = fieldAccess;
            this.fieldConstValues = fieldConstValues;
            this.methodNodes = methodNodes;
            this.methodAliases = methodAliases;
            this.methodRenameReasons = methodRenameReasons;
            this.methodFlagsMasks = methodFlagsMasks;
            this.methodAccess = methodAccess;
        }

        static ClassBaseline capture(ClassNode cls) {
            ClassInfo clsInfo = cls.getClassInfo();
            String shortAlias = !clsInfo.getAliasShortName().equals(clsInfo.getShortName())
                    ? clsInfo.getAliasShortName()
                    : null;
            String pkgAlias = (!clsInfo.isInner() && clsInfo.hasAliasPkg())
                    ? clsInfo.getAliasPkg()
                    : null;
            RenameReasonAttr clsRr = cls.get(AType.RENAME_REASON);
            String clsReason = clsRr != null ? clsRr.getDescription() : null;
            long clsFlags = captureFlagsMask(cls);
            AccessInfo clsAcc = cls.getAccessFlags();

            List<FieldNode> fields = cls.getFields();
            int fSize = fields.size();
            FieldNode[] fOrder = fSize == 0 ? EMPTY_FIELDS : fields.toArray(EMPTY_FIELDS);
            String[] fAliases = null;
            String[] fReasons = null;
            long[] fFlags = null;
            AccessInfo[] fAccess = fSize == 0 ? null : new AccessInfo[fSize];
            EncodedValue[] fConsts = null;

            for (int i = 0; i < fSize; i++) {
                FieldNode f = fOrder[i];
                fAccess[i] = f.getAccessFlags();
                FieldInfo fi = f.getFieldInfo();
                if (fi.hasAlias()) {
                    if (fAliases == null) {
                        fAliases = new String[fSize];
                    }
                    fAliases[i] = fi.getAlias();
                }
                RenameReasonAttr rr = f.get(AType.RENAME_REASON);
                if (rr != null && !rr.getDescription().isEmpty()) {
                    if (fReasons == null) {
                        fReasons = new String[fSize];
                    }
                    fReasons[i] = rr.getDescription();
                }
                long fm = captureFlagsMask(f);
                if (fm != 0L) {
                    if (fFlags == null) {
                        fFlags = new long[fSize];
                    }
                    fFlags[i] = fm;
                }
                EncodedValue cv = f.get(JadxAttrType.CONSTANT_VALUE);
                if (cv != null) {
                    if (fConsts == null) {
                        fConsts = new EncodedValue[fSize];
                    }
                    fConsts[i] = cv;
                }
            }

            List<MethodNode> methods = cls.getMethods();
            int mSize = methods.size();
            MethodNode[] mNodes = mSize == 0 ? EMPTY_METHODS : methods.toArray(EMPTY_METHODS);
            String[] mAliases = null;
            String[] mReasons = null;
            long[] mFlags = null;
            AccessInfo[] mAccess = mSize == 0 ? null : new AccessInfo[mSize];

            for (int j = 0; j < mSize; j++) {
                MethodNode m = mNodes[j];
                mAccess[j] = m.getAccessFlags();
                MethodInfo mi = m.getMethodInfo();
                if (mi.hasAlias()) {
                    if (mAliases == null) {
                        mAliases = new String[mSize];
                    }
                    mAliases[j] = mi.getAlias();
                }
                RenameReasonAttr rr = m.get(AType.RENAME_REASON);
                if (rr != null && !rr.getDescription().isEmpty()) {
                    if (mReasons == null) {
                        mReasons = new String[mSize];
                    }
                    mReasons[j] = rr.getDescription();
                }
                long mm = captureFlagsMask(m);
                if (mm != 0L) {
                    if (mFlags == null) {
                        mFlags = new long[mSize];
                    }
                    mFlags[j] = mm;
                }
            }

            return new ClassBaseline(
                    shortAlias,
                    pkgAlias,
                    clsReason,
                    clsFlags,
                    clsAcc,
                    fOrder,
                    fAliases,
                    fReasons,
                    fFlags,
                    fAccess,
                    fConsts,
                    mNodes,
                    mAliases,
                    mReasons,
                    mFlags,
                    mAccess
            );
        }

        void restoreBaselineAliasesAndFieldOrder(ClassNode cls) {
            restoreFieldOrder(cls);

            if ((classFlagsMask & (1L << AFlag.DONT_RENAME.ordinal())) != 0L && !cls.contains(AFlag.DONT_RENAME)) {
                cls.add(AFlag.DONT_RENAME);
            }

            ClassInfo clsInfo = cls.getClassInfo();
            clsInfo.removeAlias();
            if (!clsInfo.isInner() && pkgAlias != null) {
                clsInfo.changePkg(pkgAlias);
            }
            if (shortAlias != null) {
                clsInfo.changeShortName(shortAlias);
            }
            applyRenameReason(cls, classRenameReason);

            for (int i = 0; i < fieldOrder.length; i++) {
                FieldNode f = fieldOrder[i];
                FieldInfo fi = f.getFieldInfo();
                String baseAlias = fieldAliases != null ? fieldAliases[i] : null;
                if (baseAlias != null) {
                    fi.setAlias(baseAlias);
                } else {
                    fi.removeAlias();
                }
                applyRenameReason(f, fieldRenameReasons != null ? fieldRenameReasons[i] : null);
            }

            for (int j = 0; j < methodNodes.length; j++) {
                MethodNode m = methodNodes[j];
                if (methodFlagsMasks != null
                        && (methodFlagsMasks[j] & (1L << AFlag.DONT_RENAME.ordinal())) != 0L
                        && !m.contains(AFlag.DONT_RENAME)) {
                    m.add(AFlag.DONT_RENAME);
                }
                MethodInfo mi = m.getMethodInfo();
                String baseAlias = methodAliases != null ? methodAliases[j] : null;
                if (baseAlias != null) {
                    mi.setAlias(baseAlias);
                } else {
                    mi.removeAlias();
                }
                applyRenameReason(m, methodRenameReasons != null ? methodRenameReasons[j] : null);
            }
        }

        void restorePreDecompileState(ClassNode cls) {
            // Preserve live RenameReasonAttr if currently attached; if a prior ClassNode.unload() wiped it,
            // recover the baseline RenameReasonAttr whenever the node still carries its baseline alias.
            String effectiveClsReason = resolveEffectiveReason(
                    cls,
                    cls.getClassInfo().getAliasShortName(),
                    shortAlias != null ? shortAlias : cls.getClassInfo().getShortName(),
                    classRenameReason
            );

            String[] effectiveFieldReasons = fieldOrder.length > 0 ? new String[fieldOrder.length] : null;
            for (int i = 0; i < fieldOrder.length; i++) {
                FieldNode f = fieldOrder[i];
                String baseAlias = (fieldAliases != null && fieldAliases[i] != null)
                        ? fieldAliases[i]
                        : f.getName();
                String baseReason = fieldRenameReasons != null ? fieldRenameReasons[i] : null;
                effectiveFieldReasons[i] = resolveEffectiveReason(f, f.getAlias(), baseAlias, baseReason);
            }

            String[] effectiveMethodReasons = methodNodes.length > 0 ? new String[methodNodes.length] : null;
            for (int j = 0; j < methodNodes.length; j++) {
                MethodNode m = methodNodes[j];
                String baseAlias = (methodAliases != null && methodAliases[j] != null)
                        ? methodAliases[j]
                        : m.getName();
                String baseReason = methodRenameReasons != null ? methodRenameReasons[j] : null;
                effectiveMethodReasons[j] = resolveEffectiveReason(m, m.getAlias(), baseAlias, baseReason);
            }

            if (cls.getState() != ProcessState.NOT_LOADED) {
                cls.unload();
                cls.setState(ProcessState.NOT_LOADED);
            }

            cls.setAccessFlags(classAccess);
            restoreFlagsMask(cls, classFlagsMask);
            applyRenameReason(cls, effectiveClsReason);
            restoreFieldOrder(cls);

            for (int i = 0; i < fieldOrder.length; i++) {
                FieldNode f = fieldOrder[i];
                f.setAccessFlags(fieldAccess[i]);
                restoreFlagsMask(f, fieldFlagsMasks != null ? fieldFlagsMasks[i] : 0L);
                f.remove(AType.FIELD_REPLACE);
                f.remove(AType.FIELD_INIT_INSN);
                EncodedValue baseConst = fieldConstValues != null ? fieldConstValues[i] : null;
                if (baseConst != null) {
                    f.addAttr(baseConst);
                } else {
                    f.remove(JadxAttrType.CONSTANT_VALUE);
                }
                applyRenameReason(f, effectiveFieldReasons[i]);
            }

            for (int j = 0; j < methodNodes.length; j++) {
                MethodNode m = methodNodes[j];
                m.setAccessFlags(methodAccess[j]);
                restoreFlagsMask(m, methodFlagsMasks != null ? methodFlagsMasks[j] : 0L);
                m.remove(AType.METHOD_INLINE);
                m.remove(AType.METHOD_REPLACE);
                applyRenameReason(m, effectiveMethodReasons[j]);
            }
        }

        private void restoreFieldOrder(ClassNode cls) {
            if (fieldOrder.length <= 1) {
                return;
            }
            List<FieldNode> live = cls.getFields();
            if (live.size() != fieldOrder.length) {
                return;
            }
            boolean matches = true;
            for (int i = 0; i < fieldOrder.length; i++) {
                if (live.get(i) != fieldOrder[i]) {
                    matches = false;
                    break;
                }
            }
            if (!matches) {
                live.clear();
                Collections.addAll(live, fieldOrder);
            }
        }

        private static String resolveEffectiveReason(AttrNode node,
                                                     String currentAlias,
                                                     String baselineExpectedAlias,
                                                     String baselineReason) {
            RenameReasonAttr currentRr = node.get(AType.RENAME_REASON);
            if (currentRr != null && !currentRr.getDescription().isEmpty()) {
                return currentRr.getDescription();
            }
            if (baselineReason != null && Objects.equals(currentAlias, baselineExpectedAlias)) {
                return baselineReason;
            }
            return null;
        }
    }
}
