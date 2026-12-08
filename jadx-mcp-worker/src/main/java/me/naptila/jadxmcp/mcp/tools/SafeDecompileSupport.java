package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.DecompilationMode;
import jadx.api.ICodeInfo;
import jadx.api.JavaClass;
import jadx.core.dex.nodes.ClassNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.JadxSessionContext.PoisonClassRecord;
import me.naptila.jadxmcp.mcp.internal.BoundedLruCodeCache;
import me.naptila.jadxmcp.mcp.util.ToolErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * Isolates single-class JADX decompilation from fatal {@link OutOfMemoryError} and {@link StackOverflowError}
 * spikes (such as {@code LookupSwitchDecoder} desynchronization after {@code METHOD_HANDLE} constants),
 * immediately unloading transient IR and preserving the live Worker session and user code-data.
 */
public final class SafeDecompileSupport {
    private static final Logger LOG = LoggerFactory.getLogger(SafeDecompileSupport.class);
    private static final double HIGH_HEAP_RATIO_FOR_GC = 0.82;
    private static final double SAFE_HEAP_RATIO_FOR_FALLBACK_RETRY = 0.70;

    private SafeDecompileSupport() {
    }

    public static DecompileOutcome decompile(JadxSessionContext session,
                                             JavaClass codeHost,
                                             String requestedMode,
                                             boolean allowFallbackRetry) {
        String effectiveMode = "default".equals(requestedMode)
                ? session.openOptions().decompilationMode().name().toLowerCase(Locale.ROOT)
                : requestedMode.toLowerCase(Locale.ROOT);
        ClassNode clsNode = codeHost.getClassNode();
        String rawName = codeHost.getRawName();

        PoisonClassRecord poisoned = session.getPoisonClass(rawName);
        if (poisoned != null && "bytecode_decode_oom".equals(poisoned.failureKind())) {
            return DecompileOutcome.failed(
                    effectiveMode,
                    poisoned.failureKind(),
                    poisoned.reason(),
                    poisoned.stackHint(),
                    true
            );
        }

        try {
            ICodeInfo codeInfo;
            if ("default".equals(requestedMode)) {
                codeInfo = codeHost.getCodeInfo();
            } else {
                DecompilationMode override = DecompilationMode.valueOf(requestedMode.toUpperCase(Locale.ROOT));
                codeInfo = clsNode.decompileWithMode(override);
            }
            String source = codeInfo != null && codeInfo.getCodeStr() != null ? codeInfo.getCodeStr() : "";
            return DecompileOutcome.succeeded(codeInfo, source, effectiveMode, null);
        } catch (OutOfMemoryError oom) {
            String stackHint = summarizeTopFrames(oom, 8);
            unloadTransientState(session, codeHost, true);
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
                return DecompileOutcome.failed(effectiveMode, failureKind, reason, stackHint, true);
            }

            if (allowFallbackRetry
                    && !"fallback".equals(effectiveMode)
                    && currentHeapRatio() < SAFE_HEAP_RATIO_FOR_FALLBACK_RETRY) {
                try {
                    ICodeInfo fbInfo = clsNode.decompileWithMode(DecompilationMode.FALLBACK);
                    String fbSource = fbInfo != null && fbInfo.getCodeStr() != null ? fbInfo.getCodeStr() : "";
                    if (!fbSource.isBlank()) {
                        return DecompileOutcome.succeeded(fbInfo, fbSource, "fallback", effectiveMode);
                    }
                } catch (OutOfMemoryError | StackOverflowError | RuntimeException retryErr) {
                    unloadTransientState(session, codeHost, true);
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
            return DecompileOutcome.failed(effectiveMode, failureKind, reason, stackHint, true);
        } catch (StackOverflowError soe) {
            String stackHint = summarizeTopFrames(soe, 6);
            unloadTransientState(session, codeHost, false);
            String reason = "JADX hit deep recursion (StackOverflowError) while restructuring "
                    + codeHost.getFullName() + " (" + stackHint + ").";
            LOG.warn("Contained StackOverflowError while decompiling {}: {}", codeHost.getFullName(), stackHint);
            if (allowFallbackRetry && !"fallback".equals(effectiveMode)) {
                try {
                    ICodeInfo fbInfo = clsNode.decompileWithMode(DecompilationMode.FALLBACK);
                    String fbSource = fbInfo != null && fbInfo.getCodeStr() != null ? fbInfo.getCodeStr() : "";
                    if (!fbSource.isBlank()) {
                        return DecompileOutcome.succeeded(fbInfo, fbSource, "fallback", effectiveMode);
                    }
                } catch (OutOfMemoryError | StackOverflowError | RuntimeException retryErr) {
                    unloadTransientState(session, codeHost, false);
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
            return DecompileOutcome.failed(effectiveMode, "decompile_stack_overflow", reason, stackHint, true);
        } catch (Exception | LinkageError ex) {
            unloadTransientState(session, codeHost, false);
            String msg = ToolErrors.safeExceptionMessage(ex);
            return DecompileOutcome.failed(effectiveMode, "decompile_exception", msg, ex.getClass().getSimpleName(), false);
        }
    }

    /**
     * Safely evicts only cached {@link ICodeInfo} and temporary method IR without calling
     * {@code ClassNode.deepUnload()} (which would destroy {@code @Override} and {@code RenameReasonAttr}).
     */
    public static void unloadTransientState(JadxSessionContext session, JavaClass cls, boolean checkHeapPressure) {
        if (cls != null) {
            try {
                ClassNode node = cls.getClassNode();
                node.unload();
                node.unloadFromCache();
            } catch (Throwable ignored) {
                // Best-effort IR unload.
            }
            BoundedLruCodeCache cache = session.codeCache();
            if (cache != null) {
                cache.remove(cls.getFullName());
                cache.remove(cls.getRawName());
            }
        }
        if (checkHeapPressure && currentHeapRatio() >= HIGH_HEAP_RATIO_FOR_GC) {
            BoundedLruCodeCache cache = session.codeCache();
            if (cache != null) {
                cache.clear();
            }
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

    public record DecompileOutcome(
            boolean ok,
            ICodeInfo codeInfo,
            String source,
            String effectiveMode,
            String degradedFromMode,
            String failureKind,
            String errorMessage,
            String stackHint,
            boolean poisoned
    ) {
        static DecompileOutcome succeeded(ICodeInfo codeInfo,
                                          String source,
                                          String effectiveMode,
                                          String degradedFromMode) {
            return new DecompileOutcome(true, codeInfo, source, effectiveMode, degradedFromMode, null, null, null, false);
        }

        static DecompileOutcome failed(String effectiveMode,
                                       String failureKind,
                                       String errorMessage,
                                       String stackHint,
                                       boolean poisoned) {
            return new DecompileOutcome(false, null, "", effectiveMode, null, failureKind, errorMessage, stackHint, poisoned);
        }
    }
}
