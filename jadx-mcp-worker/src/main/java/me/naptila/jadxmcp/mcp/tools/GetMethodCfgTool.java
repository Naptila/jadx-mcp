package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.JavaMethod;
import jadx.core.dex.attributes.AFlag;
import jadx.core.dex.attributes.AType;
import jadx.core.dex.attributes.nodes.LoopInfo;
import jadx.core.dex.attributes.nodes.MethodThrowsAttr;
import jadx.core.dex.attributes.nodes.RenameReasonAttr;
import jadx.core.dex.info.AccessInfo;
import jadx.core.dex.info.ClassInfo;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.instructions.GotoNode;
import jadx.core.dex.instructions.IfNode;
import jadx.core.dex.instructions.InsnType;
import jadx.core.dex.instructions.SwitchInsn;
import jadx.core.dex.nodes.BlockNode;
import jadx.core.dex.nodes.IContainer;
import jadx.core.dex.nodes.IRegion;
import jadx.core.dex.nodes.InsnNode;
import jadx.core.dex.nodes.MethodNode;
import jadx.core.dex.nodes.RootNode;
import jadx.core.dex.regions.Region;
import jadx.core.dex.regions.SwitchRegion;
import jadx.core.dex.regions.SynchronizedRegion;
import jadx.core.dex.regions.TryCatchRegion;
import jadx.core.dex.regions.conditions.IfRegion;
import jadx.core.dex.regions.loops.LoopRegion;
import jadx.core.dex.trycatch.ExceptionHandler;
import jadx.core.dex.visitors.AttachMethodDetails;
import jadx.core.dex.visitors.AttachTryCatchVisitor;
import jadx.core.dex.visitors.CheckCode;
import jadx.core.dex.visitors.ConstInlineVisitor;
import jadx.core.dex.visitors.ConstructorVisitor;
import jadx.core.dex.visitors.DeboxingVisitor;
import jadx.core.dex.visitors.DepthTraversal;
import jadx.core.dex.visitors.FixSwitchOverEnum;
import jadx.core.dex.visitors.GenericTypesVisitor;
import jadx.core.dex.visitors.IDexTreeVisitor;
import jadx.core.dex.visitors.InitCodeVariables;
import jadx.core.dex.visitors.MethodInvokeVisitor;
import jadx.core.dex.visitors.ModVisitor;
import jadx.core.dex.visitors.MoveInlineVisitor;
import jadx.core.dex.visitors.ProcessInstructionsVisitor;
import jadx.core.dex.visitors.ReplaceNewArray;
import jadx.core.dex.visitors.SimplifyVisitor;
import jadx.core.dex.visitors.blocks.BlockFinisher;
import jadx.core.dex.visitors.blocks.BlockProcessor;
import jadx.core.dex.visitors.blocks.BlockSplitter;
import jadx.core.dex.visitors.debuginfo.DebugInfoApplyVisitor;
import jadx.core.dex.visitors.debuginfo.DebugInfoAttachVisitor;
import jadx.core.dex.visitors.finaly.MarkFinallyVisitor;
import jadx.core.dex.visitors.regions.CheckRegions;
import jadx.core.dex.visitors.regions.CleanRegions;
import jadx.core.dex.visitors.regions.IfRegionVisitor;
import jadx.core.dex.visitors.regions.LoopRegionVisitor;
import jadx.core.dex.visitors.regions.RegionMakerVisitor;
import jadx.core.dex.visitors.regions.ReturnVisitor;
import jadx.core.dex.visitors.regions.SwitchBreakVisitor;
import jadx.core.dex.visitors.regions.SwitchOverStringVisitor;
import jadx.core.dex.visitors.shrink.CodeShrinkVisitor;
import jadx.core.dex.visitors.ssa.SSATransform;
import jadx.core.dex.visitors.typeinference.FinishTypeInference;
import jadx.core.dex.visitors.typeinference.FixTypesVisitor;
import jadx.core.dex.visitors.typeinference.TypeInferenceVisitor;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.JadxSessionContext.PoisonClassRecord;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.tools.DecompilationDiagnosticsSupport.DiagnosticsSummary;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.JvmBytecodeOffsetScanner;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.ClassLookupResult;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport.MethodLookupResult;
import me.naptila.jadxmcp.mcp.util.RawJvmCfgScanner;
import me.naptila.jadxmcp.mcp.util.RawJvmCfgScanner.RawBlock;
import me.naptila.jadxmcp.mcp.util.RawJvmCfgScanner.RawCfgResult;
import me.naptila.jadxmcp.mcp.util.RawJvmCfgScanner.RawResolvedException;
import me.naptila.jadxmcp.mcp.util.RawJvmCfgScanner.RawSwitchTable;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Extracts structured method control-flow graphs (basic blocks, switch dispatch tables, exception edges,
 * optional high-level region hierarchy, and compact headless Graphviz DOT) with poison-class containment
 * and raw JVM bytecode CFG fallback.
 */
public final class GetMethodCfgTool implements McpTool {
    private static final Logger LOG = LoggerFactory.getLogger(GetMethodCfgTool.class);
    private static final int MAX_SWITCH_CASES_PER_INSN = 2048;
    private static final int MAX_REGION_NODES = 300;
    private static final int MAX_REGION_DEPTH = 16;

    private static final Set<String> ALLOWED_ARGS = Set.of(
            "class_name",
            "method_name",
            "method_short_id",
            "mode",
            "include_dot",
            "include_instructions",
            "max_insns_per_block",
            "blocks_offset",
            "max_blocks",
            "max_chars"
    );
    private static final Set<String> MODES = Set.of("cfg", "region", "raw");

    private final JadxSessionContext session;

