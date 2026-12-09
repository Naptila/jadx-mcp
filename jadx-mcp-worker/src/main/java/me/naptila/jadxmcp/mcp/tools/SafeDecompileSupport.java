package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.DecompilationMode;
import jadx.api.ICodeInfo;
import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.plugins.input.data.annotations.EncodedValue;
import jadx.api.plugins.input.data.attributes.JadxAttrType;
import jadx.core.Jadx;
import jadx.core.ProcessClass;
import jadx.core.dex.attributes.AFlag;
import jadx.core.dex.attributes.AType;
import jadx.core.dex.attributes.AttrNode;
import jadx.core.dex.attributes.FieldInitInsnAttr;
import jadx.core.dex.attributes.nodes.AnonymousClassAttr;
import jadx.core.dex.attributes.nodes.DecompileModeOverrideAttr;
import jadx.core.dex.attributes.nodes.FieldReplaceAttr;
import jadx.core.dex.attributes.nodes.InlinedAttr;
import jadx.core.dex.attributes.nodes.MethodInlineAttr;
import jadx.core.dex.attributes.nodes.MethodOverrideAttr;
import jadx.core.dex.attributes.nodes.MethodReplaceAttr;
import jadx.core.dex.attributes.nodes.MethodThrowsAttr;
import jadx.core.dex.attributes.nodes.RenameReasonAttr;
import jadx.core.dex.attributes.nodes.SkipMethodArgsAttr;
import jadx.core.dex.info.AccessInfo;
import jadx.core.dex.info.ClassInfo;
import jadx.core.dex.info.FieldInfo;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.instructions.InvokeCustomNode;
import jadx.core.dex.instructions.args.ArgType;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.FieldNode;
import jadx.core.dex.nodes.InsnNode;
import jadx.core.dex.nodes.MethodNode;
import jadx.core.dex.nodes.ProcessState;
import jadx.core.dex.nodes.RootNode;
import jadx.core.dex.visitors.AbstractVisitor;
import jadx.core.dex.visitors.AnonymousClassVisitor;
import jadx.core.dex.visitors.IDexTreeVisitor;
import jadx.core.dex.visitors.ProcessAnonymous;
import jadx.core.dex.visitors.ProcessInstructionsVisitor;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.JadxSessionContext.OpenOptions;
import me.naptila.jadxmcp.mcp.JadxSessionContext.PoisonClassRecord;
import me.naptila.jadxmcp.mcp.internal.BoundedLruCodeCache;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Isolates single-class JADX decompilation from fatal {@link OutOfMemoryError} and {@link StackOverflowError}
 * spikes and supports cache-isolated per-call pipeline overrides ({@code mode}, {@code replace_consts},
 * {@code inline_methods}, {@code inline_anonymous}) without calling {@code deepUnload()} or mutating
 * {@code @Override} / default {@link BoundedLruCodeCache} entries.
 */
public final class SafeDecompileSupport {
    private static final Logger LOG = LoggerFactory.getLogger(SafeDecompileSupport.class);
    private static final double HIGH_HEAP_RATIO_FOR_GC = 0.82;
    private static final double SAFE_HEAP_RATIO_FOR_FALLBACK_RETRY = 0.70;
    private static final Object OVERRIDE_PIPELINE_LOCK = new Object();

    private SafeDecompileSupport() {
    }

    public static void addPipelineSchemaProperties(Map<String, JsonObject> props) {
        props.put("replace_consts", JsonSchemas.optionalBoolean(
                "Optional per-call override for constant replacement (set false to suppress R.* and static final constant substitutions like Token.ASSIGN_BITXOR)."
        ));
        props.put("inline_methods", JsonSchemas.optionalBoolean(
                "Optional per-call override for synthetic/accessor method inlining (set false to keep synthetic accessors and $r8$lambda$ helpers un-inlined)."
        ));
        props.put("inline_anonymous", JsonSchemas.optionalBoolean(
                "Optional per-call override for anonymous and D8 $$ExternalSyntheticLambda class inlining (set false to emit explicit constructor calls)."
        ));
    }

    public static PipelineOverrides parsePipelineOverrides(JsonObject arguments) {
        Boolean replaceConsts = ToolArguments.optionalBoolean(arguments, "replace_consts");
        Boolean inlineMethods = ToolArguments.optionalBoolean(arguments, "inline_methods");
        Boolean inlineAnonymous = ToolArguments.optionalBoolean(arguments, "inline_anonymous");
        return new PipelineOverrides(replaceConsts, inlineMethods, inlineAnonymous);
    }

    public static EffectivePipelineOptions resolveEffectiveOptions(JadxSessionContext session,
                                                                   String requestedMode,
                                                                   PipelineOverrides overrides) {
        OpenOptions ws = session.openOptions();
        PipelineOverrides ov = overrides != null ? overrides : PipelineOverrides.NONE;
        DecompilationMode effectiveModeEnum = "default".equals(requestedMode)
                ? ws.decompilationMode()
                : DecompilationMode.valueOf(requestedMode.toUpperCase(Locale.ROOT));
        String effectiveMode = effectiveModeEnum.name().toLowerCase(Locale.ROOT);
        boolean replaceConsts = ov.replaceConsts() != null ? ov.replaceConsts() : ws.replaceConsts();
        boolean inlineMethods = ov.inlineMethods() != null ? ov.inlineMethods() : ws.inlineMethods();
        boolean inlineAnonymous = ov.inlineAnonymous() != null ? ov.inlineAnonymous() : ws.inlineAnonymous();
        boolean customPipeline = !"default".equals(requestedMode)
                || replaceConsts != ws.replaceConsts()
                || inlineMethods != ws.inlineMethods()
                || inlineAnonymous != ws.inlineAnonymous();
        return new EffectivePipelineOptions(
                effectiveModeEnum,
                effectiveMode,
                replaceConsts,
                inlineMethods,
                inlineAnonymous,
                customPipeline
        );
    }

