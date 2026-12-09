package me.naptila.jadxmcp;

import jadx.api.DecompilationMode;
import me.naptila.jadxmcp.mcp.JadxRuntimeInfo;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.JadxSessionContext.OpenOptions;
import me.naptila.jadxmcp.mcp.McpHttpServer;
import me.naptila.jadxmcp.mcp.McpRequestHandler;
import me.naptila.jadxmcp.mcp.McpToolRegistry;
import me.naptila.jadxmcp.mcp.WorkerHealth;
import me.naptila.jadxmcp.mcp.WorkerOperationCoordinator;
import me.naptila.jadxmcp.mcp.internal.HealthHandler;
import me.naptila.jadxmcp.mcp.internal.SaveProjectHandler;
import me.naptila.jadxmcp.mcp.internal.ShutdownHandler;
import me.naptila.jadxmcp.mcp.tools.ApplyMappingsTool;
import me.naptila.jadxmcp.mcp.tools.CommentNodeTool;
import me.naptila.jadxmcp.mcp.tools.DecompileClassTool;
import me.naptila.jadxmcp.mcp.tools.DecompileMethodTool;
import me.naptila.jadxmcp.mcp.tools.ExportMappingsTool;
import me.naptila.jadxmcp.mcp.tools.ExportSourcesTool;
import me.naptila.jadxmcp.mcp.tools.GetClassInfoTool;
import me.naptila.jadxmcp.mcp.tools.GetClassSmaliTool;
import me.naptila.jadxmcp.mcp.tools.GetManifestTool;
import me.naptila.jadxmcp.mcp.tools.GetMethodCfgTool;
import me.naptila.jadxmcp.mcp.tools.GetXrefsTool;
import me.naptila.jadxmcp.mcp.tools.InspectArchiveTool;
import me.naptila.jadxmcp.mcp.tools.ListClassesTool;
import me.naptila.jadxmcp.mcp.tools.ListPackagesTool;
import me.naptila.jadxmcp.mcp.tools.ListResourcesTool;
import me.naptila.jadxmcp.mcp.tools.ReadResourceTool;
import me.naptila.jadxmcp.mcp.tools.RenameSymbolTool;
import me.naptila.jadxmcp.mcp.tools.ResolveResourceTool;
import me.naptila.jadxmcp.mcp.tools.SearchClassesAndMembersTool;
import me.naptila.jadxmcp.mcp.tools.SearchCodeTool;
import me.naptila.jadxmcp.mcp.tools.SearchResourcesTool;
import me.naptila.jadxmcp.mcp.tools.WorkspaceInfoTool;
import me.naptila.jadxmcp.mcp.util.ToolErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Headless Worker entry point launched by {@code jadx-mcp-bridge} alongside a local {@code jadx-*-all.jar}.
 */
public final class JadxMcpWorkerMain {
    private static final Logger LOG = LoggerFactory.getLogger(JadxMcpWorkerMain.class);

    private JadxMcpWorkerMain() {
    }

