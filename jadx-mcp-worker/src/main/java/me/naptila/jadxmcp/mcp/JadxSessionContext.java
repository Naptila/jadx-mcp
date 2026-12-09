package me.naptila.jadxmcp.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jadx.api.DecompilationMode;
import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.JavaNode;
import jadx.api.data.ICodeComment;
import jadx.api.data.ICodeRename;
import jadx.api.data.IJavaCodeRef;
import jadx.api.data.IJavaNodeRef;
import jadx.api.data.impl.JadxCodeData;
import jadx.core.dex.attributes.AType;
import jadx.core.dex.info.ConstStorage;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.IFieldInfoRef;
import jadx.core.dex.visitors.IDexTreeVisitor;
import jadx.gui.settings.data.ProjectData;
import me.naptila.jadxmcp.mcp.internal.AtomicFileInstaller;
import me.naptila.jadxmcp.mcp.internal.BoundedLruCodeCache;
import me.naptila.jadxmcp.mcp.internal.DexChecksumValidator;
import me.naptila.jadxmcp.mcp.internal.HeadlessJadxFilesGetter;
import me.naptila.jadxmcp.mcp.internal.JadxProjectIo;
import me.naptila.jadxmcp.mcp.internal.WorkspaceBaseline;
import me.naptila.jadxmcp.mcp.util.Hashing;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Owns the loaded {@link JadxDecompiler}, {@link JadxCodeData}, and {@code .jadx} project state for one Worker.
 */
public final class JadxSessionContext implements AutoCloseable {
    public static final String DEX_VERIFY_CHECKSUM_OPT = "dex-input.verify-checksum";
    public static final String STAGED_RECIPES_OPT = "jadx-mcp.staged-inputs";
    private static final Gson COMPACT_GSON = new Gson();

    private final AtomicBoolean open = new AtomicBoolean();
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final Map<String, PoisonClassRecord> poisonClasses = new ConcurrentHashMap<>();
    private final Map<String, List<IDexTreeVisitor>> cachedMethodCfgPasses = new ConcurrentHashMap<>();
    private final Object resourceIndexLock = new Object();
    private final Object provenanceCacheLock = new Object();
    private final Map<Object, Integer> dexReaderContainerCache = new IdentityHashMap<>();

    private volatile Path sessionInputPath;
    private volatile Path sessionDataDir;
    private volatile List<Path> loadedBinaryPaths = List.of();
    private volatile boolean openedFromJadxProject;
    private volatile OpenOptions openOptions = OpenOptions.defaults();
    private volatile ProjectData projectData;
    private volatile JadxCodeData codeData = new JadxCodeData();
    private volatile BoundedLruCodeCache codeCache;
    private volatile JadxArgs jadxArgs;
    private volatile JadxDecompiler decompiler;
    private volatile Object cachedResourceIndex;
    private volatile ConstStorageSnapshot constStorageSnapshot;
    private volatile WorkspaceBaseline workspaceBaseline;
    private volatile String mergedStagedRecipesJson;

