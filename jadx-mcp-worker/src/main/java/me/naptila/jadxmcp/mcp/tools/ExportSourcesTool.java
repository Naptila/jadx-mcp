package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;
import jadx.api.impl.NoOpCodeCache;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.internal.AtomicFileInstaller;
import me.naptila.jadxmcp.mcp.internal.HeadlessJadxFilesGetter;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Batch-exports decompiled Java sources, decoded resources, or a Gradle project to a directory or ZIP archive.
 */
public final class ExportSourcesTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(
            "output_path",
            "package_filter",
            "include_sources",
            "include_resources",
            "export_gradle",
            "overwrite"
    );

    private final JadxSessionContext session;

    public ExportSourcesTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "export_sources";
    }

    @Override
    public String description() {
        return "Batch-export decompiled Java sources (applying current session renames/comments), decoded resources, or an Android Studio Gradle project to an absolute directory or .zip file.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("output_path", JsonSchemas.nonEmptyString("Absolute output directory path or .zip file path."));
        props.put("package_filter", JsonSchemas.string("Optional package prefix filter (e.g. 'com.example.app') to export only matching classes."));
        props.put("include_sources", JsonSchemas.bool(true, "Include decompiled Java source files."));
        props.put("include_resources", JsonSchemas.bool(false, "Include decoded AndroidManifest.xml, resources.arsc XMLs, and raw assets."));
        props.put("export_gradle", JsonSchemas.bool(false, "Generate a buildable Gradle project layout."));
        props.put("overwrite", JsonSchemas.bool(false, "Allow overwriting an existing .zip file or non-empty target directory."));
        return JsonSchemas.object(props, List.of("output_path"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String rawOut = ToolArguments.requiredString(arguments, "output_path");
        String pkgFilter = ToolArguments.optionalString(arguments, "package_filter");
        String normalizedPkg = pkgFilter != null ? pkgFilter.trim().replace('/', '.') : null;
        boolean includeSources = ToolArguments.bool(arguments, "include_sources", true);
        boolean includeResources = ToolArguments.bool(arguments, "include_resources", false);
        boolean exportGradle = ToolArguments.bool(arguments, "export_gradle", false);
        boolean overwrite = ToolArguments.bool(arguments, "overwrite", false);

        if (!includeSources && !includeResources && !exportGradle) {
            throw new IllegalArgumentException("at least one of include_sources, include_resources, or export_gradle must be true");
        }

        Path destination = Path.of(rawOut);
        if (!destination.isAbsolute()) {
            throw new IllegalArgumentException("output_path must be an absolute path");
        }
        Path normalizedDest = destination.normalize();

        try {
            for (Path protectedPath : session.protectedInputPaths()) {
                if (Files.exists(normalizedDest) && normalizedDest.toRealPath().equals(protectedPath.toRealPath())) {
                    return ToolErrors.error("invalid_output_path", "output_path must not overwrite a session input file");
                }
            }

            boolean isZipOutput = normalizedDest.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip");
            if (isZipOutput) {
                return exportAsZip(normalizedDest, normalizedPkg, includeSources, includeResources, exportGradle, overwrite);
            } else {
                return exportToDirectory(normalizedDest, normalizedPkg, includeSources, includeResources, exportGradle, overwrite);
            }
        } catch (FileAlreadyExistsException ex) {
            return ToolErrors.error(
                    "output_exists",
                    "Destination already exists; set overwrite=true to replace: " + normalizedDest
            );
        } catch (Exception ex) {
            return ToolErrors.error(
                    "export_failed",
                    "Export failed: " + ToolErrors.safeExceptionMessage(ex)
            );
        }
    }

    private JsonObject exportAsZip(Path zipDest,
                                   String pkgFilter,
                                   boolean includeSources,
                                   boolean includeResources,
                                   boolean exportGradle,
                                   boolean overwrite) throws IOException {
        Path stagingRoot = session.sessionDataDir().resolve("export-" + UUID.randomUUID());
        Files.createDirectories(stagingRoot);
        AtomicInteger entryCounter = new AtomicInteger();
        try {
            Path exportDir = stagingRoot.resolve("content");
            Files.createDirectories(exportDir);
            Set<String> skippedPoison = runIsolatedExport(exportDir, pkgFilter, includeSources, includeResources, exportGradle);

            AtomicFileInstaller.Result installed = AtomicFileInstaller.install(
                    session.protectedInputPaths(),
                    zipDest,
                    overwrite,
                    tempZip -> entryCounter.set(packDirectoryToZip(exportDir, tempZip)),
                    AtomicFileInstaller::validateNonEmptyFile
            );

            JsonObject structured = new JsonObject();
            structured.addProperty("output_path", installed.path().toString());
            structured.addProperty("output_type", "zip");
            structured.addProperty("size_bytes", installed.sizeBytes());
            structured.addProperty("total_bytes", installed.sizeBytes());
            structured.addProperty("exported_files", entryCounter.get());
            structured.addProperty("include_sources", includeSources);
            structured.addProperty("include_resources", includeResources);
            structured.addProperty("export_gradle", exportGradle);
            addSkippedPoisonMetadata(structured, skippedPoison);

            return McpTool.successResult(
                    String.format("Exported %d files to ZIP %s (%d bytes).",
                            entryCounter.get(), installed.path(), installed.sizeBytes()),
                    structured
            );
        } finally {
            deleteRecursively(stagingRoot);
        }
    }

    private JsonObject exportToDirectory(Path dirDest,
                                         String pkgFilter,
                                         boolean includeSources,
                                         boolean includeResources,
                                         boolean exportGradle,
                                         boolean overwrite) throws IOException {
        if (Files.exists(dirDest)) {
            if (!Files.isDirectory(dirDest)) {
                throw new IOException("output_path exists and is not a directory: " + dirDest);
            }
            try (Stream<Path> entries = Files.list(dirDest)) {
                if (entries.findAny().isPresent() && !overwrite) {
                    throw new FileAlreadyExistsException(dirDest.toString());
                }
            }
        } else {
            Files.createDirectories(dirDest);
        }

        Set<String> skippedPoison = runIsolatedExport(dirDest, pkgFilter, includeSources, includeResources, exportGradle);
        long fileCount = 0L;
        long totalBytes = 0L;
        try (Stream<Path> walk = Files.walk(dirDest)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                fileCount++;
                totalBytes += Files.size(p);
            }
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("output_path", dirDest.toRealPath().toString());
        structured.addProperty("output_type", "directory");
        structured.addProperty("exported_files", fileCount);
        structured.addProperty("total_bytes", totalBytes);
        structured.addProperty("include_sources", includeSources);
        structured.addProperty("include_resources", includeResources);
        structured.addProperty("export_gradle", exportGradle);
        addSkippedPoisonMetadata(structured, skippedPoison);

        return McpTool.successResult(
                String.format("Exported %d files (%d bytes) to directory %s.", fileCount, totalBytes, dirDest),
                structured
        );
    }

    private Set<String> runIsolatedExport(Path outDir,
                                          String pkgFilter,
                                          boolean includeSources,
                                          boolean includeResources,
                                          boolean exportGradle) throws IOException {
        Path tempEnv = session.sessionDataDir().resolve("exporter-env-" + UUID.randomUUID());
        Files.createDirectories(tempEnv);
        JadxSessionContext.OpenOptions opts = session.openOptions();
        Map<String, JadxSessionContext.PoisonClassRecord> knownPoison = session.poisonClasses();
        Set<String> skippedPoison = java.util.Collections.synchronizedSet(new LinkedHashSet<>());

        JadxArgs args = new JadxArgs();
        List<File> inputFiles = session.loadedBinaryPaths().stream().map(Path::toFile).toList();
        args.setInputFiles(inputFiles);
        args.setFilesGetter(new HeadlessJadxFilesGetter(tempEnv));
        args.setCodeCache(new NoOpCodeCache());
        args.setThreadsCount(opts.threadsCount());
        args.setDeobfuscationOn(opts.deobfuscate());
        args.setDeobfuscationMinLength(opts.deobfMinLen());
        args.setDeobfuscationMaxLength(opts.deobfMaxLen());
        args.setDecompilationMode(opts.decompilationMode());
        args.setShowInconsistentCode(opts.showInconsistentCode());
        args.setCodeData(session.codeData());
        args.setOutDir(outDir.toFile());
        args.setSkipSources(!includeSources);
        args.setSkipResources(!includeResources && !exportGradle);
        args.setExportAsGradleProject(exportGradle);
        boolean hasPkgFilter = pkgFilter != null && !pkgFilter.isBlank();
        if (hasPkgFilter || !knownPoison.isEmpty()) {
            args.setClassFilter(clsFullName -> {
                if (clsFullName == null) {
                    return false;
                }
                if (hasPkgFilter && !(clsFullName.equals(pkgFilter) || clsFullName.startsWith(pkgFilter + "."))) {
                    return false;
                }
                JadxSessionContext.PoisonClassRecord poison = knownPoison.get(clsFullName);
                if (poison == null && clsFullName.startsWith("defpackage.")) {
                    poison = knownPoison.get(clsFullName.substring("defpackage.".length()));
                }
                if (poison != null && "bytecode_decode_oom".equals(poison.failureKind())) {
                    skippedPoison.add(poison.displayClassName());
                    return false;
                }
                return true;
            });
        }

        try (JadxDecompiler exporter = new JadxDecompiler(args)) {
            ToolCancellation.checkCancelled();
            exporter.load();
            ToolCancellation.checkCancelled();
            exporter.save();
        } catch (OutOfMemoryError oom) {
            System.gc();
            throw new IOException("Export aborted due to OutOfMemoryError (narrow package_filter or increase JADX_WORKER_MAX_HEAP_MB)");
        } finally {
            deleteRecursively(tempEnv);
        }
        return skippedPoison;
    }

    private static void addSkippedPoisonMetadata(JsonObject structured, Set<String> skippedPoison) {
        if (skippedPoison != null && !skippedPoison.isEmpty()) {
            JsonArray arr = new JsonArray();
            for (String cls : skippedPoison) {
                arr.add(cls);
            }
            structured.add("skipped_poison_classes", arr);
        }
    }

    private static int packDirectoryToZip(Path sourceDir, Path zipFile) throws IOException {
        AtomicInteger count = new AtomicInteger();
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipFile), StandardCharsets.UTF_8)) {
            Files.walkFileTree(sourceDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    ToolCancellation.checkCancelled();
                    String rel = sourceDir.relativize(file).toString().replace('\\', '/');
                    ZipEntry entry = new ZipEntry(rel);
                    entry.setTime(0L);
                    zos.putNextEntry(entry);
                    Files.copy(file, zos);
                    zos.closeEntry();
                    count.incrementAndGet();
                    return FileVisitResult.CONTINUE;
                }
            });
            if (count.get() == 0) {
                ZipEntry marker = new ZipEntry("_jadx-mcp/empty.txt");
                marker.setTime(0L);
                zos.putNextEntry(marker);
                zos.write("No files matched the export filter.\n".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return count.get();
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Best-effort temporary directory cleanup.
                }
            });
        } catch (IOException ignored) {
            // Best-effort temporary directory cleanup.
        }
    }
}