    public static void main(String[] args) {
        System.setProperty("java.awt.headless", "true");

        String token = System.getenv("JADX_MCP_TOKEN");
        if (token == null || token.isBlank()) {
            System.err.println("FATAL: JADX_MCP_TOKEN environment variable is required.");
            System.exit(2);
            return;
        }

        ParsedCli cli;
        try {
            cli = parseArgs(args);
        } catch (IllegalArgumentException ex) {
            System.err.println("FATAL: " + ex.getMessage());
            System.exit(2);
            return;
        }

        int port = parsePort();
        JadxRuntimeInfo runtimeInfo = JadxRuntimeInfo.probe();
        JadxSessionContext sessionContext = new JadxSessionContext();
        WorkerOperationCoordinator coordinator = new WorkerOperationCoordinator();

        String canonicalExpectedInput = null;
        Path resolvedInputPath = null;
        if (cli.inputPath() != null) {
            try {
                resolvedInputPath = cli.inputPath().toRealPath();
                canonicalExpectedInput = resolvedInputPath.toString();
            } catch (Exception ex) {
                System.err.println("FATAL: Input path could not be resolved: " + ex.getMessage());
                System.exit(2);
                return;
            }
        }

        WorkerHealth health = new WorkerHealth(
                sessionContext::isOpen,
                canonicalExpectedInput,
                runtimeInfo
        );

        McpToolRegistry registry = new McpToolRegistry(List.of(
                new WorkspaceInfoTool(sessionContext, runtimeInfo),
                new ListPackagesTool(sessionContext),
                new ListClassesTool(sessionContext),
                new GetClassInfoTool(sessionContext),
                new DecompileClassTool(sessionContext),
                new DecompileMethodTool(sessionContext),
                new GetMethodCfgTool(sessionContext),
                new GetClassSmaliTool(sessionContext),
                new ExportSourcesTool(sessionContext),
                new ListResourcesTool(sessionContext),
                new GetManifestTool(sessionContext),
                new ReadResourceTool(sessionContext),
                new ResolveResourceTool(sessionContext),
                new InspectArchiveTool(sessionContext),
                new SearchClassesAndMembersTool(sessionContext),
                new SearchCodeTool(sessionContext),
                new SearchResourcesTool(sessionContext),
                new GetXrefsTool(sessionContext),
                new RenameSymbolTool(sessionContext),
                new CommentNodeTool(sessionContext),
                new ApplyMappingsTool(sessionContext),
                new ExportMappingsTool(sessionContext)
        ));

        CountDownLatch exitLatch = new CountDownLatch(1);
        HealthHandler healthHandler = new HealthHandler(health, registry, coordinator, sessionContext);
        SaveProjectHandler saveProjectHandler = new SaveProjectHandler(sessionContext);

        McpHttpServer[] serverRef = new McpHttpServer[1];
        ExecutorService loaderExecutor = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().daemon(true).name("jadx-mcp-loader").factory()
        );

        Runnable shutdownAction = () -> {
            Thread stopper = Thread.ofPlatform().daemon(false).name("jadx-mcp-shutdown").start(() -> {
                try {
                    loaderExecutor.shutdownNow();
                    if (serverRef[0] != null) {
                        serverRef[0].stop();
                    }
                    coordinator.close();
                    sessionContext.close();
                } finally {
                    exitLatch.countDown();
                }
            });
            if (stopper == null) {
                exitLatch.countDown();
            }
        };

        ShutdownHandler shutdownHandler = new ShutdownHandler(coordinator, shutdownAction);
        McpRequestHandler requestHandler = new McpRequestHandler(
                health,
                registry,
                coordinator,
                healthHandler,
                saveProjectHandler,
                shutdownHandler
        );