    public void load(Path inputPath, Path dataDir, OpenOptions options) throws IOException {
        Objects.requireNonNull(inputPath, "inputPath");
        Objects.requireNonNull(dataDir, "dataDir");
        Objects.requireNonNull(options, "options");

        Path realInput = inputPath.toRealPath();
        Files.createDirectories(dataDir);

        boolean isProject = realInput.getFileName().toString()
                .toLowerCase(Locale.ROOT)
                .endsWith(".jadx");
        List<Path> resolvedExtras = new ArrayList<>();
        if (options.extraInputs() != null) {
            for (Path extra : options.extraInputs()) {
                if (extra != null) {
                    resolvedExtras.add(extra.toRealPath());
                }
            }
        }

        ProjectData loadedProject;
        List<Path> targetFiles;
        JadxCodeData initialCodeData;
        boolean augmentedProject = false;

        if (isProject) {
            loadedProject = JadxProjectIo.load(realInput);
            LinkedHashSet<Path> mergedFiles = new LinkedHashSet<>(loadedProject.getFiles());
            for (Path extra : resolvedExtras) {
                if (mergedFiles.add(extra)) {
                    augmentedProject = true;
                }
            }
            targetFiles = List.copyOf(mergedFiles);
            loadedProject.setFiles(new ArrayList<>(targetFiles));
            initialCodeData = loadedProject.getCodeData() != null
                    ? loadedProject.getCodeData()
                    : new JadxCodeData();
        } else {
            loadedProject = new ProjectData();
            loadedProject.setProjectVersion(2);
            LinkedHashSet<Path> mergedFiles = new LinkedHashSet<>();
            mergedFiles.add(realInput);
            mergedFiles.addAll(resolvedExtras);
            targetFiles = List.copyOf(mergedFiles);
            loadedProject.setFiles(new ArrayList<>(targetFiles));
            initialCodeData = new JadxCodeData();
            initialCodeData.setRenames(new ArrayList<>());
            initialCodeData.setComments(new ArrayList<>());
            loadedProject.setCodeData(initialCodeData);
        }

        for (Path binaryPath : targetFiles) {
            validateNotUnrepairedDexDump(binaryPath);
            if (options.verifyDexChecksum()) {
                DexChecksumValidator.validateStrict(binaryPath);
            }
        }

        if (initialCodeData.getRenames() == null) {
            initialCodeData.setRenames(new ArrayList<>());
        } else {
            initialCodeData.setRenames(new ArrayList<>(initialCodeData.getRenames()));
        }
        if (initialCodeData.getComments() == null) {
            initialCodeData.setComments(new ArrayList<>());
        } else {
            initialCodeData.setComments(new ArrayList<>(initialCodeData.getComments()));
        }

        BoundedLruCodeCache lruCache = new BoundedLruCodeCache();
        JadxArgs args = new JadxArgs();
        List<File> inputFiles = targetFiles.stream().map(Path::toFile).toList();
        args.setInputFiles(inputFiles);
        args.setFilesGetter(new HeadlessJadxFilesGetter(dataDir));
        args.setCodeCache(lruCache);
        args.setThreadsCount(options.threadsCount());
        args.setDeobfuscationOn(options.deobfuscate());
        args.setDeobfuscationMinLength(options.deobfMinLen());
        args.setDeobfuscationMaxLength(options.deobfMaxLen());
        args.setDecompilationMode(options.decompilationMode());
        args.setShowInconsistentCode(options.showInconsistentCode());
        // Always load with replaceConsts=true first so ConstStorage has replaceEnabled=true and collects all
        // static final constants & resource names; if workspace replace_consts=false, clear live ConstStorage
        // after snapshotting so per-call replace_consts=true/false overrides can toggle cleanly in O(1).
        args.setReplaceConsts(true);
        args.setInlineMethods(options.inlineMethods());
        args.setInlineAnonymousClasses(options.inlineAnonymous());
        args.setOutDir(dataDir.resolve("out").toFile());
        args.setCodeData(initialCodeData);

        Map<String, String> pluginOptions = new HashMap<>();
        if (loadedProject.getPluginOptions() != null) {
            pluginOptions.putAll(loadedProject.getPluginOptions());
        }
        pluginOptions.put(DEX_VERIFY_CHECKSUM_OPT, options.verifyDexChecksum() ? "yes" : "no");
        String combinedRecipes = mergeRecipesJson(
                pluginOptions.get(STAGED_RECIPES_OPT),
                options.stagedRecipesJson()
        );
        if (combinedRecipes != null) {
            pluginOptions.put(STAGED_RECIPES_OPT, combinedRecipes);
        }
        if (loadedProject.getPluginOptions() != null) {
            loadedProject.getPluginOptions().clear();
            loadedProject.getPluginOptions().putAll(pluginOptions);
        }
        args.setPluginOptions(pluginOptions);

        List<ICodeRename> savedInitialRenames = new ArrayList<>(initialCodeData.getRenames());
        if (!savedInitialRenames.isEmpty()) {
            initialCodeData.setRenames(new ArrayList<>());
        }

        JadxDecompiler instance = new JadxDecompiler(args);
        WorkspaceBaseline baseline;
        try {
            instance.load();
            baseline = WorkspaceBaseline.capture(instance.getRoot());
            if (!savedInitialRenames.isEmpty()) {
                initialCodeData.setRenames(savedInitialRenames);
                args.setCodeData(initialCodeData);
                instance.reloadCodeData();
            }
        } catch (RuntimeException ex) {
            try {
                instance.close();
            } catch (Exception ignored) {
                // Ignore secondary close error on failed load.
            }
            throw ex;
        }

        ConstStorageSnapshot snapshot = ConstStorageSnapshot.capture(instance.getRoot().getConstValues());
        if (!options.replaceConsts()) {
            snapshot.apply(instance.getRoot().getConstValues(), args, false);
        }

        this.sessionInputPath = realInput;
        this.sessionDataDir = dataDir;
        this.loadedBinaryPaths = targetFiles;
        this.openedFromJadxProject = isProject;
        this.openOptions = options;
        this.projectData = loadedProject;
        this.codeData = initialCodeData;
        this.codeCache = lruCache;
        this.jadxArgs = args;
        this.decompiler = instance;
        this.constStorageSnapshot = snapshot;
        this.workspaceBaseline = baseline;
        this.mergedStagedRecipesJson = combinedRecipes;
        this.poisonClasses.clear();
        this.cachedMethodCfgPasses.clear();
        synchronized (provenanceCacheLock) {
            this.dexReaderContainerCache.clear();
        }
        this.cachedResourceIndex = null;
        this.dirty.set(isProject && augmentedProject);
        this.open.set(true);
    }

