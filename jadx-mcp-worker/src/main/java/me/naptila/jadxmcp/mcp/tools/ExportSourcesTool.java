package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jadx.api.ICodeInfo;
import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.ResourceFile;
import jadx.api.ResourceType;
import jadx.api.ResourcesLoader;
import jadx.api.security.IJadxSecurity;
import jadx.core.dex.attributes.AFlag;
import jadx.core.dex.info.ClassInfo;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.RootNode;
import jadx.core.dex.visitors.SaveCode;
import jadx.core.export.ExportGradle;
import jadx.core.export.OutDirs;
import jadx.core.utils.files.FileUtils;
import jadx.core.xmlgen.ResContainer;
import jadx.core.xmlgen.ResourcesSaver;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.JadxSessionContext.PoisonClassRecord;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.internal.AtomicFileInstaller;
import me.naptila.jadxmcp.mcp.internal.BoundedLruCodeCache;
import me.naptila.jadxmcp.mcp.tools.SafeDecompileSupport.DecompileOutcome;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.NodeLookupSupport;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolCancellation;
import me.naptila.jadxmcp.mcp.util.ToolErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Batch-exports decompiled Java sources, decoded resources, or a Gradle project directly from the live
 * {@link JadxSessionContext} without spawning a duplicate {@link JadxDecompiler} instance.
 */
public final class ExportSourcesTool implements McpTool {
    private static final Logger LOG = LoggerFactory.getLogger(ExportSourcesTool.class);