    public static JavaClass resolveCodeHost(JavaClass requestedClass, EffectivePipelineOptions effective) {
        ClassNode node = requestedClass.getClassNode();
        if (!effective.inlineAnonymous() && node.isTopClass()) {
            // Top-level D8 $$ExternalSyntheticLambda classes normally point getCodeParent() to their outer class
            // via InlinedAttr; when inline_anonymous=false, they generate standalone top-level source.
            return requestedClass;
        }
        if (!node.isInner()) {
            JavaClass codeParent = requestedClass.getCodeParent();
            if (codeParent != null && !codeParent.equals(requestedClass) && effective.inlineAnonymous()) {
                return codeParent;
            }
            return requestedClass;
        }
        JavaClass parent = requestedClass.getCodeParent();
        return parent != null ? parent : requestedClass.getTopParentClass();
    }

    public static DecompileOutcome decompile(JadxSessionContext session,
                                             JavaClass codeHost,
                                             String requestedMode,
                                             boolean allowFallbackRetry) {
        return decompile(session, codeHost, requestedMode, PipelineOverrides.NONE, allowFallbackRetry, false);
    }

    public static DecompileOutcome decompile(JadxSessionContext session,
                                             JavaClass codeHost,
                                             String requestedMode,
                                             PipelineOverrides overrides,
                                             boolean allowFallbackRetry) {
        return decompile(session, codeHost, requestedMode, overrides, allowFallbackRetry, true);
    }

    public static DecompileOutcome decompile(JadxSessionContext session,
                                             JavaClass codeHost,
                                             String requestedMode,
                                             PipelineOverrides overrides,
                                             boolean allowFallbackRetry,
                                             boolean resetDependenciesOnMiss) {
        EffectivePipelineOptions effective = resolveEffectiveOptions(session, requestedMode, overrides);
        String effectiveMode = effective.mode();
        ClassNode clsNode = codeHost.getClassNode();
        ClassNode topNode = clsNode.getTopParentClass();
        String rawName = codeHost.getRawName();

        PoisonClassRecord poisoned = session.getPoisonClass(rawName);
        if (poisoned != null && "bytecode_decode_oom".equals(poisoned.failureKind())) {
            return DecompileOutcome.failed(
                    effectiveMode,
                    effective,
                    poisoned.failureKind(),
                    poisoned.reason(),
                    poisoned.stackHint(),
                    true
            );
        }

        try {
            ICodeInfo codeInfo;
            if (!effective.cacheBypassed()) {
                BoundedLruCodeCache cache = session.codeCache();
                boolean cacheHit = cache != null
                        && (cache.contains(rawName) || cache.contains(codeHost.getFullName()));
                if (!cacheHit) {
                    if (resetDependenciesOnMiss || clsNode.getState() == ProcessState.GENERATED_AND_UNLOADED) {
                        session.restorePreDecompileStateForCluster(topNode, resetDependenciesOnMiss);
                    }
                }
                codeInfo = codeHost.getCodeInfo();
                if (!cacheHit) {
                    session.restorePostCodegenStateForTopClass(topNode);
                }
            } else if (overrides == null || overrides.isEmpty()) {
                // Pure mode-only override ('simple' / 'fallback' / 'auto' / 'restructure').
                DecompilationMode overrideMode = effective.modeEnum();
                if (overrideMode == DecompilationMode.SIMPLE || overrideMode == DecompilationMode.FALLBACK) {
                    try {
                        codeInfo = clsNode.decompileWithMode(overrideMode);
                    } finally {
                        session.restorePreDecompileStateForCluster(topNode, false);
                    }
                } else {
                    codeInfo = decompileWithCustomPipeline(session, clsNode, effective);
                }
            } else {
                codeInfo = decompileWithCustomPipeline(session, clsNode, effective);
            }
            String source = codeInfo != null && codeInfo.getCodeStr() != null ? codeInfo.getCodeStr() : "";
            return DecompileOutcome.succeeded(codeInfo, source, effectiveMode, null, effective);
        } catch (OutOfMemoryError oom) {
            String stackHint = summarizeTopFrames(oom, 8);
            unloadTransientState(session, codeHost, true, !effective.cacheBypassed());
            boolean decodeDesync = isBytecodeDecoderDesync(stackHint);
            String failureKind = decodeDesync ? "bytecode_decode_oom" : "decompile_oom";
            String reason = decodeDesync
                    ? "JADX bytecode instruction decoder hit a corrupt/desynchronized switch or constant allocation ("
                            + stackHint + "); Java decompilation is unavailable for this class, use get_class_smali."
                    : "JADX exhausted JVM heap headroom while restructuring " + codeHost.getFullName()
                            + " (" + stackHint + ").";
            LOG.warn("Contained OutOfMemoryError while decompiling {} (kind={}): {}",
                    codeHost.getFullName(), failureKind, stackHint);

            if (decodeDesync) {
                session.recordPoisonClass(new PoisonClassRecord(
                        rawName,
                        codeHost.getFullName(),
                        failureKind,
                        reason,
                        stackHint,
                        System.currentTimeMillis()
                ));
                return DecompileOutcome.failed(effectiveMode, effective, failureKind, reason, stackHint, true);
            }

            if (allowFallbackRetry
                    && !"fallback".equals(effectiveMode)
                    && currentHeapRatio() < SAFE_HEAP_RATIO_FOR_FALLBACK_RETRY) {
                try {
                    ICodeInfo fbInfo = clsNode.decompileWithMode(DecompilationMode.FALLBACK);
                    String fbSource = fbInfo != null && fbInfo.getCodeStr() != null ? fbInfo.getCodeStr() : "";
                    if (!fbSource.isBlank()) {
                        return DecompileOutcome.succeeded(fbInfo, fbSource, "fallback", effectiveMode, effective);
                    }
                } catch (OutOfMemoryError | StackOverflowError | RuntimeException retryErr) {
                    unloadTransientState(session, codeHost, true, !effective.cacheBypassed());
                }
            }

            session.recordPoisonClass(new PoisonClassRecord(
                    rawName,
                    codeHost.getFullName(),
                    failureKind,
                    reason,
                    stackHint,
                    System.currentTimeMillis()
            ));
            return DecompileOutcome.failed(effectiveMode, effective, failureKind, reason, stackHint, true);
        } catch (StackOverflowError soe) {
            String stackHint = summarizeTopFrames(soe, 6);
            unloadTransientState(session, codeHost, false, !effective.cacheBypassed());
            String reason = "JADX hit deep recursion (StackOverflowError) while restructuring "
                    + codeHost.getFullName() + " (" + stackHint + ").";
            LOG.warn("Contained StackOverflowError while decompiling {}: {}", codeHost.getFullName(), stackHint);
            if (allowFallbackRetry && !"fallback".equals(effectiveMode)) {
                try {
                    ICodeInfo fbInfo = clsNode.decompileWithMode(DecompilationMode.FALLBACK);
                    String fbSource = fbInfo != null && fbInfo.getCodeStr() != null ? fbInfo.getCodeStr() : "";
                    if (!fbSource.isBlank()) {
                        return DecompileOutcome.succeeded(fbInfo, fbSource, "fallback", effectiveMode, effective);
                    }
                } catch (OutOfMemoryError | StackOverflowError | RuntimeException retryErr) {
                    unloadTransientState(session, codeHost, false, !effective.cacheBypassed());
                }
            }
            session.recordPoisonClass(new PoisonClassRecord(
                    rawName,
                    codeHost.getFullName(),
                    "decompile_stack_overflow",
                    reason,
                    stackHint,
                    System.currentTimeMillis()
            ));
            return DecompileOutcome.failed(effectiveMode, effective, "decompile_stack_overflow", reason, stackHint, true);
        } catch (Exception | LinkageError ex) {
            unloadTransientState(session, codeHost, false, !effective.cacheBypassed());
            String msg = ToolErrors.safeExceptionMessage(ex);
            return DecompileOutcome.failed(effectiveMode, effective, "decompile_exception", msg, ex.getClass().getSimpleName(), false);
        }
    }