    public boolean isOpen() {
        return open.get() && decompiler != null;
    }

    public JadxDecompiler requireDecompiler() {
        JadxDecompiler current = decompiler;
        if (!open.get() || current == null) {
            throw new IllegalStateException("JADX workspace is not open");
        }
        return current;
    }

    public JadxArgs requireArgs() {
        JadxArgs current = jadxArgs;
        if (!open.get() || current == null) {
            throw new IllegalStateException("JADX workspace is not open");
        }
        return current;
    }

    public JadxCodeData codeData() {
        return codeData;
    }

    public BoundedLruCodeCache codeCache() {
        return codeCache;
    }

    public Path sessionInputPath() {
        return sessionInputPath;
    }

    public Path sessionDataDir() {
        return sessionDataDir;
    }

    public List<Path> loadedBinaryPaths() {
        return loadedBinaryPaths;
    }

    public boolean openedFromJadxProject() {
        return openedFromJadxProject;
    }

    public OpenOptions openOptions() {
        return openOptions;
    }

    public String stagedRecipesJson() {
        return mergedStagedRecipesJson;
    }

    public boolean isDirty() {
        return dirty.get();
    }

    public void markDirty() {
        dirty.set(true);
    }

    public void recordPoisonClass(PoisonClassRecord record) {
        if (record != null && record.rawClassName() != null) {
            poisonClasses.put(record.rawClassName(), record);
        }
    }

    public PoisonClassRecord getPoisonClass(String rawClassName) {
        return rawClassName != null ? poisonClasses.get(rawClassName) : null;
    }

    public Map<String, PoisonClassRecord> poisonClasses() {
        return Map.copyOf(poisonClasses);
    }

    @SuppressWarnings("unchecked")
    public <T> T getOrBuildResourceIndex(Supplier<T> builder) {
        Object existing = cachedResourceIndex;
        if (existing != null) {
            return (T) existing;
        }
        synchronized (resourceIndexLock) {
            existing = cachedResourceIndex;
            if (existing != null) {
                return (T) existing;
            }
            T built = Objects.requireNonNull(builder.get(), "resourceIndex");
            cachedResourceIndex = built;
            return built;
        }
    }

    public List<IDexTreeVisitor> getOrInitMethodCfgPasses(String modeKey,
                                                          Supplier<List<IDexTreeVisitor>> factory) {
        return cachedMethodCfgPasses.computeIfAbsent(modeKey, ignored -> List.copyOf(factory.get()));
    }

    public int resolveCachedContainerIndex(Object dexReader, IntSupplier resolver) {
        if (dexReader == null) {
            return -1;
        }
        synchronized (provenanceCacheLock) {
            Integer existing = dexReaderContainerCache.get(dexReader);
            if (existing != null) {
                return existing;
            }
        }
        int computed = resolver.getAsInt();
        synchronized (provenanceCacheLock) {
            Integer existing = dexReaderContainerCache.get(dexReader);
            if (existing != null) {
                return existing;
            }
            dexReaderContainerCache.put(dexReader, computed);
            return computed;
        }
    }