    private static final Set<String> ALLOWED_ARGS = Set.of(
            "output_path",
            "package_filter",
            "class_filter",
            "resource_filter",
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
        return "Batch-export decompiled Java sources (preserving live session renames, comments, verify_dex_checksum=false inputs, and poison-class containment without workspace reload), decoded resources, or an Android Studio Gradle project to an absolute directory or .zip file.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put("output_path", JsonSchemas.nonEmptyString("Absolute output directory path or .zip file path."));
        props.put("package_filter", JsonSchemas.string("Optional package prefix filter (dot or slash separated, matched against both active renamed alias and raw packages) to export only matching classes."));
        props.put("class_filter", JsonSchemas.string("Optional case-insensitive substring or class-name filter matched against both active renamed aliases and raw class names (including inner classes)."));
        props.put("resource_filter", JsonSchemas.string("Optional case-insensitive substring filter on resource or ARSC subfile paths when include_resources=true."));
        props.put("include_sources", JsonSchemas.bool(true, "Include decompiled Java source files."));
        props.put("include_resources", JsonSchemas.bool(false, "Include decoded AndroidManifest.xml, resources.arsc XMLs, and raw assets."));
        props.put("export_gradle", JsonSchemas.bool(false, "Generate a buildable Gradle project layout."));
        props.put("overwrite", JsonSchemas.bool(false, "Allow replacing an existing .zip file or non-empty target export directory."));
        return JsonSchemas.object(props, List.of("output_path"));
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String rawOut = ToolArguments.requiredString(arguments, "output_path");
        String normalizedPkg = normalizePackageFilter(ToolArguments.optionalString(arguments, "package_filter"));
        String normalizedClsFilter = normalizeClassFilter(ToolArguments.optionalString(arguments, "class_filter"));
        String rawResFilter = ToolArguments.optionalString(arguments, "resource_filter");
        String normalizedResFilter = (rawResFilter != null && !rawResFilter.isBlank())
                ? ResourceSupport.normalizePath(NodeLookupSupport.unescapeUnicode(rawResFilter))
                : null;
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
        boolean isZipOutput = normalizedDest.getFileName() != null
                && normalizedDest.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip");

        try {
            JsonObject destErr = validateSafeDestination(normalizedDest, isZipOutput);
            if (destErr != null) {
                return destErr;
            }

            Predicate<String> classMatcher = normalizedClsFilter != null
                    ? ListPackagesTool.buildMatcher(normalizedClsFilter, false)
                    : null;
            Predicate<String> resourceMatcher = normalizedResFilter != null
                    ? ListPackagesTool.buildMatcher(normalizedResFilter, false)
                    : null;

            if (isZipOutput) {
                return exportAsZip(
                        normalizedDest,
                        normalizedPkg,
                        classMatcher,
                        resourceMatcher,
                        includeSources,
                        includeResources,
                        exportGradle,
                        overwrite
                );
            }
            return exportToDirectory(
                    normalizedDest,
                    normalizedPkg,
                    classMatcher,
                    resourceMatcher,
                    includeSources,
                    includeResources,
                    exportGradle,
                    overwrite
            );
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

    private JsonObject validateSafeDestination(Path normalizedDest, boolean isZipOutput) throws IOException {
        Path resolvedDest = resolveExistingOrParentRealPath(normalizedDest);
        for (Path protectedPath : session.protectedInputPaths()) {
            Path realProtected = Files.exists(protectedPath)
                    ? protectedPath.toRealPath()
                    : protectedPath.toAbsolutePath().normalize();
            if (resolvedDest.equals(realProtected)) {
                return ToolErrors.error("invalid_output_path", "output_path must not overwrite a session input file");
            }
            if (!isZipOutput && realProtected.startsWith(resolvedDest)) {
                return ToolErrors.error("invalid_output_path", "output_path directory must not contain a session input file");
            }
        }

        if (!isZipOutput) {
            if (resolvedDest.getNameCount() < 2) {
                return ToolErrors.error(
                        "invalid_output_path",
                        "output_path directory must not target a root or top-level system directory: " + normalizedDest
                );
            }
            Path sessionDir = session.sessionDataDir();
            if (sessionDir != null) {
                Path realSessionDir = Files.exists(sessionDir)
                        ? sessionDir.toRealPath()
                        : sessionDir.toAbsolutePath().normalize();
                if (realSessionDir.startsWith(resolvedDest) || resolvedDest.startsWith(realSessionDir)) {
                    return ToolErrors.error(
                            "invalid_output_path",
                            "output_path directory must not overlap the session runtime directory"
                    );
                }
            }
            String userHome = System.getProperty("user.home");
            if (userHome != null && !userHome.isBlank()) {
                Path homePath = Path.of(userHome);
                Path realHome = Files.exists(homePath)
                        ? homePath.toRealPath()
                        : homePath.toAbsolutePath().normalize();
                if (resolvedDest.equals(realHome)) {
                    return ToolErrors.error(
                            "invalid_output_path",
                            "output_path directory must not be the user home directory"
                    );
                }
            }
        }
        return null;
    }

    private static Path resolveExistingOrParentRealPath(Path normalized) throws IOException {
        if (Files.exists(normalized)) {
            return normalized.toRealPath();
        }
        Path parent = normalized.getParent();
        if (parent != null && Files.exists(parent)) {
            return parent.toRealPath().resolve(normalized.getFileName()).normalize();
        }
        return normalized.toAbsolutePath().normalize();
    }

    private JsonObject exportAsZip(Path zipDest,
                                   String pkgFilter,
                                   Predicate<String> classMatcher,
                                   Predicate<String> resourceMatcher,
                                   boolean includeSources,
                                   boolean includeResources,
                                   boolean exportGradle,
                                   boolean overwrite) throws IOException {
        Path stagingRoot = session.sessionDataDir().resolve("export-" + UUID.randomUUID());
        Files.createDirectories(stagingRoot);
        AtomicInteger entryCounter = new AtomicInteger();
        AtomicLong uncompressedBytes = new AtomicLong();
        try {
            Path exportDir = stagingRoot.resolve("content");
            Files.createDirectories(exportDir);
            LiveExportSummary summary = runLiveExport(
                    exportDir,
                    pkgFilter,
                    classMatcher,
                    resourceMatcher,
                    includeSources,
                    includeResources,
                    exportGradle
            );

            AtomicFileInstaller.Result installed = AtomicFileInstaller.install(
                    session.protectedInputPaths(),
                    zipDest,
                    overwrite,
                    tempZip -> {
                        ZipPackStats stats = packDirectoryToZip(exportDir, tempZip);
                        entryCounter.set(stats.entryCount());
                        uncompressedBytes.set(stats.uncompressedBytes());
                    },
                    AtomicFileInstaller::validateNonEmptyFile
            );

            JsonObject structured = new JsonObject();
            structured.addProperty("output_path", installed.path().toString());
            structured.addProperty("output_type", "zip");
            structured.addProperty("matched_classes", summary.matchedClasses());
            structured.addProperty("exported_classes", summary.exportedClasses());
            structured.addProperty("exported_files", entryCounter.get());
            structured.addProperty("size_bytes", installed.sizeBytes());
            structured.addProperty("total_bytes", installed.sizeBytes());
            structured.addProperty("uncompressed_bytes", uncompressedBytes.get());
            structured.addProperty("include_sources", includeSources);
            structured.addProperty("include_resources", includeResources);
            structured.addProperty("export_gradle", exportGradle);
            populateFailureMetadata(structured, summary);

            return McpTool.successResult(
                    String.format(
                            "Exported %d file(s) (%d/%d matched classes) to ZIP %s (%d bytes).",
                            entryCounter.get(),
                            summary.exportedClasses(),
                            summary.matchedClasses(),
                            installed.path(),
                            installed.sizeBytes()
                    ),
                    structured
            );
        } finally {
            deleteRecursively(stagingRoot);
        }
    }

    private JsonObject exportToDirectory(Path dirDest,
                                         String pkgFilter,
                                         Predicate<String> classMatcher,
                                         Predicate<String> resourceMatcher,
                                         boolean includeSources,
                                         boolean includeResources,
                                         boolean exportGradle,
                                         boolean overwrite) throws IOException {
        if (Files.exists(dirDest)) {
            if (!Files.isDirectory(dirDest)) {
                throw new IOException("output_path exists and is not a directory: " + dirDest);
            }
            boolean nonEmpty;
            try (Stream<Path> entries = Files.list(dirDest)) {
                nonEmpty = entries.findAny().isPresent();
            }
            if (nonEmpty) {
                if (!overwrite) {
                    throw new FileAlreadyExistsException(dirDest.toString());
                }
                clearDirectoryContents(dirDest);
            }
        } else {
            Files.createDirectories(dirDest);
        }

        LiveExportSummary summary = runLiveExport(
                dirDest,
                pkgFilter,
                classMatcher,
                resourceMatcher,
                includeSources,
                includeResources,
                exportGradle
        );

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
        structured.addProperty("matched_classes", summary.matchedClasses());
        structured.addProperty("exported_classes", summary.exportedClasses());
        structured.addProperty("exported_files", fileCount);
        structured.addProperty("total_bytes", totalBytes);
        structured.addProperty("include_sources", includeSources);
        structured.addProperty("include_resources", includeResources);
        structured.addProperty("export_gradle", exportGradle);
        populateFailureMetadata(structured, summary);

        return McpTool.successResult(
                String.format(
                        "Exported %d file(s) (%d bytes, %d/%d matched classes) to directory %s.",
                        fileCount,
                        totalBytes,
                        summary.exportedClasses(),
                        summary.matchedClasses(),
                        dirDest
                ),
                structured
        );
    }

    private LiveExportSummary runLiveExport(Path outDir,
                                            String pkgFilter,
                                            Predicate<String> classMatcher,
                                            Predicate<String> resourceMatcher,
                                            boolean includeSources,
                                            boolean includeResources,
                                            boolean exportGradle) throws IOException {
        JadxDecompiler decompiler = session.requireDecompiler();
        RootNode root = decompiler.getRoot();
        BoundedLruCodeCache cache = session.codeCache();

        ExportGradle gradleExport = null;
        File srcOutDir;
        File resOutDir;
        boolean effectiveIncludeResources = includeResources || exportGradle;

        if (exportGradle) {
            gradleExport = new ExportGradle(root, outDir.toFile(), decompiler.getResources());
            OutDirs outDirs = gradleExport.init();
            srcOutDir = outDirs.getSrcOutDir();
            resOutDir = outDirs.getResOutDir();
        } else {
            srcOutDir = outDir.resolve(JadxArgs.DEFAULT_SRC_DIR).toFile();
            resOutDir = outDir.resolve(JadxArgs.DEFAULT_RES_DIR).toFile();
            if (includeSources) {
                Files.createDirectories(srcOutDir.toPath());
            }
            if (effectiveIncludeResources) {
                Files.createDirectories(resOutDir.toPath());
            }
        }

        if (effectiveIncludeResources) {
            exportLiveResources(decompiler, root, resOutDir, resourceMatcher);
        }

        int matchedClassesCount = 0;
        int exportedClassesCount = 0;
        int inlinedOrEmptyCount = 0;
        Set<String> skippedPoison = new LinkedHashSet<>();
        Set<String> skippedPoisonRaw = new LinkedHashSet<>();
        List<String> failedClasses = new ArrayList<>();

        if (includeSources) {
            List<JavaClass> matched = new ArrayList<>();
            for (JavaClass cls : decompiler.getClasses()) {
                ToolCancellation.checkCancelled();
                ClassNode clsNode = cls.getClassNode();
                if (clsNode.isInner() || clsNode.contains(AFlag.DONT_GENERATE)) {
                    continue;
                }
                if (pkgFilter != null && !matchesPackageFilter(cls, pkgFilter)) {
                    continue;
                }
                if (classMatcher != null && !matchesClassFilter(cls, classMatcher)) {
                    continue;
                }
                matched.add(cls);
            }
            matched.sort(Comparator.comparing(JavaClass::getRawName));
            matchedClassesCount = matched.size();

            int processedUncached = 0;
            for (JavaClass cls : matched) {
                ToolCancellation.checkCancelled();
                boolean wasCached = cache != null
                        && (cache.contains(cls.getRawName()) || cache.contains(cls.getFullName()));
                DecompileOutcome outcome = SafeDecompileSupport.decompile(session, cls, "default", true);
                if (!outcome.ok()) {
                    PoisonClassRecord poison = session.getPoisonClass(cls.getRawName());
                    if (outcome.poisoned() || poison != null) {
                        skippedPoison.add(poison != null ? poison.displayClassName() : cls.getFullName());
                        skippedPoisonRaw.add(poison != null ? poison.rawClassName() : cls.getRawName());
                    } else {
                        failedClasses.add(cls.getFullName());
                    }
                    continue;
                }

                try {
                    if (writeClassSourceFile(srcOutDir, cls.getClassNode(), outcome.codeInfo())) {
                        exportedClassesCount++;
                    } else {
                        inlinedOrEmptyCount++;
                    }
                } finally {
                    if (!wasCached) {
                        processedUncached++;
                        SafeDecompileSupport.unloadTransientState(
                                session,
                                cls,
                                processedUncached % 64 == 0,
                                true
                        );
                        if (processedUncached % 128 == 0) {
                            SafeDecompileSupport.releaseProcessedDependenciesUnderPressure(session);
                        }
                    }
                }
            }
        }

        if (gradleExport != null) {
            ToolCancellation.checkCancelled();
            gradleExport.generateGradleFiles();
        }

        return new LiveExportSummary(
                matchedClassesCount,
                exportedClassesCount,
                inlinedOrEmptyCount,
                skippedPoison,
                skippedPoisonRaw,
                failedClasses
        );
    }

    private static boolean writeClassSourceFile(File srcOutDir,
                                                ClassNode clsNode,
                                                ICodeInfo codeInfo) throws IOException {
        if (clsNode.contains(AFlag.DONT_GENERATE) || codeInfo == null || codeInfo == ICodeInfo.EMPTY) {
            return false;
        }
        String codeStr = codeInfo.getCodeStr();
        if (codeStr == null || codeStr.isEmpty()) {
            return false;
        }
        RootNode root = clsNode.root();
        JadxArgs args = root.getArgs();
        IJadxSecurity security = args.getSecurity();
        String relPath = clsNode.getClassInfo().getAliasFullPath() + SaveCode.getFileExtension(root);
        if (!security.isValidEntryName(relPath)) {
            LOG.warn("Skipping export of class {} due to invalid output path: {}", clsNode.getFullName(), relPath);
            return false;
        }
        File prepared = FileUtils.prepareFile(new File(srcOutDir, relPath));
        if (!security.isInSubDirectory(srcOutDir, prepared)) {
            throw new IOException("Refusing to write outside source export directory: " + relPath);
        }
        Files.writeString(
                prepared.toPath(),
                codeStr + System.lineSeparator(),
                StandardCharsets.UTF_8
        );
        return true;
    }

    private void exportLiveResources(JadxDecompiler decompiler,
                                     RootNode root,
                                     File resOutDir,
                                     Predicate<String> resourceMatcher) {
        List<ResourceFile> resources = decompiler.getResources();
        if (resources.isEmpty()) {
            return;
        }
        IJadxSecurity security = decompiler.getArgs().getSecurity();

        // Process the primary AndroidManifest.xml first so JADX initializes the full resource ID table
        // before decoding XML layouts or resources.arsc subfiles.
        boolean manifestHandled = false;
        for (ResourceFile rf : resources) {
            ToolCancellation.checkCancelled();
            if (rf.getType() == ResourceType.MANIFEST) {
                if (resourceMatcher == null) {
                    new ResourcesSaver(decompiler, resOutDir, rf).run();
                } else if (matchesSimpleResource(rf, resourceMatcher)) {
                    new ResourcesSaver(decompiler, resOutDir, rf).run();
                } else {
                    try {
                        rf.loadContent();
                    } catch (StackOverflowError | Exception ignored) {
                        // Best-effort resource table warm-up from manifest.
                    }
                }
                manifestHandled = true;
                break;
            }
        }

        Set<String> inputFileNames = new HashSet<>();
        for (File inputFile : decompiler.getArgs().getInputFiles()) {
            inputFileNames.add(inputFile.getAbsolutePath());
        }
        for (Path binaryPath : session.loadedBinaryPaths()) {
            inputFileNames.add(binaryPath.toAbsolutePath().toString());
        }
        Set<String> codeSources = collectCodeSources(root);

        for (ResourceFile rf : resources) {
            ToolCancellation.checkCancelled();
            ResourceType resType = rf.getType();
            if (manifestHandled && resType == ResourceType.MANIFEST) {
                continue;
            }
            String resOriginalName = rf.getOriginalName();
            if (resType != ResourceType.ARSC && inputFileNames.contains(resOriginalName)) {
                continue;
            }
            if (codeSources.contains(resOriginalName)) {
                continue;
            }
            if (resourceMatcher == null) {
                new ResourcesSaver(decompiler, resOutDir, rf).run();
                continue;
            }
            if (resType == ResourceType.ARSC) {
                try {
                    saveFilteredResContainer(rf.loadContent(), resOutDir, security, resourceMatcher);
                } catch (StackOverflowError | Exception ex) {
                    LOG.warn("Failed to save filtered ARSC resource {}: {}", resOriginalName, ex.getMessage());
                }
            } else if (matchesSimpleResource(rf, resourceMatcher)) {
                new ResourcesSaver(decompiler, resOutDir, rf).run();
            }
        }
    }

    private static boolean matchesSimpleResource(ResourceFile rf, Predicate<String> matcher) {
        String deobf = ResourceSupport.normalizePath(rf.getDeobfName());
        String orig = ResourceSupport.normalizePath(rf.getOriginalName());
        return matcher.test(deobf) || matcher.test(orig);
    }

    private static void saveFilteredResContainer(ResContainer rc,
                                                 File resOutDir,
                                                 IJadxSecurity security,
                                                 Predicate<String> matcher) {
        if (rc == null) {
            return;
        }
        if (rc.getDataType() == ResContainer.DataType.RES_TABLE) {
            if (matcher.test("res/values/public.xml")) {
                File pubFile = new File(resOutDir, "res/values/public.xml");
                if (security.isInSubDirectory(resOutDir, pubFile) && rc.getText() != null) {
                    SaveCode.save(rc.getText(), pubFile);
                }
            }
            List<ResContainer> subs = rc.getSubFiles();
            if (subs != null) {
                for (ResContainer sub : subs) {
                    ToolCancellation.checkCancelled();
                    saveFilteredResContainer(sub, resOutDir, security, matcher);
                }
            }
            return;
        }

        String relName = ResourceSupport.normalizePath(
                rc.getFileName() != null ? rc.getFileName() : rc.getName()
        );
        if (matcher.test(relName)) {
            File outFile = new File(resOutDir, rc.getFileName());
            if (!security.isInSubDirectory(resOutDir, outFile)) {
                LOG.warn("Skipping invalid resource output path: {}", outFile.getPath());
                return;
            }
            saveResContainerLeaf(rc, outFile);
        }
        List<ResContainer> subs = rc.getSubFiles();
        if (subs != null && !subs.isEmpty()) {
            for (ResContainer sub : subs) {
                ToolCancellation.checkCancelled();
                saveFilteredResContainer(sub, resOutDir, security, matcher);
            }
        }
    }

    private static void saveResContainerLeaf(ResContainer rc, File outFile) {
        switch (rc.getDataType()) {
            case TEXT, RES_TABLE -> {
                if (rc.getText() != null) {
                    SaveCode.save(rc.getText(), outFile);
                }
            }
            case DECODED_DATA -> {
                byte[] data = rc.getDecodedData();
                if (data != null) {
                    FileUtils.makeDirsForFile(outFile);
                    try {
                        Files.write(outFile.toPath(), data);
                    } catch (IOException ex) {
                        LOG.warn("Failed to write decoded resource '{}': {}", rc.getName(), ex.getMessage());
                    }
                }
            }
            case RES_LINK -> {
                ResourceFile linked = rc.getResLink();
                if (linked != null) {
                    FileUtils.makeDirsForFile(outFile);
                    try {
                        ResourcesLoader.decodeStream(linked, (size, is) -> {
                            Path target = outFile.toPath();
                            try {
                                Files.copy(is, target, StandardCopyOption.REPLACE_EXISTING);
                            } catch (IOException copyErr) {
                                Files.deleteIfExists(target);
                                throw copyErr;
                            }
                            return null;
                        });
                    } catch (Exception ex) {
                        LOG.warn("Failed to stream resource '{}': {}", rc.getName(), ex.getMessage());
                    }
                }
            }
            default -> {
                // Unknown ResContainer leaf data type; nothing to write.
            }
        }
    }

    private static Set<String> collectCodeSources(RootNode root) {
        Set<String> set = new HashSet<>();
        for (ClassNode cls : root.getClasses(true)) {
            if (cls.getClsData() == null) {
                continue;
            }
            String inputFileName = cls.getInputFileName();
            if (inputFileName == null || inputFileName.isEmpty()) {
                continue;
            }
            set.add(inputFileName);
            if (inputFileName.endsWith(".class")) {
                int endIdx = inputFileName.lastIndexOf(':');
                if (endIdx != -1) {
                    int startIdx = inputFileName.lastIndexOf(':', endIdx - 1) + 1;
                    set.add(inputFileName.substring(startIdx, endIdx));
                    set.add(inputFileName.substring(endIdx + 1));
                }
            }
        }
        return set;
    }

    private static String normalizePackageFilter(String rawPkgFilter) {
        if (rawPkgFilter == null) {
            return null;
        }
        String s = NodeLookupSupport.unescapeUnicode(rawPkgFilter).trim().replace('/', '.');
        while (s.endsWith(".*")) {
            s = s.substring(0, s.length() - 2);
        }
        while (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        while (s.startsWith(".")) {
            s = s.substring(1);
        }
        return s.isEmpty() ? null : s;
    }

    private static String normalizeClassFilter(String rawClassFilter) {
        if (rawClassFilter == null) {
            return null;
        }
        String s = NodeLookupSupport.unescapeUnicode(rawClassFilter).trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.length() > 2 && s.startsWith("L") && s.endsWith(";")
                && (s.indexOf('/') >= 0 || s.indexOf('.') < 0)) {
            s = s.substring(1, s.length() - 1);
        }
        return s.replace('/', '.');
    }

    private static boolean matchesPackageFilter(JavaClass cls, String pkgPrefix) {
        ClassNode node = cls.getClassNode();
        if (ListClassesTool.matchesNodePackagePrefix(node, pkgPrefix)) {
            return true;
        }
        if (prefixOrExactDotMatch(cls.getFullName(), pkgPrefix)) {
            return true;
        }
        if (prefixOrExactDotMatch(cls.getRawName(), pkgPrefix)) {
            return true;
        }
        ClassInfo ci = node.getClassInfo();
        if (prefixOrExactDotMatch(ci.getFullName(), pkgPrefix)
                || prefixOrExactDotMatch(ci.getAliasFullName(), pkgPrefix)) {
            return true;
        }
        if ("defpackage".equals(pkgPrefix)) {
            return node.getPackage().isEmpty() || ci.getPackage().isEmpty();
        }
        return false;
    }

    private static boolean prefixOrExactDotMatch(String candidate, String prefix) {
        if (candidate == null || candidate.isEmpty()) {
            return false;
        }
        return candidate.equals(prefix) || candidate.startsWith(prefix + ".");
    }

    private static boolean matchesClassFilter(JavaClass topCls, Predicate<String> matcher) {
        Set<ClassNode> visited = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        return matchesClassNodeRecursive(topCls.getClassNode(), matcher, visited);
    }

    private static boolean matchesClassNodeRecursive(ClassNode node,
                                                     Predicate<String> matcher,
                                                     Set<ClassNode> visited) {
        if (node == null || !visited.add(node)) {
            return false;
        }
        ClassInfo ci = node.getClassInfo();
        if (matcher.test(ci.getAliasFullName())
                || matcher.test(ci.makeAliasRawFullName())
                || matcher.test(ci.getFullName())
                || matcher.test(ci.makeRawFullName())
                || matcher.test(node.getRawName())
                || matcher.test(node.getAlias())
                || matcher.test(node.getShortName())) {
            return true;
        }
        for (ClassNode inner : node.getInnerClasses()) {
            if (matchesClassNodeRecursive(inner, matcher, visited)) {
                return true;
            }
        }
        for (ClassNode inlined : node.getInlinedClasses()) {
            if (matchesClassNodeRecursive(inlined, matcher, visited)) {
                return true;
            }
        }
        return false;
    }

    private static void populateFailureMetadata(JsonObject structured, LiveExportSummary summary) {
        structured.addProperty("inlined_or_empty_classes", summary.inlinedOrEmptyClasses());
        JsonArray poisonArr = new JsonArray();
        for (String cls : summary.skippedPoisonClasses()) {
            poisonArr.add(cls);
        }
        structured.add("skipped_poison_classes", poisonArr);
        JsonArray poisonRawArr = new JsonArray();
        for (String rawCls : summary.skippedPoisonRawClasses()) {
            poisonRawArr.add(rawCls);
        }
        structured.add("skipped_poison_raw_classes", poisonRawArr);
        structured.addProperty("skipped_poison_count", summary.skippedPoisonClasses().size());
        structured.addProperty("failed_classes_count", summary.failedClasses().size());
        if (!summary.failedClasses().isEmpty()) {
            JsonArray failedArr = new JsonArray();
            int limit = Math.min(50, summary.failedClasses().size());
            for (int i = 0; i < limit; i++) {
                failedArr.add(summary.failedClasses().get(i));
            }
            structured.add("failed_classes", failedArr);
        }
    }

    private static ZipPackStats packDirectoryToZip(Path sourceDir, Path zipFile) throws IOException {
        AtomicInteger count = new AtomicInteger();
        AtomicLong uncompressed = new AtomicLong();
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipFile), StandardCharsets.UTF_8)) {
            Files.walkFileTree(sourceDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    ToolCancellation.checkCancelled();
                    String rel = sourceDir.relativize(file).toString().replace('\\', '/');
                    ZipEntry entry = new ZipEntry(rel);
                    entry.setTime(0L);
                    zos.putNextEntry(entry);
                    long copied = Files.copy(file, zos);
                    zos.closeEntry();
                    count.incrementAndGet();
                    uncompressed.addAndGet(copied);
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
        return new ZipPackStats(count.get(), uncompressed.get());
    }

    private static void clearDirectoryContents(Path rootDir) throws IOException {
        List<Path> children;
        try (Stream<Path> entries = Files.list(rootDir)) {
            children = entries.toList();
        }
        for (Path child : children) {
            deleteRecursivelyStrict(child);
        }
    }

    private static void deleteRecursivelyStrict(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(root)) {
            paths = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path path : paths) {
            Files.deleteIfExists(path);
        }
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

    private record LiveExportSummary(
            int matchedClasses,
            int exportedClasses,
            int inlinedOrEmptyClasses,
            Set<String> skippedPoisonClasses,
            Set<String> skippedPoisonRawClasses,
            List<String> failedClasses
    ) {}

    private record ZipPackStats(
            int entryCount,
            long uncompressedBytes
    ) {}
}