    /**
     * Executes an isolated one-off decompilation pass pipeline on {@code hostTopClass} without touching
     * {@link BoundedLruCodeCache}, while snapshotting and restoring all pinned attributes, flags, aliases,
     * dependencies, and {@code ConstStorage} maps across the class cluster.
     */
    private static ICodeInfo decompileWithCustomPipeline(JadxSessionContext session,
                                                         ClassNode targetCls,
                                                         EffectivePipelineOptions effective) {
        ClassNode hostTop = targetCls.getTopParentClass();
        JadxDecompiler decompiler = session.requireDecompiler();
        RootNode root = decompiler.getRoot();
        JadxArgs liveArgs = session.requireArgs();
        OpenOptions wsOpts = session.openOptions();

        synchronized (OVERRIDE_PIPELINE_LOCK) {
            Map<ClassNode, ProcessState> preNonIdleTopStates = new IdentityHashMap<>();
            for (ClassNode top : root.getClasses(false)) {
                ProcessState st = top.getState();
                if (st != ProcessState.NOT_LOADED) {
                    preNonIdleTopStates.put(top, st);
                }
            }

            Set<ClassNode> cluster = collectOverrideCluster(hostTop);
            // Reset every class in the target cluster (including dependencies, codegenDeps, and inner/synthetic
            // classes) to clean post-preDecompile baseline state BEFORE snapshotting so we never capture dirty
            // PROCESS_COMPLETE attributes or wipe restored pre-decompile AFlags via a post-snapshot unload().
            for (ClassNode c : cluster) {
                session.restorePreDecompileStateForClass(c);
            }

            Map<ClassNode, ClassStateSnapshot> snapshots = new LinkedHashMap<>(cluster.size());
            for (ClassNode c : cluster) {
                snapshots.put(c, ClassStateSnapshot.capture(c));
            }

            boolean savedReplaceConsts = liveArgs.isReplaceConsts();
            boolean savedInlineMethods = liveArgs.isInlineMethods();
            boolean savedInlineAnon = liveArgs.isInlineAnonymousClasses();
            DecompilationMode savedMode = liveArgs.getDecompilationMode();

            try {
                // 1. Apply ConstStorage and JadxArgs settings for this call.
                if (effective.replaceConsts() != wsOpts.replaceConsts() || savedReplaceConsts != effective.replaceConsts()) {
                    session.applyReplaceConstsState(effective.replaceConsts());
                }
                liveArgs.setInlineMethods(effective.inlineMethods());
                liveArgs.setInlineAnonymousClasses(effective.inlineAnonymous());
                liveArgs.setDecompilationMode(effective.modeEnum());

                // 2. Adjust pre-decompile inline/anonymous markers across the target cluster.
                if (!effective.inlineAnonymous()) {
                    for (ClassNode c : cluster) {
                        c.remove(AType.ANONYMOUS_CLASS);
                        c.remove(AType.INLINED);
                        if (!c.getInlinedClasses().isEmpty()) {
                            c.getInlinedClasses().clear();
                        }
                        // Un-suppress anonymous/D8-lambda classes so they are emitted or referenced as explicit types.
                        if (snapshots.get(c).hadAnonymousAttr() || c.getName().contains("$$ExternalSyntheticLambda")) {
                            c.remove(AFlag.DONT_GENERATE);
                        }
                        for (MethodNode m : c.getMethods()) {
                            m.remove(AFlag.ANONYMOUS_CONSTRUCTOR);
                            if (m.isConstructor()) {
                                m.remove(AFlag.METHOD_CANDIDATE_FOR_INLINE);
                            }
                        }
                        for (FieldNode f : c.getFields()) {
                            f.remove(AFlag.INLINE_INSTANCE_FIELD);
                            f.remove(AType.FIELD_REPLACE);
                        }
                    }
                } else if (!wsOpts.inlineAnonymous()) {
                    // Workspace opened with inline_anonymous=false, per-call override inline_anonymous=true.
                    applyTemporaryAnonymousMarking(cluster);
                }

                if (!effective.inlineMethods()) {
                    for (ClassNode c : cluster) {
                        for (MethodNode m : c.getMethods()) {
                            m.remove(AType.METHOD_INLINE);
                            m.remove(AType.METHOD_REPLACE);
                            m.remove(AFlag.METHOD_CANDIDATE_FOR_INLINE);
                            if (m.getAccessFlags().isSynthetic() && !m.isNoCode()) {
                                m.remove(AFlag.DONT_GENERATE);
                            }
                        }
                    }
                } else if (!wsOpts.inlineMethods()) {
                    // Workspace opened with inline_methods=false, per-call override inline_methods=true.
                    for (ClassNode c : cluster) {
                        for (MethodNode m : c.getMethods()) {
                            if (isEligibleForMethodInline(m, effective.inlineAnonymous())) {
                                m.add(AFlag.METHOD_CANDIDATE_FOR_INLINE);
                            }
                        }
                    }
                }

                // 3. Build isolated ProcessClass pass pipeline (filtering out AnonymousClassVisitor / InvokeCustom
                // inline flags as requested) and mirror JADX ProcessClass.generateCode execution order.
                List<IDexTreeVisitor> passes = buildOverridePasses(liveArgs, effective);
                ProcessClass overrideProcessor = new ProcessClass(passes);
                overrideProcessor.initPasses(root);

                if (effective.modeEnum() == DecompilationMode.SIMPLE || effective.modeEnum() == DecompilationMode.FALLBACK) {
                    hostTop.addAttr(new DecompileModeOverrideAttr(effective.modeEnum()));
                }

                for (ClassNode depCls : new ArrayList<>(hostTop.getDependencies())) {
                    ClassNode depTop = depCls.getTopParentClass();
                    if (depTop != hostTop) {
                        overrideProcessor.forceProcess(depTop);
                    }
                }

                if (effective.inlineAnonymous() && !hostTop.getCodegenDeps().isEmpty()) {
                    overrideProcessor.forceProcess(hostTop);
                    for (ClassNode dep : new ArrayList<>(hostTop.getCodegenDeps())) {
                        ClassNode depTop = dep.getTopParentClass();
                        if (depTop != hostTop) {
                            overrideProcessor.forceProcess(depTop);
                        }
                    }
                    for (ClassNode inl : new ArrayList<>(hostTop.getInlinedClasses())) {
                        ClassNode inlTop = inl.getTopParentClass();
                        if (inlTop != hostTop) {
                            overrideProcessor.forceProcess(inlTop);
                        }
                    }
                }

                ICodeInfo result = overrideProcessor.forceGenerateCode(hostTop);
                return result != null ? result : ICodeInfo.EMPTY;
            } finally {
                hostTop.remove(AType.DECOMPILE_MODE_OVERRIDE);
                for (Map.Entry<ClassNode, ClassStateSnapshot> entry : snapshots.entrySet()) {
                    ClassNode cls = entry.getKey();
                    try {
                        cls.unload();
                        session.restorePreDecompileStateForClass(cls);
                        entry.getValue().restore(cls);
                    } catch (Throwable ignored) {
                        // Best-effort per-class state restoration.
                    }
                }
                for (ClassNode top : root.getClasses(false)) {
                    if (snapshots.containsKey(top)) {
                        continue;
                    }
                    ProcessState curState = top.getState();
                    if (curState != ProcessState.NOT_LOADED && preNonIdleTopStates.get(top) != curState) {
                        try {
                            session.restorePreDecompileStateForCluster(top, false);
                        } catch (Throwable ignored) {
                            // Best-effort transitive dependency rollback.
                        }
                    }
                }
                liveArgs.setDecompilationMode(savedMode);
                liveArgs.setInlineMethods(savedInlineMethods);
                liveArgs.setInlineAnonymousClasses(savedInlineAnon);
                try {
                    session.applyReplaceConstsState(wsOpts.replaceConsts());
                } catch (Throwable ignored) {
                    liveArgs.setReplaceConsts(savedReplaceConsts);
                }
            }
        }
    }