    public void restorePreDecompileStateForCluster(ClassNode topClass) {
        restorePreDecompileStateForCluster(topClass, false);
    }

    public void restorePreDecompileStateForCluster(ClassNode topClass, boolean includeDependencies) {
        WorkspaceBaseline baseline = workspaceBaseline;
        if (baseline != null && topClass != null) {
            baseline.prepareTopClassForRedecompile(topClass, includeDependencies);
        }
    }

    public void restorePreDecompileStateForClass(ClassNode cls) {
        WorkspaceBaseline baseline = workspaceBaseline;
        if (baseline != null && cls != null) {
            baseline.restoreClassPreDecompileState(cls);
        }
    }

    public void restorePostCodegenStateForTopClass(ClassNode topClass) {
        WorkspaceBaseline baseline = workspaceBaseline;
        if (baseline != null && topClass != null) {
            baseline.restorePostCodegenBaselineForTopClass(topClass);
        }
    }

    public Map<Integer, String> androidResourceNames() {
        ConstStorageSnapshot snap = constStorageSnapshot;
        if (snap != null) {
            return snap.resourcesNames();
        }
        JadxDecompiler current = requireDecompiler();
        Map<Integer, String> map = current.getRoot().getConstValues().getResourcesNames();
        return map != null ? map : Map.of();
    }

    public void applyReplaceConstsState(boolean enabled) {
        JadxDecompiler current = requireDecompiler();
        JadxArgs args = requireArgs();
        ConstStorageSnapshot snap = constStorageSnapshot;
        if (snap != null) {
            snap.apply(current.getRoot().getConstValues(), args, enabled);
        } else {
            args.setReplaceConsts(enabled);
        }
    }

    public Set<Path> protectedInputPaths() {
        Set<Path> paths = new LinkedHashSet<>();
        if (sessionInputPath != null) {
            paths.add(sessionInputPath);
        }
        paths.addAll(loadedBinaryPaths);
        return paths;
    }

    /**
     * Atomically applies a batch of rename upserts and removals, runs an optional pre-reload alias reset action,
     * reloads JADX code-data once, and evicts affected {@code ICodeCache} entries without {@code deepUnload()}.
     */
    public int applyRenameBatch(Collection<ICodeRename> upserts,
                                Collection<IJavaNodeRef> removals,
                                Runnable preReloadResetAction,
                                Collection<JavaClass> affectedClasses) {
        Set<RenameKey> removalKeys = new LinkedHashSet<>();
        if (removals != null) {
            for (IJavaNodeRef ref : removals) {
                if (ref != null) {
                    removalKeys.add(RenameKey.of(ref, null));
                }
            }
        }

        Map<RenameKey, ICodeRename> merged = new LinkedHashMap<>();
        for (ICodeRename existing : codeData.getRenames()) {
            RenameKey key = RenameKey.of(existing.getNodeRef(), existing.getCodeRef());
            if (!removalKeys.contains(key)) {
                merged.put(key, existing);
            }
        }

        int changes = removalKeys.isEmpty() ? 0 : (codeData.getRenames().size() - merged.size());
        if (upserts != null) {
            for (ICodeRename item : upserts) {
                if (item == null) {
                    continue;
                }
                RenameKey key = RenameKey.of(item.getNodeRef(), item.getCodeRef());
                if (item.getNewName() == null || item.getNewName().isBlank()) {
                    if (merged.remove(key) != null) {
                        changes++;
                    }
                } else {
                    ICodeRename previous = merged.put(key, item);
                    if (previous == null || !item.getNewName().equals(previous.getNewName())) {
                        changes++;
                    }
                }
            }
        }

        codeData.setRenames(new ArrayList<>(merged.values()));
        if (preReloadResetAction != null) {
            preReloadResetAction.run();
        }
        reloadCodeDataAndEvict(affectedClasses, true);
        dirty.set(true);
        return changes;
    }