    public GetMethodCfgTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "get_method_cfg";
    }

    @Override
    public String description() {
        return "Extract a method's control-flow graph (basic blocks, bytecode offset ranges, predecessors/successors, explicit switch key->block tables, exception-handler edges, region tree, and optional Graphviz DOT) with poison-class bytecode fallback.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("class_name", JsonSchemas.nonEmptyString("Declaring class name (dot, slash, raw, or alias form)."));
        props.put("method_name", JsonSchemas.string("Method name (alias or raw name) or full short ID."));
        props.put("method_short_id", JsonSchemas.string("Exact JADX method short ID for disambiguating overloaded methods, e.g. 'a(Ljava/lang/String;I)V'."));
        props.put("mode", JsonSchemas.enumString(
                List.of("cfg", "region", "raw"),
                "cfg",
                "CFG IR stage: 'raw' (pre-SSA basic blocks), 'cfg' (SSA + type-inferred basic blocks and switch tables), or 'region' (includes structured region hierarchy)."
        ));
        props.put("include_dot", JsonSchemas.bool(true, "Include compact Graphviz DOT graph representation in 'dot'."));
        props.put("include_instructions", JsonSchemas.bool(true, "Include bounded instruction summaries inside each basic block."));
        props.put("max_insns_per_block", JsonSchemas.integer(1, 200, 25, "Maximum instructions returned per basic block."));
        props.put("blocks_offset", JsonSchemas.integer(0, 100_000, 0, "Zero-based pagination offset into the basic blocks list."));
        props.put("max_blocks", JsonSchemas.integer(1, 5000, 500, "Maximum basic blocks returned in 'blocks'."));
        props.put("max_chars", JsonSchemas.integer(1024, 500_000, 80_000, "Maximum character budget across instruction summaries and optional DOT output."));
        return JsonSchemas.object(props, List.of("class_name"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String className = ToolArguments.requiredString(arguments, "class_name");
        String methodName = ToolArguments.optionalString(arguments, "method_name");
        String methodShortId = ToolArguments.optionalString(arguments, "method_short_id");
        String mode = ToolArguments.enumString(arguments, "mode", "cfg", MODES);
        boolean includeDot = ToolArguments.bool(arguments, "include_dot", true);
        boolean includeInstructions = ToolArguments.bool(arguments, "include_instructions", true);
        int maxInsnsPerBlock = ToolArguments.integer(arguments, "max_insns_per_block", 25, 1, 200);
        int blocksOffset = ToolArguments.integer(arguments, "blocks_offset", 0, 0, 100_000);
        int maxBlocks = ToolArguments.integer(arguments, "max_blocks", 500, 1, 5000);
        int maxChars = ToolArguments.integer(arguments, "max_chars", 80_000, 1024, 500_000);

        if (methodName == null && methodShortId == null) {
            throw new IllegalArgumentException("either method_name or method_short_id is required");
        }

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

        JavaMethod method = methodLookup.method();
        MethodNode mthNode = method.getMethodNode();
        MethodInfo info = mthNode.getMethodInfo();
        AccessInfo acc = mthNode.getAccessFlags();

        JsonObject base = createHeader(cls, mthNode, info, acc, mode);
        if (acc.isAbstract() || acc.isNative() || mthNode.isNoCode()) {
            base.addProperty("status", "no_code");
            base.addProperty("cfg_source", "declaration_only");
            base.addProperty("poison_class", JvmBytecodeOffsetScanner.findPoisonRecord(session, cls, mthNode.getParentClass()) != null);
            base.add("failure_kind", JsonNull.INSTANCE);
            populateEmptyGraphFields(base, blocksOffset, maxBlocks, includeDot);
            return McpTool.successResult(
                    String.format("Method %s#%s has no bytecode body (native=%s, abstract=%s).",
                            cls.getFullName(), mthNode.getAlias(), acc.isNative(), acc.isAbstract()),
                    base
            );
        }

        PoisonClassRecord existingPoison = JvmBytecodeOffsetScanner.findPoisonRecord(session, cls, mthNode.getParentClass());
        if (existingPoison != null) {
            return buildRawFallbackOrUnavailableResponse(
                    cls,
                    mthNode,
                    base,
                    existingPoison.failureKind(),
                    existingPoison.reason(),
                    true,
                    includeDot,
                    includeInstructions,
                    maxInsnsPerBlock,
                    blocksOffset,
                    maxBlocks,
                    maxChars
            );
        }

        EnumSet<AFlag> savedFlags = snapshotFlags(mthNode);
        RenameReasonAttr savedRenameReason = mthNode.get(AType.RENAME_REASON);
        String savedReasonDesc = savedRenameReason != null ? savedRenameReason.getDescription() : null;
        MethodThrowsAttr savedThrowsAttr = mthNode.get(AType.METHOD_THROWS);
        try {
            mthNode.unload();
            mthNode.load();
            List<IDexTreeVisitor> passes = getMethodPasses(decompiler.getRoot(), mode);
            for (IDexTreeVisitor pass : passes) {
                ToolCancellation.checkCancelled();
                DepthTraversal.visit(pass, mthNode);
            }

            List<BlockNode> basicBlocks = mthNode.getBasicBlocks();
            if (basicBlocks == null || basicBlocks.isEmpty()) {
                DiagnosticsSummary diag = DecompilationDiagnosticsSupport.collect(mthNode, null);
                String errReason = !diag.diagnostics().isEmpty()
                        ? "JADX method IR failed before basic-block construction."
                        : "Method produced zero basic blocks.";
                JsonObject fallbackResp = buildRawFallbackOrUnavailableResponse(
                        cls,
                        mthNode,
                        base,
                        !diag.diagnostics().isEmpty() ? "jadx_ir_error" : null,
                        errReason,
                        false,
                        includeDot,
                        includeInstructions,
                        maxInsnsPerBlock,
                        blocksOffset,
                        maxBlocks,
                        maxChars
                );
                return fallbackResp;
            }

            return serializeJadxCfg(
                    cls,
                    mthNode,
                    base,
                    mode,
                    includeDot,
                    includeInstructions,
                    maxInsnsPerBlock,
                    blocksOffset,
                    maxBlocks,
                    maxChars
            );
        } catch (OutOfMemoryError oom) {
            String stackHint = summarizeTopFrames(oom, 8);
            JavaClass codeHost = DecompileClassTool.resolveCodeHost(cls);
            try {
                mthNode.unload();
            } catch (Throwable ignored) {
                // Best-effort unload.
            }
            SafeDecompileSupport.unloadTransientState(session, codeHost, true);
            boolean decodeDesync = stackHint.contains("LookupSwitchDecoder")
                    || stackHint.contains("PackedSwitchDecoder")
                    || stackHint.contains("SwitchDecoder")
                    || stackHint.contains("JavaCodeReader")
                    || stackHint.contains("DexInsnFormat");
            String failureKind = decodeDesync ? "bytecode_decode_oom" : "cfg_oom";
            String reason = "Contained OutOfMemoryError while building CFG for "
                    + cls.getFullName() + "#" + info.getShortId() + " (" + stackHint + ").";
            LOG.warn("{}", reason);
            session.recordPoisonClass(new PoisonClassRecord(
                    codeHost.getRawName(),
                    codeHost.getFullName(),
                    failureKind,
                    reason,
                    stackHint,
                    System.currentTimeMillis()
            ));
            return buildRawFallbackOrUnavailableResponse(
                    cls,
                    mthNode,
                    base,
                    failureKind,
                    reason,
                    true,
                    includeDot,
                    includeInstructions,
                    maxInsnsPerBlock,
                    blocksOffset,
                    maxBlocks,
                    maxChars
            );
        } catch (StackOverflowError soe) {
            String stackHint = summarizeTopFrames(soe, 6);
            JavaClass codeHost = DecompileClassTool.resolveCodeHost(cls);
            try {
                mthNode.unload();
            } catch (Throwable ignored) {
                // Best-effort unload.
            }
            SafeDecompileSupport.unloadTransientState(session, codeHost, false);
            String reason = "Contained StackOverflowError while building CFG for "
                    + cls.getFullName() + "#" + info.getShortId() + " (" + stackHint + ").";
            LOG.warn("{}", reason);
            session.recordPoisonClass(new PoisonClassRecord(
                    codeHost.getRawName(),
                    codeHost.getFullName(),
                    "cfg_stack_overflow",
                    reason,
                    stackHint,
                    System.currentTimeMillis()
            ));
            return buildRawFallbackOrUnavailableResponse(
                    cls,
                    mthNode,
                    base,
                    "cfg_stack_overflow",
                    reason,
                    true,
                    includeDot,
                    includeInstructions,
                    maxInsnsPerBlock,
                    blocksOffset,
                    maxBlocks,
                    maxChars
            );
        } catch (ToolCancellation.OperationInterruptedException cancelled) {
            throw cancelled;
        } catch (Exception | LinkageError ex) {
            String reason = ToolErrors.safeExceptionMessage(ex);
            return buildRawFallbackOrUnavailableResponse(
                    cls,
                    mthNode,
                    base,
                    "cfg_exception",
                    reason,
                    false,
                    includeDot,
                    includeInstructions,
                    maxInsnsPerBlock,
                    blocksOffset,
                    maxBlocks,
                    maxChars
            );
        } finally {
            try {
                mthNode.unload();
                restoreFlags(mthNode, savedFlags);
                if (savedReasonDesc != null && !savedReasonDesc.isEmpty()) {
                    mthNode.addAttr(new RenameReasonAttr(savedReasonDesc));
                } else {
                    mthNode.remove(AType.RENAME_REASON);
                }
                if (savedThrowsAttr != null) {
                    mthNode.addAttr(savedThrowsAttr);
                } else {
                    mthNode.remove(AType.METHOD_THROWS);
                }
            } catch (Throwable ignored) {
                // Never mask result during cleanup.
            }
        }
    }

    /**
     * Builds and initializes a strictly single-method visitor pipeline (omitting cross-class visitors like
     * {@code InlineMethods}, {@code MarkMethodsForInline}, {@code AnonymousClassVisitor}, and listener-registering
     * class visitors {@code AttachCommentsVisitor} / {@code CodeRenameVisitor}) once per mode on the session.
     */
    private List<IDexTreeVisitor> getMethodPasses(RootNode root, String mode) {
        return session.getOrInitMethodCfgPasses(mode, () -> {
            JadxArgs args = root.getArgs();
            List<IDexTreeVisitor> list = new ArrayList<>();
            list.add(new CheckCode());
            if (args.isDebugInfo()) {
                list.add(new DebugInfoAttachVisitor());
            }
            list.add(new AttachTryCatchVisitor());
            list.add(new AttachMethodDetails());
            list.add(new ProcessInstructionsVisitor());
            list.add(new BlockSplitter());

            if (!"raw".equals(mode)) {
                list.add(new BlockProcessor());
                list.add(new BlockFinisher());
                list.add(new SSATransform());
                list.add(new MoveInlineVisitor());
                list.add(new ConstructorVisitor());
                list.add(new InitCodeVariables());
                if (args.isExtractFinally()) {
                    list.add(new MarkFinallyVisitor());
                }
                list.add(new ConstInlineVisitor());
                list.add(new TypeInferenceVisitor());
                if (args.isDebugInfo()) {
                    list.add(new DebugInfoApplyVisitor());
                }
                list.add(new FixTypesVisitor());
                list.add(new FinishTypeInference());
                list.add(new GenericTypesVisitor());
                list.add(new DeboxingVisitor());
                list.add(new ModVisitor());
                list.add(new CodeShrinkVisitor());
                list.add(new ReplaceNewArray());
                list.add(new SimplifyVisitor());
            }

            if ("region".equals(mode)) {
                list.add(new RegionMakerVisitor());
                list.add(new IfRegionVisitor());
                if (args.isRestoreSwitchOverString()) {
                    list.add(new SwitchOverStringVisitor());
                }
                list.add(new ReturnVisitor());
                list.add(new CleanRegions());
                list.add(new CodeShrinkVisitor());
                list.add(new MethodInvokeVisitor());
                list.add(new SimplifyVisitor());
                list.add(new CheckRegions());
                list.add(new FixSwitchOverEnum());
                list.add(new LoopRegionVisitor());
                list.add(new SwitchBreakVisitor());
            }

            for (IDexTreeVisitor visitor : list) {
                try {
                    visitor.init(root);
                } catch (Exception ex) {
                    LOG.debug("Visitor init warning in get_method_cfg ({}): {}",
                            visitor.getClass().getSimpleName(), ex.getMessage());
                }
            }
            return list;
        });
    }

    private JsonObject serializeJadxCfg(JavaClass cls,
                                        MethodNode mthNode,
                                        JsonObject structured,
                                        String mode,
                                        boolean includeDot,
                                        boolean includeInstructions,
                                        int maxInsnsPerBlock,
                                        int blocksOffset,
                                        int maxBlocks,
                                        int maxChars) {
        List<BlockNode> allBlocks = mthNode.getBasicBlocks();
        BlockNode enterBlock = mthNode.getEnterBlock();
        BlockNode syntheticExitBlock = mthNode.getExitBlock();

        // Identify exception handler entry blocks and reachability from enterBlock.
        Set<BlockNode> handlerBlocks = new LinkedHashSet<>();
        JsonArray excArray = new JsonArray();
        if (!mthNode.isNoExceptionHandlers()) {
            for (ExceptionHandler eh : mthNode.getExceptionHandlers()) {
                if (eh.isRemoved()) {
                    continue;
                }
                BlockNode hb = eh.getHandlerBlock();
                if (hb != null) {
                    handlerBlocks.add(hb);
                }
                JsonObject ehObj = new JsonObject();
                ehObj.addProperty("handler_offset", eh.getHandlerOffset());
                if (hb != null) {
                    ehObj.addProperty("handler_block_id", blockId(hb));
                } else {
                    ehObj.add("handler_block_id", JsonNull.INSTANCE);
                }
                ehObj.addProperty("catch_all", eh.isCatchAll());
                ehObj.addProperty("is_finally", eh.isFinally());
                JsonArray catchTypes = new JsonArray();
                for (ClassInfo ci : eh.getCatchTypes()) {
                    catchTypes.add(ci.getFullName());
                }
                if (catchTypes.isEmpty() && eh.isCatchAll()) {
                    catchTypes.add("java.lang.Throwable");
                }
                ehObj.add("catch_types", catchTypes);
                JsonArray covered = new JsonArray();
                for (BlockNode cb : eh.getBlocks()) {
                    covered.add(blockId(cb));
                }
                ehObj.add("covered_blocks", covered);
                excArray.add(ehObj);
            }
        }

        Set<BlockNode> reachable = computeReachableBlocks(allBlocks, enterBlock, handlerBlocks);
        int unreachableCount = 0;
        List<String> exitBlockIds = new ArrayList<>();
        int totalInstructions = 0;

        for (BlockNode block : allBlocks) {
            totalInstructions += block.getInstructions().size();
            if (!reachable.contains(block)) {
                unreachableCount++;
            }
            if (isTerminalOrExitBlock(block, enterBlock, syntheticExitBlock)) {
                exitBlockIds.add(blockId(block));
            }
        }

        // Collect all switch tables across the method (even outside the paginated blocks slice).
        Map<BlockNode, SwitchRegion> switchRegionsByHeader = new LinkedHashMap<>();
        if ("region".equals(mode) && mthNode.getRegion() != null) {
            collectSwitchRegions(mthNode.getRegion(), switchRegionsByHeader, 0);
        }
        JsonArray switchesArr = new JsonArray();
        Map<BlockNode, JsonObject> switchByBlock = new LinkedHashMap<>();
        for (BlockNode block : allBlocks) {
            SwitchInsn sw = findSwitchInsn(block);
            SwitchRegion swReg = switchRegionsByHeader.get(block);
            if (sw != null) {
                JsonObject swObj = serializeSwitchInsn(block, sw, allBlocks, swReg);
                switchesArr.add(swObj);
                switchByBlock.put(block, swObj);
            } else if (swReg != null) {
                JsonObject swObj = serializeSwitchRegionOnly(block, swReg);
                switchesArr.add(swObj);
                switchByBlock.put(block, swObj);
            }
        }

        JsonArray loopsArr = new JsonArray();
        for (LoopInfo loop : mthNode.getLoops()) {
            JsonObject loopObj = new JsonObject();
            loopObj.addProperty("loop_id", loop.getId());
            loopObj.addProperty("start_block_id", blockId(loop.getStart()));
            loopObj.addProperty("end_block_id", blockId(loop.getEnd()));
            loopObj.addProperty("block_count", loop.getLoopBlocks().size());
            JsonArray exitBlocks = new JsonArray();
            for (BlockNode eb : loop.getExitNodes()) {
                exitBlocks.add(blockId(eb));
            }
            loopObj.add("exit_blocks", exitBlocks);
            loopsArr.add(loopObj);
        }

        CharBudget budget = new CharBudget(maxChars, includeDot, includeInstructions);
        int totalBlocks = allBlocks.size();
        int sliceEnd = Math.min(totalBlocks, blocksOffset + maxBlocks);

        JsonArray blocksArr = new JsonArray();
        boolean charsTruncated = false;
        int actualSliceEnd = Math.min(blocksOffset, totalBlocks);

        // Note: mthNode.getBasicBlocks() is a jadx.core.utils.ImmutableList after BlockFinisher,
        // whose subList(int, int) throws UnsupportedOperationException. Always index via get(idx).
        for (int idx = blocksOffset; idx < sliceEnd; idx++) {
            BlockNode block = allBlocks.get(idx);
            ToolCancellation.checkCancelled();
            if (blocksArr.size() > 0 && budget.exhaustedForBlocks()) {
                charsTruncated = true;
                break;
            }
            blocksArr.add(serializeJadxBlock(
                    mthNode,
                    block,
                    enterBlock,
                    syntheticExitBlock,
                    handlerBlocks.contains(block),
                    !reachable.contains(block),
                    switchByBlock.get(block),
                    includeInstructions,
                    maxInsnsPerBlock,
                    budget
            ));
            actualSliceEnd = idx + 1;
        }
        if (budget.wasTruncated()) {
            charsTruncated = true;
        }

        DotRender dotRender = null;
        if (includeDot) {
            dotRender = buildJadxDot(
                    cls,
                    mthNode.getMethodInfo(),
                    allBlocks,
                    enterBlock,
                    handlerBlocks,
                    switchByBlock,
                    budget.remainingForDot()
            );
            budget.recordDotChars(dotRender.dot().length(), dotRender.truncated());
            if (dotRender.truncated()) {
                charsTruncated = true;
            }
        }

        boolean hasMoreBlocks = actualSliceEnd < totalBlocks;
        DiagnosticsSummary diag = DecompilationDiagnosticsSupport.collect(mthNode, null);

        structured.addProperty("status", "ok");
        structured.addProperty("cfg_source", "jadx_ir");
        structured.addProperty("poison_class", false);
        structured.add("failure_kind", JsonNull.INSTANCE);
        structured.addProperty("total_blocks", totalBlocks);
        structured.addProperty("total_instructions", totalInstructions);
        structured.addProperty("entry_block_id", enterBlock != null ? blockId(enterBlock) : (!allBlocks.isEmpty() ? blockId(allBlocks.getFirst()) : null));
        structured.add("exit_block_ids", toJsonStringArray(exitBlockIds));
        structured.addProperty("unreachable_block_count", unreachableCount);
        structured.addProperty("loop_count", mthNode.getLoopsCount());
        structured.addProperty("switch_count", switchesArr.size());
        structured.addProperty("exception_handler_count", excArray.size());
        structured.addProperty("decompilation_error_count", diag.errorCount());
        structured.addProperty("decompilation_warning_count", diag.warningCount());
        if (!diag.diagnostics().isEmpty()) {
            structured.add("decompilation_diagnostics", diag.diagnostics());
        }

        structured.addProperty("blocks_offset", blocksOffset);
        structured.addProperty("max_blocks", maxBlocks);
        structured.addProperty("returned_blocks", blocksArr.size());
        structured.addProperty("has_more_blocks", hasMoreBlocks);
        structured.addProperty("max_chars", maxChars);
        structured.addProperty("emitted_chars", budget.totalEmittedChars());
        structured.addProperty("truncated", hasMoreBlocks || charsTruncated);
        structured.addProperty("chars_truncated", charsTruncated);
        if (hasMoreBlocks) {
            structured.addProperty("next_blocks_offset", actualSliceEnd);
        } else {
            structured.add("next_blocks_offset", JsonNull.INSTANCE);
        }

        structured.add("blocks", blocksArr);
        structured.add("switches", switchesArr);
        structured.add("loops", loopsArr);
        structured.add("exception_handlers", excArray);

        if ("region".equals(mode)) {
            Region rootRegion = mthNode.getRegion();
            if (rootRegion != null) {
                RegionCounter counter = new RegionCounter();
                structured.add("regions", serializeContainer(rootRegion, 0, counter));
                structured.addProperty("regions_truncated", counter.truncated);
            } else {
                structured.add("regions", JsonNull.INSTANCE);
                structured.addProperty("regions_truncated", false);
            }
        }

        if (dotRender != null) {
            structured.addProperty("dot", dotRender.dot());
            structured.addProperty("dot_truncated", dotRender.truncated());
        }

        return McpTool.successResult(
                String.format(
                        "Extracted %s CFG for %s#%s (%d blocks, %d switches, %d loops, %d exception handlers)%s.",
                        mode,
                        cls.getFullName(),
                        mthNode.getAlias(),
                        totalBlocks,
                        switchesArr.size(),
                        mthNode.getLoopsCount(),
                        excArray.size(),
                        (hasMoreBlocks || charsTruncated)
                                ? String.format(" [blocks %d..%d of %d]", blocksOffset, Math.max(blocksOffset, actualSliceEnd - 1), totalBlocks)
                                : ""
                ),
                structured
        );
    }

    private static JsonObject serializeJadxBlock(MethodNode mthNode,
                                                 BlockNode block,
                                                 BlockNode enterBlock,
                                                 BlockNode syntheticExitBlock,
                                                 boolean isExcHandler,
                                                 boolean unreachable,
                                                 JsonObject switchObj,
                                                 boolean includeInstructions,
                                                 int maxInsnsPerBlock,
                                                 CharBudget budget) {
        List<InsnNode> insns = block.getInstructions();
        int startOff = block.getStartOffset();
        int endOff = startOff;
        for (InsnNode insn : insns) {
            if (insn.getOffset() >= 0) {
                if (startOff < 0) {
                    startOff = insn.getOffset();
                }
                endOff = Math.max(endOff, insn.getOffset());
            }
        }

        InsnNode last = insns.isEmpty() ? null : insns.getLast();
        String terminator = classifyTerminator(block, last, enterBlock, syntheticExitBlock);
        boolean isEntry = block == enterBlock || (!mthNode.getBasicBlocks().isEmpty() && block == mthNode.getBasicBlocks().getFirst() && enterBlock == null);
        boolean isExit = isTerminalOrExitBlock(block, enterBlock, syntheticExitBlock);

        JsonObject obj = new JsonObject();
        obj.addProperty("block_id", blockId(block));
        obj.addProperty("cid", block.getCId());
        obj.addProperty("pos", block.getPos());
        if (startOff >= 0) {
            obj.addProperty("start_offset", startOff);
            obj.addProperty("start_offset_hex", String.format("0x%04x", startOff));
        } else {
            obj.add("start_offset", JsonNull.INSTANCE);
            obj.add("start_offset_hex", JsonNull.INSTANCE);
        }
        if (endOff >= 0) {
            obj.addProperty("end_offset", endOff);
            obj.addProperty("end_offset_hex", String.format("0x%04x", endOff));
        } else {
            obj.add("end_offset", JsonNull.INSTANCE);
            obj.add("end_offset_hex", JsonNull.INSTANCE);
        }
        obj.addProperty("insn_count", insns.size());
        obj.addProperty("is_entry", isEntry);
        obj.addProperty("is_exit", isExit);
        obj.addProperty("is_return", block.isReturnBlock() || (last != null && last.getType() == InsnType.RETURN));
        obj.addProperty("is_synthetic", block.isSynthetic());
        obj.addProperty("is_exception_handler", isExcHandler || block.contains(AFlag.EXC_TOP_SPLITTER));
        obj.addProperty("is_loop_start", block.contains(AFlag.LOOP_START));
        obj.addProperty("is_loop_end", block.contains(AFlag.LOOP_END));
        obj.addProperty("unreachable", unreachable);
        obj.addProperty("terminator", terminator);

        if (last instanceof IfNode ifNode) {
            obj.addProperty("condition", summarizeSingleLine(
                    ifNode.getArg(0) + " " + ifNode.getOp().getSymbol() + " " + ifNode.getArg(1),
                    160
            ));
            if (ifNode.getThenBlock() != null) {
                obj.addProperty("then_block", blockId(ifNode.getThenBlock()));
            } else {
                obj.add("then_block", JsonNull.INSTANCE);
            }
            if (ifNode.getElseBlock() != null) {
                obj.addProperty("else_block", blockId(ifNode.getElseBlock()));
            } else {
                obj.add("else_block", JsonNull.INSTANCE);
            }
        }

        obj.add("predecessors", blockNodeIds(block.getPredecessors()));
        obj.add("successors", blockNodeIds(block.getSuccessors()));
        List<BlockNode> cleanSuccs = block.getCleanSuccessors();
        obj.add("clean_successors", blockNodeIds(cleanSuccs != null ? cleanSuccs : block.getSuccessors()));

        if (switchObj != null) {
            obj.addProperty("has_switch", true);
        }

        if (includeInstructions) {
            JsonArray insnArr = new JsonArray();
            int cap = Math.min(insns.size(), maxInsnsPerBlock);
            boolean insnsTruncated = insns.size() > cap;
            for (int i = 0; i < cap; i++) {
                String line = formatInsnSummary(insns.get(i));
                if (!budget.tryConsumeBlockChars(line.length())) {
                    insnsTruncated = true;
                    break;
                }
                insnArr.add(line);
            }
            obj.add("instructions", insnArr);
            obj.addProperty("instructions_truncated", insnsTruncated);
        }
        return obj;
    }

    private static JsonObject serializeSwitchInsn(BlockNode ownerBlock,
                                                  SwitchInsn sw,
                                                  List<BlockNode> allBlocks,
                                                  SwitchRegion swReg) {
        JsonObject obj = new JsonObject();
        obj.addProperty("block_id", blockId(ownerBlock));
        if (sw.getOffset() >= 0) {
            obj.addProperty("insn_offset", sw.getOffset());
            obj.addProperty("insn_offset_hex", String.format("0x%04x", sw.getOffset()));
        } else {
            obj.add("insn_offset", JsonNull.INSTANCE);
        }
        obj.addProperty("packed", sw.isPacked());
        if (sw.getArgsCount() > 0) {
            obj.addProperty("selector_expr", summarizeSingleLine(String.valueOf(sw.getArg(0)), 160));
        }

        BlockNode defBlock = sw.getDefTargetBlock();
        int defOffset = sw.getDefaultCaseOffset();
        if (defBlock == null && defOffset >= 0) {
            defBlock = findBlockByStartOffset(allBlocks, defOffset);
        }
        if (defBlock != null) {
            obj.addProperty("default_target_block", blockId(defBlock));
        } else {
            obj.add("default_target_block", JsonNull.INSTANCE);
        }
        if (defOffset >= 0) {
            obj.addProperty("default_target_offset", defOffset);
        } else {
            obj.add("default_target_offset", JsonNull.INSTANCE);
        }

        JsonArray casesArr = new JsonArray();
        int totalCases = 0;
        boolean casesTruncated = false;
        if (!sw.needData()) {
            int[] rawKeys = sw.getKeys();
            int[] targets = sw.getTargets();
            BlockNode[] targetBlocks = sw.getTargetBlocks();
            totalCases = rawKeys.length;
            int cap = Math.min(totalCases, MAX_SWITCH_CASES_PER_INSN);
            casesTruncated = totalCases > cap;
            for (int i = 0; i < cap; i++) {
                JsonObject c = new JsonObject();
                c.addProperty("key", rawKeys[i]);
                Object modifiedKey = sw.getKey(i);
                if (modifiedKey != null && !(modifiedKey instanceof Integer intKey && intKey == rawKeys[i])) {
                    c.addProperty("key_label", summarizeSingleLine(String.valueOf(modifiedKey), 120));
                }
                int tOff = i < targets.length ? targets[i] : -1;
                if (tOff >= 0) {
                    c.addProperty("target_offset", tOff);
                } else {
                    c.add("target_offset", JsonNull.INSTANCE);
                }
                BlockNode tb = (targetBlocks != null && i < targetBlocks.length) ? targetBlocks[i] : null;
                if (tb == null && tOff >= 0) {
                    tb = findBlockByStartOffset(allBlocks, tOff);
                }
                if (tb != null) {
                    c.addProperty("target_block", blockId(tb));
                } else {
                    c.add("target_block", JsonNull.INSTANCE);
                }
                casesArr.add(c);
            }
        }
        obj.addProperty("total_cases", totalCases);
        obj.addProperty("cases_truncated", casesTruncated);
        obj.add("cases", casesArr);
        if (swReg != null) {
            JsonArray regionCases = serializeRestoredRegionCases(swReg);
            if (!regionCases.isEmpty()) {
                obj.add("region_cases", regionCases);
            }
        }
        return obj;
    }

    private static JsonObject serializeSwitchRegionOnly(BlockNode headerBlock, SwitchRegion swReg) {
        JsonObject obj = new JsonObject();
        obj.addProperty("block_id", blockId(headerBlock));
        obj.add("insn_offset", headerBlock.getStartOffset() >= 0
                ? new com.google.gson.JsonPrimitive(headerBlock.getStartOffset())
                : JsonNull.INSTANCE);
        obj.addProperty("packed", false);
        obj.add("default_target_block", JsonNull.INSTANCE);
        obj.add("default_target_offset", JsonNull.INSTANCE);
        JsonArray regionCases = serializeRestoredRegionCases(swReg);
        obj.addProperty("total_cases", regionCases.size());
        obj.addProperty("cases_truncated", false);
        obj.add("cases", regionCases);
        obj.add("region_cases", regionCases);
        return obj;
    }

    private static JsonArray serializeRestoredRegionCases(SwitchRegion swReg) {
        JsonArray out = new JsonArray();
        int count = 0;
        for (SwitchRegion.CaseInfo ci : swReg.getCases()) {
            if (count++ >= MAX_SWITCH_CASES_PER_INSN) {
                break;
            }
            JsonObject c = new JsonObject();
            c.addProperty("is_default", ci.isDefaultCase());
            JsonArray keys = new JsonArray();
            for (Object k : ci.getKeys()) {
                keys.add(k == SwitchRegion.DEFAULT_CASE_KEY
                        ? "default"
                        : summarizeSingleLine(String.valueOf(k), 120));
            }
            c.add("keys", keys);
            BlockNode firstBlock = firstBlockOf(ci.getContainer(), 0);
            if (firstBlock != null) {
                c.addProperty("target_block", blockId(firstBlock));
            } else {
                c.add("target_block", JsonNull.INSTANCE);
            }
            out.add(c);
        }
        return out;
    }

    private static void collectSwitchRegions(IContainer container,
                                             Map<BlockNode, SwitchRegion> out,
                                             int depth) {
        if (container == null || depth > MAX_REGION_DEPTH * 2) {
            return;
        }
        if (container instanceof SwitchRegion swReg) {
            if (swReg.getHeader() != null) {
                out.putIfAbsent(swReg.getHeader(), swReg);
            }
            for (SwitchRegion.CaseInfo ci : swReg.getCases()) {
                collectSwitchRegions(ci.getContainer(), out, depth + 1);
            }
        } else if (container instanceof IRegion reg) {
            for (IContainer sub : reg.getSubBlocks()) {
                collectSwitchRegions(sub, out, depth + 1);
            }
        }
    }

    private static BlockNode firstBlockOf(IContainer container, int depth) {
        if (container == null || depth > MAX_REGION_DEPTH * 2) {
            return null;
        }
        if (container instanceof BlockNode bn) {
            return bn;
        }
        if (container instanceof IRegion reg) {
            for (IContainer sub : reg.getSubBlocks()) {
                BlockNode found = firstBlockOf(sub, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private JsonObject buildRawFallbackOrUnavailableResponse(JavaClass cls,
                                                             MethodNode mthNode,
                                                             JsonObject structured,
                                                             String failureKind,
                                                             String reason,
                                                             boolean poisoned,
                                                             boolean includeDot,
                                                             boolean includeInstructions,
                                                             int maxInsnsPerBlock,
                                                             int blocksOffset,
                                                             int maxBlocks,
                                                             int maxChars) {
        RawCfgResult raw = RawJvmCfgScanner.buildForMethod(session, cls, mthNode);
        if (raw == null) {
            structured.addProperty("status", "cfg_unavailable");
            structured.addProperty("cfg_source", "unavailable");
            structured.addProperty("poison_class", poisoned);
            if (failureKind != null) {
                structured.addProperty("failure_kind", failureKind);
            } else {
                structured.add("failure_kind", JsonNull.INSTANCE);
            }
            if (reason != null) {
                structured.addProperty("degraded_reason", reason);
            }
            structured.addProperty("assembly_fallback_tool", "get_class_smali");
            populateEmptyGraphFields(structured, blocksOffset, maxBlocks, includeDot);
            return McpTool.successResult(
                    String.format(
                            "CFG is unavailable for %s#%s (%s). Inspect disassembly via get_class_smali.",
                            cls.getFullName(),
                            mthNode.getMethodInfo().getShortId(),
                            reason != null ? reason : "IR unavailable"
                    ),
                    structured
            );
        }

        CharBudget budget = new CharBudget(maxChars, includeDot, includeInstructions);
        List<RawBlock> allBlocks = raw.blocks();
        int totalBlocks = allBlocks.size();
        int sliceEnd = Math.min(totalBlocks, blocksOffset + maxBlocks);

        JsonArray blocksArr = new JsonArray();
        boolean charsTruncated = false;
        int actualSliceEnd = Math.min(blocksOffset, totalBlocks);

        for (int idx = blocksOffset; idx < sliceEnd; idx++) {
            RawBlock rb = allBlocks.get(idx);
            if (blocksArr.size() > 0 && budget.exhaustedForBlocks()) {
                charsTruncated = true;
                break;
            }
            JsonObject bObj = new JsonObject();
            bObj.addProperty("block_id", rb.blockId());
            bObj.addProperty("cid", rb.cid());
            bObj.addProperty("pos", rb.cid());
            bObj.addProperty("start_offset", rb.startOffset());
            bObj.addProperty("start_offset_hex", String.format("0x%04x", rb.startOffset()));
            bObj.addProperty("end_offset", rb.endOffset());
            bObj.addProperty("end_offset_hex", String.format("0x%04x", rb.endOffset()));
            bObj.addProperty("insn_count", rb.insnCount());
            bObj.addProperty("is_entry", rb.isEntry());
            bObj.addProperty("is_exit", rb.isExit());
            bObj.addProperty("is_return", rb.isReturn());
            bObj.addProperty("is_synthetic", false);
            bObj.addProperty("is_exception_handler", rb.isExcHandler());
            bObj.addProperty("unreachable", rb.unreachable());
            bObj.addProperty("terminator", rb.terminator());
            if (rb.trueTargetBlock() != null) {
                bObj.addProperty("then_block", rb.trueTargetBlock());
            }
            if (rb.falseTargetBlock() != null) {
                bObj.addProperty("else_block", rb.falseTargetBlock());
            }
            bObj.add("predecessors", toJsonStringArray(rb.predecessors()));
            bObj.add("successors", toJsonStringArray(rb.successors()));
            bObj.add("clean_successors", toJsonStringArray(rb.cleanSuccessors()));
            if (rb.switchTable() != null) {
                bObj.addProperty("has_switch", true);
            }
            if (includeInstructions) {
                JsonArray insnArr = new JsonArray();
                List<String> rawInsns = rb.instructions();
                int cap = Math.min(rawInsns.size(), maxInsnsPerBlock);
                boolean insnsTrunc = rawInsns.size() > cap;
                for (int i = 0; i < cap; i++) {
                    String line = rawInsns.get(i);
                    if (!budget.tryConsumeBlockChars(line.length())) {
                        insnsTrunc = true;
                        break;
                    }
                    insnArr.add(line);
                }
                bObj.add("instructions", insnArr);
                bObj.addProperty("instructions_truncated", insnsTrunc);
            }
            blocksArr.add(bObj);
            actualSliceEnd = idx + 1;
        }
        if (budget.wasTruncated()) {
            charsTruncated = true;
        }

        JsonArray switchesArr = new JsonArray();
        for (RawSwitchTable sw : raw.switches()) {
            JsonObject swObj = new JsonObject();
            swObj.addProperty("block_id", sw.blockId());
            swObj.addProperty("insn_offset", sw.insnOffset());
            swObj.addProperty("insn_offset_hex", String.format("0x%04x", sw.insnOffset()));
            swObj.addProperty("packed", sw.packed());
            if (sw.defaultTargetBlock() != null) {
                swObj.addProperty("default_target_block", sw.defaultTargetBlock());
            } else {
                swObj.add("default_target_block", JsonNull.INSTANCE);
            }
            swObj.addProperty("default_target_offset", sw.defaultTargetOffset());
            swObj.addProperty("total_cases", sw.totalCases());
            swObj.addProperty("cases_truncated", sw.casesTruncated());
            JsonArray casesArr = new JsonArray();
            for (Map<String, Object> c : sw.cases()) {
                JsonObject cObj = new JsonObject();
                cObj.addProperty("key", ((Number) c.get("key")).intValue());
                cObj.addProperty("target_offset", ((Number) c.get("target_offset")).intValue());
                Object tb = c.get("target_block");
                if (tb instanceof String s) {
                    cObj.addProperty("target_block", s);
                } else {
                    cObj.add("target_block", JsonNull.INSTANCE);
                }
                casesArr.add(cObj);
            }
            swObj.add("cases", casesArr);
            switchesArr.add(swObj);
        }

        JsonArray excArr = new JsonArray();
        for (RawResolvedException exc : raw.exceptionHandlers()) {
            JsonObject ehObj = new JsonObject();
            ehObj.addProperty("handler_block_id", exc.handlerBlockId());
            ehObj.addProperty("handler_offset", exc.handlerOffset());
            ehObj.addProperty("start_offset", exc.startOffset());
            ehObj.addProperty("end_offset", exc.endOffset());
            ehObj.addProperty("catch_all", exc.catchAll());
            JsonArray catchTypes = new JsonArray();
            catchTypes.add(exc.catchType());
            ehObj.add("catch_types", catchTypes);
            ehObj.add("covered_blocks", toJsonStringArray(exc.coveredBlocks()));
            excArr.add(ehObj);
        }

        DotRender dotRender = null;
        if (includeDot) {
            dotRender = buildRawDot(cls, mthNode.getMethodInfo(), raw, budget.remainingForDot());
            budget.recordDotChars(dotRender.dot().length(), dotRender.truncated());
            if (dotRender.truncated()) {
                charsTruncated = true;
            }
        }

        boolean hasMoreBlocks = actualSliceEnd < totalBlocks;
        structured.addProperty("status", "ok");
        structured.addProperty("cfg_source", "raw_jvm_bytecode_fallback");
        structured.addProperty("poison_class", poisoned);
        if (failureKind != null) {
            structured.addProperty("failure_kind", failureKind);
        } else {
            structured.add("failure_kind", JsonNull.INSTANCE);
        }
        if (reason != null) {
            structured.addProperty("degraded_reason", reason);
        }
        structured.addProperty("code_units_count", raw.codeUnitsCount());
        structured.addProperty("total_blocks", totalBlocks);
        structured.addProperty("total_instructions", raw.totalInstructions());
        structured.addProperty("entry_block_id", raw.entryBlockId());
        structured.add("exit_block_ids", toJsonStringArray(raw.exitBlockIds()));
        structured.addProperty("unreachable_block_count", raw.unreachableBlockCount());
        structured.addProperty("loop_count", 0);
        structured.addProperty("switch_count", switchesArr.size());
        structured.addProperty("exception_handler_count", excArr.size());
        structured.addProperty("blocks_offset", blocksOffset);
        structured.addProperty("max_blocks", maxBlocks);
        structured.addProperty("returned_blocks", blocksArr.size());
        structured.addProperty("has_more_blocks", hasMoreBlocks);
        structured.addProperty("max_chars", maxChars);
        structured.addProperty("emitted_chars", budget.totalEmittedChars());
        structured.addProperty("truncated", hasMoreBlocks || charsTruncated);
        structured.addProperty("chars_truncated", charsTruncated);
        if (hasMoreBlocks) {
            structured.addProperty("next_blocks_offset", actualSliceEnd);
        } else {
            structured.add("next_blocks_offset", JsonNull.INSTANCE);
        }
        structured.add("blocks", blocksArr);
        structured.add("switches", switchesArr);
        structured.add("loops", new JsonArray());
        structured.add("exception_handlers", excArr);

        if (dotRender != null) {
            structured.addProperty("dot", dotRender.dot());
            structured.addProperty("dot_truncated", dotRender.truncated());
        }

        return McpTool.successResult(
                String.format(
                        "Extracted raw JVM bytecode fallback CFG for %s#%s (%d blocks, %d instructions, poison_class=%s).",
                        cls.getFullName(),
                        mthNode.getMethodInfo().getShortId(),
                        totalBlocks,
                        raw.totalInstructions(),
                        poisoned
                ),
                structured
        );
    }

    private static JsonObject serializeContainer(IContainer container, int depth, RegionCounter counter) {
        JsonObject node = new JsonObject();
        if (container == null) {
            node.addProperty("kind", "null");
            return node;
        }
        if (container instanceof BlockNode bn) {
            node.addProperty("kind", "block");
            node.addProperty("block_id", blockId(bn));
            if (bn.getStartOffset() >= 0) {
                node.addProperty("start_offset_hex", String.format("0x%04x", bn.getStartOffset()));
            }
            return node;
        }
        if (depth >= MAX_REGION_DEPTH || counter.count >= MAX_REGION_NODES) {
            counter.truncated = true;
            node.addProperty("kind", container.getClass().getSimpleName());
            node.addProperty("truncated", true);
            return node;
        }
        counter.count++;

        switch (container) {
            case SwitchRegion swReg -> {
                node.addProperty("kind", "switch_region");
                node.addProperty("header_block", blockId(swReg.getHeader()));
                JsonArray cases = new JsonArray();
                for (SwitchRegion.CaseInfo ci : swReg.getCases()) {
                    JsonObject caseObj = new JsonObject();
                    caseObj.addProperty("is_default", ci.isDefaultCase());
                    JsonArray keys = new JsonArray();
                    for (Object k : ci.getKeys()) {
                        keys.add(k == SwitchRegion.DEFAULT_CASE_KEY
                                ? "default"
                                : summarizeSingleLine(String.valueOf(k), 120));
                    }
                    caseObj.add("keys", keys);
                    caseObj.add("body", serializeContainer(ci.getContainer(), depth + 1, counter));
                    cases.add(caseObj);
                }
                node.add("cases", cases);
            }
            case IfRegion ifReg -> {
                node.addProperty("kind", "if_region");
                if (ifReg.getCondition() != null) {
                    node.addProperty("condition", summarizeSingleLine(String.valueOf(ifReg.getCondition()), 160));
                }
                node.add("condition_blocks", blockNodeIds(ifReg.getConditionBlocks()));
                if (ifReg.getThenRegion() != null) {
                    node.add("then", serializeContainer(ifReg.getThenRegion(), depth + 1, counter));
                }
                if (ifReg.getElseRegion() != null) {
                    node.add("else", serializeContainer(ifReg.getElseRegion(), depth + 1, counter));
                }
            }
            case LoopRegion loopReg -> {
                node.addProperty("kind", "loop_region");
                node.addProperty("endless", loopReg.isEndless());
                node.addProperty("condition_at_end", loopReg.isConditionAtEnd());
                if (loopReg.getHeader() != null) {
                    node.addProperty("header_block", blockId(loopReg.getHeader()));
                }
                if (loopReg.getCondition() != null) {
                    node.addProperty("condition", summarizeSingleLine(String.valueOf(loopReg.getCondition()), 160));
                }
                if (loopReg.getBody() != null) {
                    node.add("body", serializeContainer(loopReg.getBody(), depth + 1, counter));
                }
            }
            case TryCatchRegion tcReg -> {
                node.addProperty("kind", "try_catch_region");
                node.add("try", serializeContainer(tcReg.getTryRegion(), depth + 1, counter));
                JsonArray catches = new JsonArray();
                for (Map.Entry<ExceptionHandler, IContainer> entry : tcReg.getCatchRegions().entrySet()) {
                    JsonObject cObj = new JsonObject();
                    cObj.addProperty("catch_type", entry.getKey().catchTypeStr());
                    cObj.addProperty("handler_offset", entry.getKey().getHandlerOffset());
                    cObj.add("body", serializeContainer(entry.getValue(), depth + 1, counter));
                    catches.add(cObj);
                }
                node.add("catches", catches);
                if (tcReg.getFinallyRegion() != null) {
                    node.add("finally", serializeContainer(tcReg.getFinallyRegion(), depth + 1, counter));
                }
            }
            case SynchronizedRegion syncReg -> {
                node.addProperty("kind", "synchronized_region");
                node.add("body", serializeContainer(syncReg.getRegion(), depth + 1, counter));
            }
            case IRegion reg -> {
                node.addProperty("kind", "sequence_region");
                JsonArray subArr = new JsonArray();
                for (IContainer sub : reg.getSubBlocks()) {
                    subArr.add(serializeContainer(sub, depth + 1, counter));
                    if (counter.count >= MAX_REGION_NODES) {
                        counter.truncated = true;
                        break;
                    }
                }
                node.add("children", subArr);
            }
            default -> {
                node.addProperty("kind", container.getClass().getSimpleName());
                node.addProperty("summary", summarizeSingleLine(container.baseString(), 120));
            }
        }
        return node;
    }

    private static DotRender buildJadxDot(JavaClass cls,
                                          MethodInfo info,
                                          List<BlockNode> blocks,
                                          BlockNode enterBlock,
                                          Set<BlockNode> handlerBlocks,
                                          Map<BlockNode, JsonObject> switchByBlock,
                                          int charCap) {
        if (charCap <= 0) {
            return new DotRender("", true);
        }
        String fullHeader = "digraph \"" + escapeDot(cls.getFullName() + "#" + info.getShortId()) + "\" {\n"
                + "  rankdir=TB;\n  node [shape=box, fontname=\"monospace\"];\n";
        if (fullHeader.length() + 1 > charCap) {
            String minimal = "digraph G {\n}";
            return minimal.length() <= charCap
                    ? new DotRender(minimal, true)
                    : new DotRender(minimal.substring(0, charCap), true);
        }

        StringBuilder sb = new StringBuilder(Math.min(charCap, 16_384));
        sb.append(fullHeader);
        boolean truncated = false;

        for (BlockNode b : blocks) {
            String id = blockId(b);
            InsnNode last = b.getInstructions().isEmpty() ? null : b.getInstructions().getLast();
            String term = last != null ? last.getType().name() : (b == enterBlock ? "ENTER" : "EXIT");
            String offStr = b.getStartOffset() >= 0 ? String.format("0x%04x", b.getStartOffset()) : "-";
            String line = String.format("  %s [label=\"%s (%s, %d insns, %s)\"];\n",
                    id, id, offStr, b.getInstructions().size(), escapeDot(term));
            if (sb.length() + line.length() + 1 > charCap) {
                truncated = true;
                break;
            }
            sb.append(line);
        }

        if (!truncated) {
            outer:
            for (BlockNode b : blocks) {
                String from = blockId(b);
                InsnNode last = b.getInstructions().isEmpty() ? null : b.getInstructions().getLast();
                Set<BlockNode> emitted = new LinkedHashSet<>();

                if (last instanceof IfNode ifNode) {
                    if (ifNode.getThenBlock() != null && emitted.add(ifNode.getThenBlock())) {
                        if (!appendDotEdge(sb, from, blockId(ifNode.getThenBlock()), "T", null, charCap)) {
                            truncated = true;
                            break;
                        }
                    }
                    if (ifNode.getElseBlock() != null && emitted.add(ifNode.getElseBlock())) {
                        if (!appendDotEdge(sb, from, blockId(ifNode.getElseBlock()), "F", null, charCap)) {
                            truncated = true;
                            break;
                        }
                    }
                } else if (switchByBlock.containsKey(b) && last instanceof SwitchInsn sw && !sw.needData()) {
                    int[] keys = sw.getKeys();
                    BlockNode[] targets = sw.getTargetBlocks();
                    Map<BlockNode, List<String>> groupedKeys = new LinkedHashMap<>();
                    if (targets != null) {
                        for (int i = 0; i < Math.min(keys.length, targets.length); i++) {
                            if (targets[i] != null) {
                                groupedKeys.computeIfAbsent(targets[i], ignored -> new ArrayList<>())
                                        .add(String.valueOf(sw.getKey(i)));
                            }
                        }
                    }
                    for (Map.Entry<BlockNode, List<String>> ge : groupedKeys.entrySet()) {
                        emitted.add(ge.getKey());
                        List<String> ks = ge.getValue();
                        String label = ks.size() <= 4
                                ? "case " + String.join(",", ks)
                                : "case " + String.join(",", ks.subList(0, 4)) + "...(+" + (ks.size() - 4) + ")";
                        if (!appendDotEdge(sb, from, blockId(ge.getKey()), label, null, charCap)) {
                            truncated = true;
                            break outer;
                        }
                    }
                    if (sw.getDefTargetBlock() != null && emitted.add(sw.getDefTargetBlock())) {
                        if (!appendDotEdge(sb, from, blockId(sw.getDefTargetBlock()), "default", null, charCap)) {
                            truncated = true;
                            break;
                        }
                    }
                }

                for (BlockNode succ : b.getSuccessors()) {
                    if (!emitted.add(succ)) {
                        continue;
                    }
                    boolean excEdge = handlerBlocks.contains(succ);
                    if (!appendDotEdge(sb, from, blockId(succ), excEdge ? "exc" : null, excEdge ? "dashed" : null, charCap)) {
                        truncated = true;
                        break outer;
                    }
                }
            }
        }
        sb.append("}");
        return new DotRender(sb.toString(), truncated);
    }

    private static DotRender buildRawDot(JavaClass cls, MethodInfo info, RawCfgResult raw, int charCap) {
        if (charCap <= 0) {
            return new DotRender("", true);
        }
        String fullHeader = "digraph \"" + escapeDot(cls.getFullName() + "#" + info.getShortId()) + "\" {\n"
                + "  rankdir=TB;\n  node [shape=box, fontname=\"monospace\"];\n";
        if (fullHeader.length() + 1 > charCap) {
            String minimal = "digraph G {\n}";
            return minimal.length() <= charCap
                    ? new DotRender(minimal, true)
                    : new DotRender(minimal.substring(0, charCap), true);
        }

        StringBuilder sb = new StringBuilder(Math.min(charCap, 16_384));
        sb.append(fullHeader);
        boolean truncated = false;

        Set<String> excTargets = new LinkedHashSet<>();
        for (RawResolvedException exc : raw.exceptionHandlers()) {
            excTargets.add(exc.handlerBlockId());
        }

        for (RawBlock b : raw.blocks()) {
            String line = String.format("  %s [label=\"%s (0x%04x..0x%04x, %d insns, %s)\"];\n",
                    b.blockId(), b.blockId(), b.startOffset(), b.endOffset(), b.insnCount(), escapeDot(b.terminator()));
            if (sb.length() + line.length() + 1 > charCap) {
                truncated = true;
                break;
            }
            sb.append(line);
        }

        if (!truncated) {
            outer:
            for (RawBlock b : raw.blocks()) {
                for (String succ : b.successors()) {
                    boolean isClean = b.cleanSuccessors().contains(succ);
                    String label = null;
                    if (b.blockId().equals(succ) && "goto".equals(b.terminator())) {
                        label = "loop";
                    } else if (succ.equals(b.trueTargetBlock()) && !succ.equals(b.falseTargetBlock())) {
                        label = "T";
                    } else if (succ.equals(b.falseTargetBlock()) && !succ.equals(b.trueTargetBlock())) {
                        label = "F";
                    } else if (!isClean && excTargets.contains(succ)) {
                        label = "exc";
                    }
                    if (!appendDotEdge(sb, b.blockId(), succ, label, !isClean ? "dashed" : null, charCap)) {
                        truncated = true;
                        break outer;
                    }
                }
            }
        }
        sb.append("}");
        return new DotRender(sb.toString(), truncated);
    }

    private static boolean appendDotEdge(StringBuilder sb,
                                         String from,
                                         String to,
                                         String label,
                                         String style,
                                         int charCap) {
        StringBuilder edge = new StringBuilder("  ").append(from).append(" -> ").append(to);
        if (label != null || style != null) {
            edge.append(" [");
            boolean needComma = false;
            if (label != null) {
                edge.append("label=\"").append(escapeDot(label)).append('"');
                needComma = true;
            }
            if (style != null) {
                if (needComma) {
                    edge.append(", ");
                }
                edge.append("style=").append(style);
            }
            edge.append(']');
        }
        edge.append(";\n");
        // Reserve 1 character for the closing '}' brace of the digraph.
        if (sb.length() + edge.length() + 1 > charCap) {
            return false;
        }
        sb.append(edge);
        return true;
    }

    private static String escapeDot(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", " ")
                .replace("\r", " ");
    }

    private static Set<BlockNode> computeReachableBlocks(List<BlockNode> allBlocks,
                                                         BlockNode enterBlock,
                                                         Set<BlockNode> handlerBlocks) {
        Set<BlockNode> reachable = new LinkedHashSet<>();
        if (allBlocks.isEmpty()) {
            return reachable;
        }
        ArrayDeque<BlockNode> queue = new ArrayDeque<>();
        BlockNode root = enterBlock != null ? enterBlock : allBlocks.getFirst();
        reachable.add(root);
        queue.add(root);
        for (BlockNode hb : handlerBlocks) {
            if (reachable.add(hb)) {
                queue.add(hb);
            }
        }
        while (!queue.isEmpty()) {
            BlockNode cur = queue.poll();
            for (BlockNode succ : cur.getSuccessors()) {
                if (reachable.add(succ)) {
                    queue.add(succ);
                }
            }
        }
        return reachable;
    }

    private static boolean isTerminalOrExitBlock(BlockNode block, BlockNode enterBlock, BlockNode syntheticExitBlock) {
        if (block == syntheticExitBlock || block.isMthExitBlock() || block.isReturnBlock()) {
            return true;
        }
        if (block == enterBlock && !block.getSuccessors().isEmpty()) {
            return false;
        }
        if (block.getSuccessors().isEmpty()) {
            return true;
        }
        if (!block.getInstructions().isEmpty()) {
            InsnType lastType = block.getInstructions().getLast().getType();
            return lastType == InsnType.RETURN || lastType == InsnType.THROW;
        }
        return false;
    }

    private static String classifyTerminator(BlockNode block,
                                             InsnNode last,
                                             BlockNode enterBlock,
                                             BlockNode syntheticExitBlock) {
        if (block == syntheticExitBlock || block.isMthExitBlock()) {
            return "method_exit";
        }
        if (last == null) {
            return block == enterBlock ? "method_enter" : (block.getSuccessors().size() == 1 ? "goto_or_fallthrough" : "empty");
        }
        return switch (last.getType()) {
            case IF -> "if";
            case SWITCH -> "switch";
            case GOTO -> "goto";
            case RETURN -> "return";
            case THROW -> "throw";
            default -> block.getSuccessors().isEmpty() ? "terminal" : "fallthrough";
        };
    }

    private static SwitchInsn findSwitchInsn(BlockNode block) {
        List<InsnNode> insns = block.getInstructions();
        for (int i = insns.size() - 1; i >= 0; i--) {
            if (insns.get(i) instanceof SwitchInsn sw) {
                return sw;
            }
        }
        return null;
    }

    private static BlockNode findBlockByStartOffset(List<BlockNode> blocks, int targetOffset) {
        for (BlockNode b : blocks) {
            if (b.getStartOffset() == targetOffset) {
                return b;
            }
        }
        return null;
    }

    private static String formatInsnSummary(InsnNode insn) {
        String prefix = insn.getOffset() >= 0 ? String.format("0x%04x: ", insn.getOffset()) : "";
        if (insn instanceof SwitchInsn sw) {
            String sel = sw.getArgsCount() > 0 ? String.valueOf(sw.getArg(0)) : "?";
            int count = sw.needData() ? 0 : sw.getKeys().length;
            return prefix + summarizeSingleLine(
                    (sw.isPacked() ? "PACKED_SWITCH (" : "SPARSE_SWITCH (") + sel + ", " + count + " cases)",
                    220
            );
        }
        if (insn instanceof IfNode ifNode) {
            String target = ifNode.getThenBlock() != null
                    ? blockId(ifNode.getThenBlock())
                    : String.format("0x%04x", ifNode.getTarget());
            String elseStr = ifNode.getElseBlock() != null ? " else " + blockId(ifNode.getElseBlock()) : "";
            return prefix + summarizeSingleLine(
                    "IF (" + ifNode.getArg(0) + " " + ifNode.getOp().getSymbol() + " " + ifNode.getArg(1) + ") -> " + target + elseStr,
                    220
            );
        }
        if (insn instanceof GotoNode gotoNode) {
            return prefix + String.format("GOTO 0x%04x", gotoNode.getTarget());
        }
        String raw = String.valueOf(insn);
        // Strip leading duplicate offset produced by InsnNode.toString() if already prefixed.
        if (insn.getOffset() >= 0 && raw.startsWith(String.format("0x%04x: ", insn.getOffset()))) {
            raw = raw.substring(8);
        }
        return prefix + summarizeSingleLine(raw, 220);
    }

    private static String summarizeSingleLine(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String clean = text.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen - 3) + "...";
    }

    private static String blockId(BlockNode block) {
        return "B" + block.getCId();
    }

    private static JsonArray blockNodeIds(List<BlockNode> nodes) {
        JsonArray arr = new JsonArray();
        if (nodes != null) {
            for (BlockNode n : nodes) {
                if (n != null) {
                    arr.add(blockId(n));
                }
            }
        }
        return arr;
    }

    private static JsonArray toJsonStringArray(List<String> items) {
        JsonArray arr = new JsonArray();
        for (String item : items) {
            arr.add(item);
        }
        return arr;
    }

    private static JsonObject createHeader(JavaClass cls,
                                           MethodNode mthNode,
                                           MethodInfo info,
                                           AccessInfo acc,
                                           String mode) {
        JsonObject obj = new JsonObject();
        obj.addProperty("class_name", cls.getFullName());
        obj.addProperty("display_class_name", cls.getFullName());
        obj.addProperty("raw_class_name", cls.getRawName());
        obj.addProperty("method_name", mthNode.getAlias());
        obj.addProperty("display_method_name", mthNode.getAlias());
        obj.addProperty("raw_method_name", info.getName());
        obj.addProperty("method_short_id", info.getShortId());
        obj.addProperty("signature", info.makeSignature(true));
        obj.addProperty("access_flags", acc.makeString(true).trim());
        obj.addProperty("is_native", acc.isNative());
        obj.addProperty("is_abstract", acc.isAbstract());
        obj.addProperty("mode", mode);
        return obj;
    }

    private static void populateEmptyGraphFields(JsonObject structured,
                                                 int blocksOffset,
                                                 int maxBlocks,
                                                 boolean includeDot) {
        structured.addProperty("total_blocks", 0);
        structured.addProperty("total_instructions", 0);
        structured.add("entry_block_id", JsonNull.INSTANCE);
        structured.add("exit_block_ids", new JsonArray());
        structured.addProperty("unreachable_block_count", 0);
        structured.addProperty("loop_count", 0);
        structured.addProperty("switch_count", 0);
        structured.addProperty("exception_handler_count", 0);
        structured.addProperty("blocks_offset", blocksOffset);
        structured.addProperty("max_blocks", maxBlocks);
        structured.addProperty("returned_blocks", 0);
        structured.addProperty("has_more_blocks", false);
        structured.addProperty("truncated", false);
        structured.addProperty("chars_truncated", false);
        structured.add("next_blocks_offset", JsonNull.INSTANCE);
        structured.add("blocks", new JsonArray());
        structured.add("switches", new JsonArray());
        structured.add("loops", new JsonArray());
        structured.add("exception_handlers", new JsonArray());
        if (includeDot) {
            String emptyDot = "digraph empty {}";
            structured.addProperty("dot", emptyDot);
            structured.addProperty("dot_truncated", false);
            structured.addProperty("emitted_chars", emptyDot.length());
        } else {
            structured.addProperty("emitted_chars", 0);
        }
    }

    private static EnumSet<AFlag> snapshotFlags(MethodNode mth) {
        EnumSet<AFlag> flags = EnumSet.noneOf(AFlag.class);
        for (AFlag flag : AFlag.values()) {
            if (mth.contains(flag)) {
                flags.add(flag);
            }
        }
        return flags;
    }

    private static void restoreFlags(MethodNode mth, EnumSet<AFlag> saved) {
        for (AFlag flag : AFlag.values()) {
            if (saved.contains(flag)) {
                if (!mth.contains(flag)) {
                    mth.add(flag);
                }
            } else if (mth.contains(flag)) {
                mth.remove(flag);
            }
        }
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

    private static final class RegionCounter {
        int count;
        boolean truncated;
    }

    private static final class CharBudget {
        private final int maxChars;
        private final int blockCap;
        private int blockCharsUsed;
        private int dotCharsUsed;
        private boolean truncated;

        CharBudget(int maxChars, boolean includeDot, boolean includeInstructions) {
            this.maxChars = maxChars;
            if (!includeInstructions) {
                this.blockCap = 0;
            } else if (!includeDot) {
                this.blockCap = maxChars;
            } else {
                int dotReserve = Math.min(8192, Math.max(256, maxChars / 3));
                this.blockCap = Math.max(0, maxChars - dotReserve);
            }
        }

        boolean tryConsumeBlockChars(int chars) {
            if (blockCharsUsed + chars > blockCap) {
                truncated = true;
                return false;
            }
            blockCharsUsed += chars;
            return true;
        }

        boolean exhaustedForBlocks() {
            return blockCharsUsed >= blockCap;
        }

        int remainingForDot() {
            return Math.max(0, maxChars - blockCharsUsed);
        }

        void recordDotChars(int chars, boolean dotTruncated) {
            this.dotCharsUsed = Math.max(0, chars);
            if (dotTruncated) {
                this.truncated = true;
            }
        }

        int totalEmittedChars() {
            return blockCharsUsed + dotCharsUsed;
        }

        boolean wasTruncated() {
            return truncated;
        }
    }

    private record DotRender(String dot, boolean truncated) {}
}