    private static List<IDexTreeVisitor> buildOverridePasses(JadxArgs baseArgs, EffectivePipelineOptions effective) {
        JadxArgs passArgs = new JadxArgs();
        passArgs.setDecompilationMode(effective.modeEnum());
        passArgs.setDebugInfo(baseArgs.isDebugInfo());
        passArgs.setCommentsLevel(baseArgs.getCommentsLevel());
        passArgs.setExtractFinally(baseArgs.isExtractFinally());
        passArgs.setInlineMethods(effective.inlineMethods());
        passArgs.setInlineAnonymousClasses(effective.inlineAnonymous());
        passArgs.setReplaceConsts(effective.replaceConsts());
        passArgs.setRestoreSwitchOverString(baseArgs.isRestoreSwitchOverString());
        passArgs.setUseKotlinMethodsForVarNames(baseArgs.getUseKotlinMethodsForVarNames());
        passArgs.setShowInconsistentCode(baseArgs.isShowInconsistentCode());
        passArgs.setUseImports(baseArgs.isUseImports());
        passArgs.setRespectBytecodeAccModifiers(baseArgs.isRespectBytecodeAccModifiers());

        List<IDexTreeVisitor> rawPasses = Jadx.getPassesList(passArgs);
        List<IDexTreeVisitor> filtered = new ArrayList<>(rawPasses.size() + 1);
        for (IDexTreeVisitor visitor : rawPasses) {
            if (!effective.inlineAnonymous() && visitor instanceof AnonymousClassVisitor) {
                continue;
            }
            filtered.add(visitor);
            if ((!effective.inlineMethods() || !effective.inlineAnonymous())
                    && visitor instanceof ProcessInstructionsVisitor) {
                filtered.add(new DisableInvokeCustomInlineVisitor());
            }
        }
        return filtered;
    }