    /**
     * Upserts or removes a node rename, refreshes JADX code data, and evicts affected code caches.
     */
    public void upsertRename(ICodeRename rename, Collection<JavaClass> affectedClasses) {
        Objects.requireNonNull(rename, "rename");
        if (rename.getNewName() == null || rename.getNewName().isBlank()) {
            applyRenameBatch(List.of(), List.of(rename.getNodeRef()), null, affectedClasses);
        } else {
            applyRenameBatch(List.of(rename), List.of(), null, affectedClasses);
        }
    }

    /**
     * Replaces or merges multiple renames in one batch and refreshes JADX code data once.
     */
    public int mergeRenames(Collection<ICodeRename> incoming) {
        return mergeRenames(incoming, List.of());
    }

    public int mergeRenames(Collection<ICodeRename> incoming, Collection<IJavaNodeRef> staleRemovals) {
        Set<RenameKey> removalKeys = new LinkedHashSet<>();
        if (staleRemovals != null) {
            for (IJavaNodeRef ref : staleRemovals) {
                if (ref != null) {
                    removalKeys.add(RenameKey.of(ref, null));
                }
            }
        }
        Map<RenameKey, ICodeRename> merged = new LinkedHashMap<>();
        int removed = 0;
        for (ICodeRename existing : codeData.getRenames()) {
            RenameKey key = RenameKey.of(existing.getNodeRef(), existing.getCodeRef());
            if (removalKeys.contains(key)) {
                removed++;
            } else {
                merged.put(key, existing);
            }
        }
        int applied = 0;
        for (ICodeRename item : incoming) {
            if (item.getNewName() == null || item.getNewName().isBlank()) {
                continue;
            }
            RenameKey key = RenameKey.of(item.getNodeRef(), item.getCodeRef());
            ICodeRename previous = merged.put(key, item);
            if (previous == null || !item.getNewName().equals(previous.getNewName())) {
                applied++;
            }
        }
        if (applied > 0 || removed > 0) {
            codeData.setRenames(new ArrayList<>(merged.values()));
            reloadCodeDataAndEvict(null, true);
            dirty.set(true);
        }
        return applied;
    }

    /**
     * Upserts or deletes (when comment text is empty/blank) a code comment and evicts target class cache.
     */
    public boolean upsertOrDeleteComment(ICodeComment comment,
                                         boolean delete,
                                         JavaClass affectedTopClass) {
        Objects.requireNonNull(comment, "comment");
        List<ICodeComment> updated = new ArrayList<>();
        RenameKey targetKey = RenameKey.of(comment.getNodeRef(), comment.getCodeRef());
        boolean removedExisting = false;
        for (ICodeComment existing : codeData.getComments()) {
            if (RenameKey.of(existing.getNodeRef(), existing.getCodeRef()).equals(targetKey)) {
                removedExisting = true;
            } else {
                updated.add(existing);
            }
        }
        if (delete) {
            if (!removedExisting) {
                return false;
            }
            codeData.setComments(updated);
            reloadCodeDataAndEvict(affectedTopClass != null ? List.of(affectedTopClass) : null, false);
            dirty.set(true);
            return true;
        }

        updated.add(comment);
        codeData.setComments(updated);
        reloadCodeDataAndEvict(affectedTopClass != null ? List.of(affectedTopClass) : null, false);
        dirty.set(true);
        return true;
    }

    public void reloadCodeDataAndEvict(Collection<JavaClass> directClasses) {
        reloadCodeDataAndEvict(directClasses, true);
    }