        try {
            McpHttpServer server = new McpHttpServer(port, token, requestHandler);
            serverRef[0] = server;
            server.start();
            LOG.info("JADX MCP Worker listening on 127.0.0.1:{}", server.getPort());
        } catch (Exception ex) {
            System.err.println("FATAL: Failed to bind Worker HTTP endpoint: " + ex.getMessage());
            System.exit(1);
            return;
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                loaderExecutor.shutdownNow();
                if (serverRef[0] != null) {
                    serverRef[0].stop();
                }
                coordinator.close();
                sessionContext.close();
            } catch (Exception ignored) {
                // Best-effort cleanup on JVM termination.
            }
        }, "jadx-mcp-shutdown-hook"));

        if (resolvedInputPath != null && runtimeInfo.compatible()) {
            Path finalInput = resolvedInputPath;
            loaderExecutor.execute(() -> {
                try {
                    coordinator.execute(() -> {
                        sessionContext.load(finalInput, cli.dataDir(), cli.options());
                        health.markWorkspaceReady(finalInput.toString());
                        LOG.info("JADX workspace ready for {}", finalInput.getFileName());
                        return null;
                    });
                } catch (Throwable ex) {
                    String errMsg = "JADX load failed: " + ToolErrors.safeExceptionMessage(ex);
                    LOG.error("FATAL: {}", errMsg, ex);
                    health.setLastError(errMsg);
                }
            });
        }

        try {
            exitLatch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        System.exit(0);
    }

    private static int parsePort() {
        String raw = System.getProperty("jadx.mcp.port", "0").trim();
        try {
            int port = Integer.parseInt(raw);
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("jadx.mcp.port out of range");
            }
            return port;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("jadx.mcp.port must be an integer", ex);
        }
    }

    private static ParsedCli parseArgs(String[] args) {
        Path dataDir = null;
        Path inputPath = null;
        boolean deobf = false;
        int deobfMin = 3;
        int deobfMax = 64;
        DecompilationMode mode = DecompilationMode.AUTO;
        boolean showInconsistent = true;
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        boolean replaceConsts = true;
        boolean inlineMethods = true;
        boolean inlineAnonymous = true;
        boolean verifyDexChecksum = false;
        List<Path> extraInputs = new ArrayList<>();
        Path stagedRecipesFile = null;

        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            switch (flag) {
                case "--data-dir" -> dataDir = Path.of(requireNext(args, ++i, flag));
                case "--input" -> inputPath = Path.of(requireNext(args, ++i, flag));
                case "--extra-input" -> extraInputs.add(Path.of(requireNext(args, ++i, flag)).toAbsolutePath().normalize());
                case "--staged-recipes-file" -> stagedRecipesFile = Path.of(requireNext(args, ++i, flag)).toAbsolutePath().normalize();
                case "--deobf" -> deobf = Boolean.parseBoolean(requireNext(args, ++i, flag));
                case "--deobf-min" -> deobfMin = Integer.parseInt(requireNext(args, ++i, flag));
                case "--deobf-max" -> deobfMax = Integer.parseInt(requireNext(args, ++i, flag));
                case "--mode" -> mode = DecompilationMode.valueOf(
                        requireNext(args, ++i, flag).trim().toUpperCase(Locale.ROOT)
                );
                case "--show-inconsistent" -> showInconsistent = Boolean.parseBoolean(
                        requireNext(args, ++i, flag)
                );
                case "--threads" -> threads = Math.max(1, Math.min(32, Integer.parseInt(requireNext(args, ++i, flag))));
                case "--replace-consts" -> replaceConsts = Boolean.parseBoolean(requireNext(args, ++i, flag));
                case "--inline-methods" -> inlineMethods = Boolean.parseBoolean(requireNext(args, ++i, flag));
                case "--inline-anonymous" -> inlineAnonymous = Boolean.parseBoolean(requireNext(args, ++i, flag));
                case "--verify-dex-checksum" -> verifyDexChecksum = Boolean.parseBoolean(requireNext(args, ++i, flag));
                default -> throw new IllegalArgumentException("Unknown Worker CLI argument: " + flag);
            }
        }

        if (dataDir == null) {
            throw new IllegalArgumentException("--data-dir is required");
        }
        if (inputPath != null && !Files.isRegularFile(inputPath)) {
            throw new IllegalArgumentException("--input does not name an existing regular file: " + inputPath);
        }
        for (Path extra : extraInputs) {
            if (!Files.isRegularFile(extra)) {
                throw new IllegalArgumentException("--extra-input does not name an existing regular file: " + extra);
            }
        }
        String stagedRecipesJson = null;
        if (stagedRecipesFile != null) {
            if (!Files.isRegularFile(stagedRecipesFile)) {
                throw new IllegalArgumentException("--staged-recipes-file does not exist: " + stagedRecipesFile);
            }
            try {
                stagedRecipesJson = Files.readString(stagedRecipesFile, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new IllegalArgumentException("Failed to read --staged-recipes-file: " + ex.getMessage(), ex);
            }
        }
        if (deobfMin < 0 || deobfMax < deobfMin || deobfMax > 512) {
            throw new IllegalArgumentException("invalid deobfuscation length bounds");
        }

        return new ParsedCli(
                dataDir.toAbsolutePath().normalize(),
                inputPath != null ? inputPath.toAbsolutePath().normalize() : null,
                new OpenOptions(
                        deobf,
                        deobfMin,
                        deobfMax,
                        mode,
                        showInconsistent,
                        threads,
                        replaceConsts,
                        inlineMethods,
                        inlineAnonymous,
                        verifyDexChecksum,
                        List.copyOf(extraInputs),
                        stagedRecipesJson
                )
        );
    }

    private static String requireNext(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }

    private record ParsedCli(Path dataDir, Path inputPath, OpenOptions options) {}
}