    private static Set<ClassNode> collectOverrideCluster(ClassNode hostTop) {
        Set<ClassNode> cluster = new LinkedHashSet<>();
        addClassWithInnersAndInlined(hostTop, cluster);
        for (ClassNode dep : hostTop.getCodegenDeps()) {
            addClassWithInnersAndInlined(dep.getTopParentClass(), cluster);
        }
        for (ClassNode dep : hostTop.getDependencies()) {
            addClassWithInnersAndInlined(dep.getTopParentClass(), cluster);
        }
        // Also include direct synthetic/inner callee top classes of cluster methods.
        for (ClassNode existing : new ArrayList<>(cluster)) {
            for (MethodNode mth : existing.getMethods()) {
                for (MethodNode used : mth.getUsed()) {
                    ClassNode usedTop = used.getTopParentClass();
                    if (usedTop != null && (usedTop.getAccessFlags().isSynthetic()
                            || usedTop.getClassInfo().getShortName().contains("$"))) {
                        addClassWithInnersAndInlined(usedTop, cluster);
                    }
                }
            }
        }
        return cluster;
    }

    private static void addClassWithInnersAndInlined(ClassNode cls, Set<ClassNode> sink) {
        if (cls == null || !sink.add(cls)) {
            return;
        }
        for (ClassNode inner : cls.getInnerClasses()) {
            addClassWithInnersAndInlined(inner, sink);
        }
        for (ClassNode inlined : cls.getInlinedClasses()) {
            addClassWithInnersAndInlined(inlined, sink);
            if (inlined.getTopParentClass() != inlined) {
                addClassWithInnersAndInlined(inlined.getTopParentClass(), sink);
            }
        }
    }

    private static boolean isEligibleForMethodInline(MethodNode mth, boolean inlineAnonymous) {
        if (mth.isNoCode() || mth.contains(AFlag.DONT_GENERATE)) {
            return false;
        }
        AccessInfo af = mth.getAccessFlags();
        boolean isSynthetic = af.isSynthetic() || mth.getName().contains("$");
        if (!isSynthetic) {
            return false;
        }
        return af.isStatic() || (mth.isConstructor() && inlineAnonymous);
    }

    private static void applyTemporaryAnonymousMarking(Set<ClassNode> cluster) {
        try {
            Method procMth = ProcessAnonymous.class.getDeclaredMethod("processClass", ClassNode.class);
            procMth.setAccessible(true);
            for (ClassNode c : cluster) {
                procMth.invoke(null, c);
            }
        } catch (ReflectiveOperationException ignored) {
            // Best-effort anonymous marking when workspace was opened with inline_anonymous=false.
        }
    }

    /**
     * Prevents {@code CustomLambdaCall} from hiding synthetic {@code lambda$...} methods and inlining
     * {@link InvokeCustomNode} bodies when {@code inline_methods=false} or {@code inline_anonymous=false}.
     */
    private static final class DisableInvokeCustomInlineVisitor extends AbstractVisitor {
        @Override
        public void visit(MethodNode mth) {
            InsnNode[] insns = mth.getInstructions();
            if (insns == null) {
                return;
            }
            for (InsnNode insn : insns) {
                if (insn instanceof InvokeCustomNode custom && custom.isInlineInsn()) {
                    custom.setInlineInsn(false);
                    InsnNode callInsn = custom.getCallInsn();
                    if (callInsn != null) {
                        MethodNode target = mth.root().resolveMethod(custom.getImplMthInfo());
                        if (target != null) {
                            target.remove(AFlag.DONT_GENERATE);
                        }
                    }
                    for (MethodNode sibling : mth.getParentClass().getMethods()) {
                        if (sibling.getAccessFlags().isSynthetic()) {
                            sibling.remove(AFlag.DONT_GENERATE);
                        }
                    }
                }
            }
        }
    }

    public static JsonObject toEffectiveOptionsJson(EffectivePipelineOptions opts) {
        JsonObject obj = new JsonObject();
        obj.addProperty("mode", opts.mode());
        obj.addProperty("replace_consts", opts.replaceConsts());
        obj.addProperty("inline_methods", opts.inlineMethods());
        obj.addProperty("inline_anonymous", opts.inlineAnonymous());
        obj.addProperty("cache_bypassed", opts.cacheBypassed());
        return obj;
    }

    /**
     * Safely evicts only cached {@link ICodeInfo} and temporary method IR without calling
     * {@code ClassNode.deepUnload()} (which would destroy {@code @Override} and {@code RenameReasonAttr}).
     */
    public static void unloadTransientState(JadxSessionContext session, JavaClass cls, boolean checkHeapPressure) {
        unloadTransientState(session, cls, checkHeapPressure, true);
    }