    public void reloadCodeDataAndEvict(Collection<JavaClass> directClasses, boolean resetRenameBaseline) {
        JadxDecompiler current = requireDecompiler();
        WorkspaceBaseline baseline = workspaceBaseline;

        Set<JavaClass> topTargets = null;
        Set<String> preReloadNames = new LinkedHashSet<>();
        if (directClasses != null && !directClasses.isEmpty()) {
            topTargets = new LinkedHashSet<>();
            for (JavaClass cls : directClasses) {
                if (cls == null) {
                    continue;
                }
                JavaClass top = cls.getTopParentClass();
                if (top != null && topTargets.add(top)) {
                    preReloadNames.add(top.getFullName());
                    preReloadNames.add(top.getRawName());
                }
                for (JavaNode useNode : cls.getUseIn()) {
                    JavaClass useTop = useNode.getTopParentClass();
                    if (useTop != null && topTargets.add(useTop)) {
                        preReloadNames.add(useTop.getFullName());
                        preReloadNames.add(useTop.getRawName());
                    }
                }
            }
        }

        if (resetRenameBaseline && baseline != null) {
            baseline.resetAliasesBeforeRenameReload(current.getRoot());
        }
        jadxArgs.setCodeData(codeData);
        current.reloadCodeData();

        if (topTargets == null) {
            if (codeCache != null) {
                codeCache.clear();
            }
            for (JavaClass topClass : current.getClasses()) {
                evictTopClassCacheOnly(topClass, baseline, false);
            }
            if (baseline != null) {
                baseline.restoreAllLoadedClassesToBaseline(current.getRoot());
            }
            return;
        }

        if (codeCache != null) {
            for (String oldKey : preReloadNames) {
                codeCache.remove(oldKey);
            }
        }
        if (baseline != null) {
            baseline.restoreAllLoadedClassesToBaseline(current.getRoot());
        }
        for (JavaClass topClass : topTargets) {
            evictTopClassCacheOnly(topClass, baseline, true);
        }
    }

    /**
     * Evicts cached {@code ICodeInfo} without calling {@code JavaClass.unload()} / {@code ClassNode.deepUnload()},
     * preserving {@link AType#METHOD_OVERRIDE} while restoring pre-decompile flags and {@link AType#RENAME_REASON}.
     */
    private void evictTopClassCacheOnly(JavaClass topClass,
                                        WorkspaceBaseline baseline,
                                        boolean includeDependencies) {
        if (topClass == null) {
            return;
        }
        try {
            ClassNode topNode = topClass.getClassNode();
            topNode.unloadFromCache();
            if (codeCache != null) {
                codeCache.remove(topClass.getFullName());
                codeCache.remove(topClass.getRawName());
            }
            if (baseline != null) {
                baseline.prepareTopClassForRedecompile(topNode, includeDependencies);
            }
        } catch (RuntimeException ignored) {
            // Best-effort cache eviction.
        }
    }

    public JsonObject saveProject(Path destination, boolean overwrite) throws IOException {
        return saveProject(destination, overwrite, true);
    }