    public static void unloadTransientState(JadxSessionContext session,
                                            JavaClass cls,
                                            boolean checkHeapPressure,
                                            boolean evictDefaultCache) {
        if (cls != null) {
            try {
                ClassNode node = cls.getClassNode();
                node.unload();
                if (evictDefaultCache) {
                    node.unloadFromCache();
                }
                session.restorePreDecompileStateForCluster(node.getTopParentClass());
            } catch (Throwable ignored) {
                // Best-effort IR unload.
            }
            if (evictDefaultCache) {
                BoundedLruCodeCache cache = session.codeCache();
                if (cache != null) {
                    cache.remove(cls.getFullName());
                    cache.remove(cls.getRawName());
                }
            }
        }
        if (checkHeapPressure && currentHeapRatio() >= HIGH_HEAP_RATIO_FOR_GC) {
            if (evictDefaultCache) {
                BoundedLruCodeCache cache = session.codeCache();
                if (cache != null) {
                    cache.clear();
                }
            }
            System.gc();
        }
    }

    /**
     * Unloads transient {@link ProcessState#PROCESS_COMPLETE} dependency classes when heap pressure rises
     * during large batch sweeps (such as {@code export_sources} or {@code search_code}), restoring their
     * baseline pre-decompile flags without touching {@link BoundedLruCodeCache} or {@code @Override} attributes.
     */
    public static void releaseProcessedDependenciesUnderPressure(JadxSessionContext session) {
        if (currentHeapRatio() < SAFE_HEAP_RATIO_FOR_FALLBACK_RETRY) {
            return;
        }
        JadxDecompiler decompiler = session.requireDecompiler();
        for (ClassNode clsNode : decompiler.getRoot().getClasses(false)) {
            if (clsNode.getState() == ProcessState.PROCESS_COMPLETE) {
                try {
                    clsNode.unload();
                    session.restorePreDecompileStateForCluster(clsNode);
                } catch (Throwable ignored) {
                    // Best-effort dependency IR unload.
                }
            }
        }
        if (currentHeapRatio() >= HIGH_HEAP_RATIO_FOR_GC) {
            System.gc();
        }
    }

    public static JsonObject failureDiagnosticItem(DecompileOutcome outcome) {
        JsonObject item = new JsonObject();
        item.addProperty("level", "ERROR");
        item.addProperty("pass", outcome.failureKind());
        item.add("insn_offset", JsonNull.INSTANCE);
        item.addProperty("message", outcome.errorMessage() != null ? outcome.errorMessage() : "Decompilation failed");
        if (outcome.stackHint() != null && !outcome.stackHint().isBlank()) {
            item.addProperty("cause", outcome.stackHint());
        } else {
            item.add("cause", JsonNull.INSTANCE);
        }
        return item;
    }

    public static void appendOutcomeDiagnostic(JsonArray diagnostics, DecompileOutcome outcome) {
        if (diagnostics != null && !outcome.ok()) {
            diagnostics.add(failureDiagnosticItem(outcome));
        }
    }

    private static boolean isBytecodeDecoderDesync(String stackHint) {
        if (stackHint == null) {
            return false;
        }
        return stackHint.contains("LookupSwitchDecoder")
                || stackHint.contains("PackedSwitchDecoder")
                || stackHint.contains("SwitchDecoder")
                || stackHint.contains("JavaCodeReader")
                || stackHint.contains("DexInsnFormat");
    }

    private static String summarizeTopFrames(Throwable throwable, int maxFrames) {
        StackTraceElement[] frames = throwable.getStackTrace();
        if (frames == null || frames.length == 0) {
            return throwable.getClass().getSimpleName();
        }
        StringBuilder sb = new StringBuilder(throwable.getClass().getSimpleName());
        int limit = Math.min(maxFrames, frames.length);
        for (int i = 0; i < limit; i++) {
            StackTraceElement f = frames[i];
            String clsName = f.getClassName();
            int dot = clsName.lastIndexOf('.');
            String simple = dot >= 0 ? clsName.substring(dot + 1) : clsName;
            sb.append(i == 0 ? " at " : " <- ")
                    .append(simple)
                    .append('.')
                    .append(f.getMethodName())
                    .append(':')
                    .append(f.getLineNumber());
        }
        return sb.toString();
    }

    private static double currentHeapRatio() {
        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory();
        if (max <= 0 || max == Long.MAX_VALUE) {
            return 0.0;
        }
        long used = rt.totalMemory() - rt.freeMemory();
        return (double) used / (double) max;
    }

    private static EnumSet<AFlag> captureFlags(AttrNode node) {
        EnumSet<AFlag> set = EnumSet.noneOf(AFlag.class);
        for (AFlag flag : AFlag.values()) {
            if (node.contains(flag)) {
                set.add(flag);
            }
        }
        return set;
    }

    private static void restoreFlags(AttrNode node, EnumSet<AFlag> saved) {
        for (AFlag flag : AFlag.values()) {
            if (saved.contains(flag)) {
                if (!node.contains(flag)) {
                    node.add(flag);
                }
            } else if (node.contains(flag)) {
                node.remove(flag);
            }
        }
    }