    public JsonObject saveProject(Path destination, boolean overwrite, boolean clearDirty) throws IOException {
        requireDecompiler();
        Path normalizedDest = destination.toAbsolutePath().normalize();
        if (!normalizedDest.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jadx")) {
            throw new IllegalArgumentException("Project destination path must end with .jadx");
        }
        Path destParent = normalizedDest.getParent();
        if (destParent == null) {
            throw new IOException("destination must have a parent directory");
        }
        Path realDestParent = destParent.toRealPath();

        ProjectData snapshot = projectData != null ? projectData : new ProjectData();
        snapshot.setProjectVersion(Math.max(2, snapshot.getProjectVersion()));
        snapshot.setFiles(new ArrayList<>(loadedBinaryPaths));
        snapshot.setCodeData(codeData);
        if (snapshot.getPluginOptions() != null) {
            snapshot.getPluginOptions().put(
                    DEX_VERIFY_CHECKSUM_OPT,
                    openOptions.verifyDexChecksum() ? "yes" : "no"
            );
            if (mergedStagedRecipesJson != null && !mergedStagedRecipesJson.isBlank()) {
                snapshot.getPluginOptions().put(STAGED_RECIPES_OPT, mergedStagedRecipesJson);
            }
        }

        AtomicFileInstaller.Result installed = AtomicFileInstaller.install(
                protectedInputPaths(),
                normalizedDest,
                overwrite,
                tempPath -> JadxProjectIo.write(tempPath, realDestParent, snapshot),
                JadxProjectIo::validateProjectJson
        );

        String digest = Hashing.sha256(Files.readAllBytes(installed.path()));
        if (clearDirty) {
            dirty.set(false);
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("path", installed.path().toString());
        result.addProperty("size_bytes", installed.sizeBytes());
        result.addProperty("format", "jadx");
        result.addProperty("sha256", digest);
        result.addProperty("rename_count", codeData.getRenames().size());
        result.addProperty("comment_count", codeData.getComments().size());
        return result;
    }

    @Override
    public void close() {
        open.set(false);
        cachedResourceIndex = null;
        constStorageSnapshot = null;
        workspaceBaseline = null;
        mergedStagedRecipesJson = null;
        cachedMethodCfgPasses.clear();
        synchronized (provenanceCacheLock) {
            dexReaderContainerCache.clear();
        }
        JadxDecompiler current = decompiler;
        decompiler = null;
        if (current != null) {
            try {
                current.close();
            } catch (Exception ignored) {
                // Ignore close failures during Worker exit.
            }
        }
    }

    private record RenameKey(
            IJavaNodeRef.RefType refType,
            String declClass,
            String shortId,
            String codeRefType,
            int codeRefIndex
    ) {
        static RenameKey of(IJavaNodeRef nodeRef, IJavaCodeRef codeRef) {
            return new RenameKey(
                    nodeRef.getType(),
                    nodeRef.getDeclaringClass(),
                    nodeRef.getShortId(),
                    codeRef != null && codeRef.getAttachType() != null
                            ? codeRef.getAttachType().name()
                            : "",
                    codeRef != null ? codeRef.getIndex() : -1
            );
        }
    }

    public record PoisonClassRecord(
            String rawClassName,
            String displayClassName,
            String failureKind,
            String reason,
            String stackHint,
            long recordedAtMillis
    ) {}

    private static void validateNotUnrepairedDexDump(Path file) throws IOException {
        byte[] header = new byte[44];
        int totalRead = 0;
        try (InputStream in = Files.newInputStream(file)) {
            while (totalRead < header.length) {
                int r = in.read(header, totalRead, header.length - totalRead);
                if (r < 0) {
                    break;
                }
                totalRead += r;
            }
        }
        if (totalRead < 44) {
            return;
        }
        boolean validDexMagic = (header[0] == 'd' && header[1] == 'e'
                && (header[2] == 'x' || header[2] == 'y') && header[3] == '\n');
        if (validDexMagic) {
            return;
        }
        boolean leEndian = (header[0x28] == 0x78 && header[0x29] == 0x56
                && header[0x2A] == 0x34 && header[0x2B] == 0x12);
        boolean beEndian = (header[0x28] == 0x12 && header[0x29] == 0x34
                && header[0x2A] == 0x56 && header[0x2B] == 0x78);
        if (leEndian || beEndian) {
            StringBuilder magicHex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                magicHex.append(String.format("%02x", header[i] & 0xFF));
            }
            throw new IOException(
                    "unrepaired_dex_dump: found DEX ENDIAN_CONSTANT at offset 0x28 with corrupt/zeroed magic 0x"
                            + magicHex + " in " + file + "; repair the DEX header/CodeItems before loading."
            );
        }
    }

    private static String mergeRecipesJson(String existingJson, String incomingJson) {
        JsonObject merged = new JsonObject();
        mergeRecipeObject(merged, existingJson);
        mergeRecipeObject(merged, incomingJson);
        return merged.isEmpty() ? null : COMPACT_GSON.toJson(merged);
    }