    private record FieldStateSnapshot(
            FieldNode field,
            int defPos,
            String alias,
            ArgType type,
            AccessInfo accessFlags,
            EnumSet<AFlag> flags,
            EncodedValue constValue,
            FieldReplaceAttr fieldReplaceAttr,
            FieldInitInsnAttr fieldInitAttr,
            RenameReasonAttr renameReasonAttr,
            List<MethodNode> useIn
    ) {
        static FieldStateSnapshot capture(FieldNode f) {
            FieldInfo fi = f.getFieldInfo();
            RenameReasonAttr rr = f.get(AType.RENAME_REASON);
            return new FieldStateSnapshot(
                    f,
                    f.getDefPosition(),
                    fi.hasAlias() ? fi.getAlias() : null,
                    f.getType(),
                    f.getAccessFlags(),
                    captureFlags(f),
                    f.get(JadxAttrType.CONSTANT_VALUE),
                    f.get(AType.FIELD_REPLACE),
                    f.get(AType.FIELD_INIT_INSN),
                    rr != null ? new RenameReasonAttr(rr.getDescription()) : null,
                    new ArrayList<>(f.getUseIn())
            );
        }

        void restore() {
            field.setDefPosition(defPos);
            FieldInfo fi = field.getFieldInfo();
            if (alias != null) {
                fi.setAlias(alias);
            } else {
                fi.removeAlias();
            }
            if (!Objects.equals(field.getType(), type)) {
                field.updateType(type);
            }
            field.setAccessFlags(accessFlags);
            restoreFlags(field, flags);
            if (constValue != null) {
                field.addAttr(constValue);
            } else {
                field.remove(JadxAttrType.CONSTANT_VALUE);
            }
            if (fieldReplaceAttr != null) {
                field.addAttr(fieldReplaceAttr);
            } else {
                field.remove(AType.FIELD_REPLACE);
            }
            if (fieldInitAttr != null) {
                field.addAttr(fieldInitAttr);
            } else {
                field.remove(AType.FIELD_INIT_INSN);
            }
            if (renameReasonAttr != null) {
                field.addAttr(renameReasonAttr);
            } else {
                field.remove(AType.RENAME_REASON);
            }
            field.setUseIn(new ArrayList<>(useIn));
        }
    }

    private record MethodStateSnapshot(
            MethodNode method,
            int defPos,
            String alias,
            AccessInfo accessFlags,
            EnumSet<AFlag> flags,
            MethodInlineAttr inlineAttr,
            MethodReplaceAttr replaceAttr,
            SkipMethodArgsAttr skipArgsAttr,
            MethodThrowsAttr throwsAttr,
            MethodOverrideAttr overrideAttr,
            RenameReasonAttr renameReasonAttr,
            List<MethodNode> useIn
    ) {
        static MethodStateSnapshot capture(MethodNode m) {
            MethodInfo mi = m.getMethodInfo();
            RenameReasonAttr rr = m.get(AType.RENAME_REASON);
            return new MethodStateSnapshot(
                    m,
                    m.getDefPosition(),
                    mi.hasAlias() ? mi.getAlias() : null,
                    m.getAccessFlags(),
                    captureFlags(m),
                    m.get(AType.METHOD_INLINE),
                    m.get(AType.METHOD_REPLACE),
                    m.get(AType.SKIP_MTH_ARGS),
                    m.get(AType.METHOD_THROWS),
                    m.get(AType.METHOD_OVERRIDE),
                    rr != null ? new RenameReasonAttr(rr.getDescription()) : null,
                    new ArrayList<>(m.getUseIn())
            );
        }

        void restore() {
            method.setDefPosition(defPos);
            MethodInfo mi = method.getMethodInfo();
            if (alias != null) {
                mi.setAlias(alias);
            } else {
                mi.removeAlias();
            }
            method.setAccessFlags(accessFlags);
            restoreFlags(method, flags);
            if (inlineAttr != null) {
                method.addAttr(inlineAttr);
            } else {
                method.remove(AType.METHOD_INLINE);
            }
            if (replaceAttr != null) {
                method.addAttr(replaceAttr);
            } else {
                method.remove(AType.METHOD_REPLACE);
            }
            if (skipArgsAttr != null) {
                method.addAttr(skipArgsAttr);
            } else {
                method.remove(AType.SKIP_MTH_ARGS);
            }
            if (throwsAttr != null) {
                method.addAttr(throwsAttr);
            } else {
                method.remove(AType.METHOD_THROWS);
            }
            if (overrideAttr != null) {
                method.addAttr(overrideAttr);
            } else {
                method.remove(AType.METHOD_OVERRIDE);
            }
            if (renameReasonAttr != null) {
                method.addAttr(renameReasonAttr);
            } else {
                method.remove(AType.RENAME_REASON);
            }
            method.setUseIn(new ArrayList<>(useIn));
        }
    }