    private static void mergeRecipeObject(JsonObject target, String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return;
        }
        try {
            JsonElement parsed = JsonParser.parseString(rawJson);
            if (parsed != null && parsed.isJsonObject()) {
                for (Map.Entry<String, JsonElement> entry : parsed.getAsJsonObject().entrySet()) {
                    if (entry.getValue() != null && entry.getValue().isJsonObject()) {
                        target.add(entry.getKey(), entry.getValue());
                    }
                }
            }
        } catch (Exception ignored) {
            // Ignore malformed staging metadata without blocking workspace load.
        }
    }

    public record OpenOptions(
            boolean deobfuscate,
            int deobfMinLen,
            int deobfMaxLen,
            DecompilationMode decompilationMode,
            boolean showInconsistentCode,
            int threadsCount,
            boolean replaceConsts,
            boolean inlineMethods,
            boolean inlineAnonymous,
            boolean verifyDexChecksum,
            List<Path> extraInputs,
            String stagedRecipesJson
    ) {
        public OpenOptions(boolean deobfuscate,
                           int deobfMinLen,
                           int deobfMaxLen,
                           DecompilationMode decompilationMode,
                           boolean showInconsistentCode,
                           int threadsCount) {
            this(
                    deobfuscate,
                    deobfMinLen,
                    deobfMaxLen,
                    decompilationMode,
                    showInconsistentCode,
                    threadsCount,
                    true,
                    true,
                    true,
                    false,
                    List.of(),
                    null
            );
        }

        public OpenOptions(boolean deobfuscate,
                           int deobfMinLen,
                           int deobfMaxLen,
                           DecompilationMode decompilationMode,
                           boolean showInconsistentCode,
                           int threadsCount,
                           boolean replaceConsts,
                           boolean inlineMethods,
                           boolean inlineAnonymous) {
            this(
                    deobfuscate,
                    deobfMinLen,
                    deobfMaxLen,
                    decompilationMode,
                    showInconsistentCode,
                    threadsCount,
                    replaceConsts,
                    inlineMethods,
                    inlineAnonymous,
                    false,
                    List.of(),
                    null
            );
        }

        public static OpenOptions defaults() {
            int defaultThreads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
            return new OpenOptions(
                    false,
                    3,
                    64,
                    DecompilationMode.AUTO,
                    true,
                    defaultThreads,
                    true,
                    true,
                    true,
                    false,
                    List.of(),
                    null
            );
        }
    }

    private record ConstStorageSnapshot(
            Map<Integer, String> resourcesNames,
            Map<Object, IFieldInfoRef> globalConsts,
            Map<ClassNode, Object> classValueStorages
    ) {
        @SuppressWarnings("unchecked")
        static ConstStorageSnapshot capture(ConstStorage storage) {
            Map<Integer, String> resCopy = storage.getResourcesNames() != null
                    ? Map.copyOf(storage.getResourcesNames())
                    : Map.of();
            Map<Object, IFieldInfoRef> globalCopy = storage.getGlobalConstFields() != null
                    ? new HashMap<>(storage.getGlobalConstFields())
                    : Map.of();
            Map<ClassNode, Object> classesCopy = Map.of();
            Map<ClassNode, Object> liveClasses = accessLiveClassesMap(storage);
            if (liveClasses != null && !liveClasses.isEmpty()) {
                classesCopy = new HashMap<>(liveClasses);
            }
            return new ConstStorageSnapshot(resCopy, globalCopy, classesCopy);
        }

        void apply(ConstStorage storage, JadxArgs args, boolean enabled) {
            args.setReplaceConsts(enabled);
            if (enabled) {
                storage.setResourcesNames(new HashMap<>(resourcesNames));
                Map<Object, IFieldInfoRef> liveGlobal = storage.getGlobalConstFields();
                if (liveGlobal != null) {
                    liveGlobal.clear();
                    liveGlobal.putAll(globalConsts);
                }
                Map<ClassNode, Object> liveClasses = accessLiveClassesMap(storage);
                if (liveClasses != null) {
                    liveClasses.clear();
                    liveClasses.putAll(classValueStorages);
                }
            } else {
                storage.setResourcesNames(new HashMap<>());
                Map<Object, IFieldInfoRef> liveGlobal = storage.getGlobalConstFields();
                if (liveGlobal != null) {
                    liveGlobal.clear();
                }
                Map<ClassNode, Object> liveClasses = accessLiveClassesMap(storage);
                if (liveClasses != null) {
                    liveClasses.clear();
                }
            }
        }

        @SuppressWarnings("unchecked")
        private static Map<ClassNode, Object> accessLiveClassesMap(ConstStorage storage) {
            try {
                Field f = ConstStorage.class.getDeclaredField("classes");
                f.setAccessible(true);
                Object val = f.get(storage);
                if (val instanceof Map<?, ?> m) {
                    return (Map<ClassNode, Object>) m;
                }
            } catch (ReflectiveOperationException ignored) {
                // Fall back gracefully if a future JADX version renames ConstStorage.classes.
            }
            return null;
        }
    }
}