    private record ClassStateSnapshot(
            ProcessState state,
            int defPos,
            String shortAlias,
            String pkgAlias,
            AccessInfo accessFlags,
            EnumSet<AFlag> flags,
            AnonymousClassAttr anonymousAttr,
            InlinedAttr inlinedAttr,
            RenameReasonAttr renameReasonAttr,
            List<FieldNode> fieldOrder,
            List<ClassNode> inlinedClasses,
            List<ClassNode> codegenDeps,
            List<ClassNode> dependencies,
            List<ClassNode> useIn,
            List<MethodNode> useInMth,
            List<FieldStateSnapshot> fields,
            List<MethodStateSnapshot> methods
    ) {
        static ClassStateSnapshot capture(ClassNode cls) {
            ClassInfo clsInfo = cls.getClassInfo();
            String shortAlias = !clsInfo.getAliasShortName().equals(clsInfo.getShortName())
                    ? clsInfo.getAliasShortName()
                    : null;
            String pkgAlias = (!clsInfo.isInner() && clsInfo.hasAliasPkg())
                    ? clsInfo.getAliasPkg()
                    : null;
            List<FieldStateSnapshot> fieldSnaps = new ArrayList<>(cls.getFields().size());
            for (FieldNode f : cls.getFields()) {
                fieldSnaps.add(FieldStateSnapshot.capture(f));
            }
            List<MethodStateSnapshot> methodSnaps = new ArrayList<>(cls.getMethods().size());
            for (MethodNode m : cls.getMethods()) {
                methodSnaps.add(MethodStateSnapshot.capture(m));
            }
            RenameReasonAttr rr = cls.get(AType.RENAME_REASON);
            return new ClassStateSnapshot(
                    cls.getState(),
                    cls.getDefPosition(),
                    shortAlias,
                    pkgAlias,
                    cls.getAccessFlags(),
                    captureFlags(cls),
                    cls.get(AType.ANONYMOUS_CLASS),
                    cls.get(AType.INLINED),
                    rr != null ? new RenameReasonAttr(rr.getDescription()) : null,
                    new ArrayList<>(cls.getFields()),
                    new ArrayList<>(cls.getInlinedClasses()),
                    new ArrayList<>(cls.getCodegenDeps()),
                    new ArrayList<>(cls.getDependencies()),
                    new ArrayList<>(cls.getUseIn()),
                    new ArrayList<>(cls.getUseInMth()),
                    fieldSnaps,
                    methodSnaps
            );
        }

        boolean hadAnonymousAttr() {
            return anonymousAttr != null;
        }

        void restore(ClassNode cls) {
            // Unloaded classes should return to GENERATED_AND_UNLOADED or NOT_LOADED so subsequent default
            // decompilations never assume unloaded IR is still resident in PROCESS_COMPLETE state.
            ProcessState restoredState = (state == ProcessState.PROCESS_COMPLETE || state == ProcessState.PROCESS_STARTED || state == ProcessState.LOADED)
                    ? ProcessState.NOT_LOADED
                    : state;
            cls.setState(restoredState);
            cls.setDefPosition(defPos);
            ClassInfo clsInfo = cls.getClassInfo();
            String curShort = clsInfo.getAliasShortName();
            String targetShort = shortAlias != null ? shortAlias : clsInfo.getShortName();
            String curPkg = (!clsInfo.isInner() && clsInfo.hasAliasPkg()) ? clsInfo.getAliasPkg() : null;
            if (!Objects.equals(curShort, targetShort) || !Objects.equals(curPkg, pkgAlias)) {
                clsInfo.removeAlias();
                if (!clsInfo.isInner() && pkgAlias != null) {
                    clsInfo.changePkg(pkgAlias);
                }
                if (shortAlias != null) {
                    clsInfo.changeShortName(shortAlias);
                }
            }
            cls.setAccessFlags(accessFlags);
            restoreFlags(cls, flags);

            if (anonymousAttr != null) {
                cls.addAttr(anonymousAttr);
            } else {
                cls.remove(AType.ANONYMOUS_CLASS);
            }
            if (inlinedAttr != null) {
                cls.addAttr(inlinedAttr);
            } else {
                cls.remove(AType.INLINED);
            }
            if (renameReasonAttr != null) {
                cls.addAttr(renameReasonAttr);
            } else {
                cls.remove(AType.RENAME_REASON);
            }

            List<FieldNode> liveFields = cls.getFields();
            if (liveFields.size() == fieldOrder.size() && !liveFields.equals(fieldOrder)) {
                liveFields.clear();
                liveFields.addAll(fieldOrder);
            }

            if (!cls.getInlinedClasses().isEmpty() || !inlinedClasses.isEmpty()) {
                if (!cls.getInlinedClasses().isEmpty()) {
                    cls.getInlinedClasses().clear();
                    Collections.addAll(cls.getInlinedClasses(), inlinedClasses.toArray(new ClassNode[0]));
                } else {
                    for (ClassNode inl : inlinedClasses) {
                        cls.addInlinedClass(inl);
                    }
                }
            }
            cls.setCodegenDeps(new ArrayList<>(codegenDeps));
            cls.setDependencies(new ArrayList<>(dependencies));
            cls.setUseIn(new ArrayList<>(useIn));
            cls.setUseInMth(new ArrayList<>(useInMth));

            for (FieldStateSnapshot f : fields) {
                f.restore();
            }
            for (MethodStateSnapshot m : methods) {
                m.restore();
            }
        }
    }

    public record PipelineOverrides(
            Boolean replaceConsts,
            Boolean inlineMethods,
            Boolean inlineAnonymous
    ) {
        public static final PipelineOverrides NONE = new PipelineOverrides(null, null, null);

        public boolean isEmpty() {
            return replaceConsts == null && inlineMethods == null && inlineAnonymous == null;
        }
    }

    public record EffectivePipelineOptions(
            DecompilationMode modeEnum,
            String mode,
            boolean replaceConsts,
            boolean inlineMethods,
            boolean inlineAnonymous,
            boolean cacheBypassed
    ) {}

    public record DecompileOutcome(
            boolean ok,
            ICodeInfo codeInfo,
            String source,
            String effectiveMode,
            String degradedFromMode,
            EffectivePipelineOptions effectiveOptions,
            String failureKind,
            String errorMessage,
            String stackHint,
            boolean poisoned
    ) {
        static DecompileOutcome succeeded(ICodeInfo codeInfo,
                                          String source,
                                          String effectiveMode,
                                          String degradedFromMode,
                                          EffectivePipelineOptions effectiveOptions) {
            return new DecompileOutcome(
                    true,
                    codeInfo,
                    source,
                    effectiveMode,
                    degradedFromMode,
                    effectiveOptions,
                    null,
                    null,
                    null,
                    false
            );
        }

        static DecompileOutcome failed(String effectiveMode,
                                       EffectivePipelineOptions effectiveOptions,
                                       String failureKind,
                                       String errorMessage,
                                       String stackHint,
                                       boolean poisoned) {
            return new DecompileOutcome(
                    false,
                    null,
                    "",
                    effectiveMode,
                    null,
                    effectiveOptions,
                    failureKind,
                    errorMessage,
                    stackHint,
                    poisoned
            );
        }
    }
}
