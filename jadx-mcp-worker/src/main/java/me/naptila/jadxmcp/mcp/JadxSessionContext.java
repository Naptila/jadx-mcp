package me.naptila.jadxmcp.mcp;

import com.google.gson.JsonObject;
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
import jadx.gui.settings.data.ProjectData;
import me.naptila.jadxmcp.mcp.internal.AtomicFileInstaller;
import me.naptila.jadxmcp.mcp.internal.BoundedLruCodeCache;
import me.naptila.jadxmcp.mcp.internal.HeadlessJadxFilesGetter;
import me.naptila.jadxmcp.mcp.internal.JadxProjectIo;
import me.naptila.jadxmcp.mcp.util.Hashing;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns the loaded {@link JadxDecompiler}, {@link JadxCodeData}, and {@code .jadx} project state for one Worker.
 */
public final class JadxSessionContext implements AutoCloseable {
    private final AtomicBoolean open = new AtomicBoolean();
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final Map<String, PoisonClassRecord> poisonClasses = new ConcurrentHashMap<>();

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

    public void load(Path inputPath, Path dataDir, OpenOptions options) throws IOException {
        Objects.requireNonNull(inputPath, "inputPath");
        Objects.requireNonNull(dataDir, "dataDir");
        Objects.requireNonNull(options, "options");

        Path realInput = inputPath.toRealPath();
        Files.createDirectories(dataDir);

        boolean isProject = realInput.getFileName().toString()
                .toLowerCase(Locale.ROOT)
                .endsWith(".jadx");
        ProjectData loadedProject;
        List<Path> targetFiles;
        JadxCodeData initialCodeData;

        if (isProject) {
            loadedProject = JadxProjectIo.load(realInput);
            targetFiles = List.copyOf(loadedProject.getFiles());
            initialCodeData = loadedProject.getCodeData() != null
                    ? loadedProject.getCodeData()
                    : new JadxCodeData();
        } else {
            loadedProject = new ProjectData();
            loadedProject.setProjectVersion(2);
            targetFiles = List.of(realInput);
            loadedProject.setFiles(new ArrayList<>(targetFiles));
            initialCodeData = new JadxCodeData();
            initialCodeData.setRenames(new ArrayList<>());
            initialCodeData.setComments(new ArrayList<>());
            loadedProject.setCodeData(initialCodeData);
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
        args.setOutDir(dataDir.resolve("out").toFile());
        args.setCodeData(initialCodeData);

        JadxDecompiler instance = new JadxDecompiler(args);
        try {
            instance.load();
        } catch (RuntimeException ex) {
            try {
                instance.close();
            } catch (Exception ignored) {
                // Ignore secondary close error on failed load.
            }
            throw ex;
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
        this.poisonClasses.clear();
        this.dirty.set(false);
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

    public Set<Path> protectedInputPaths() {
        Set<Path> paths = new LinkedHashSet<>();
        if (sessionInputPath != null) {
            paths.add(sessionInputPath);
        }
        paths.addAll(loadedBinaryPaths);
        return paths;
    }

    /**
     * Upserts or removes a node rename, refreshes JADX code data, and evicts affected code caches.
     */
    public void upsertRename(ICodeRename rename, Collection<JavaClass> affectedClasses) {
        Objects.requireNonNull(rename, "rename");
        List<ICodeRename> updated = new ArrayList<>();
        RenameKey targetKey = RenameKey.of(rename.getNodeRef(), rename.getCodeRef());
        for (ICodeRename existing : codeData.getRenames()) {
            if (!RenameKey.of(existing.getNodeRef(), existing.getCodeRef()).equals(targetKey)) {
                updated.add(existing);
            }
        }
        if (rename.getNewName() != null && !rename.getNewName().isBlank()) {
            updated.add(rename);
        }
        codeData.setRenames(updated);
        reloadCodeDataAndEvict(affectedClasses);
        dirty.set(true);
    }

    /**
     * Replaces or merges multiple renames in one batch and refreshes JADX code data once.
     */
    public int mergeRenames(Collection<ICodeRename> incoming) {
        Map<RenameKey, ICodeRename> merged = new LinkedHashMap<>();
        for (ICodeRename existing : codeData.getRenames()) {
            merged.put(RenameKey.of(existing.getNodeRef(), existing.getCodeRef()), existing);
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
        if (applied > 0) {
            codeData.setRenames(new ArrayList<>(merged.values()));
            reloadCodeDataAndEvict(null);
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
            reloadCodeDataAndEvict(affectedTopClass != null ? List.of(affectedTopClass) : null);
            dirty.set(true);
            return true;
        }

        updated.add(comment);
        codeData.setComments(updated);
        reloadCodeDataAndEvict(affectedTopClass != null ? List.of(affectedTopClass) : null);
        dirty.set(true);
        return true;
    }

    public void reloadCodeDataAndEvict(Collection<JavaClass> directClasses) {
        JadxDecompiler current = requireDecompiler();
        jadxArgs.setCodeData(codeData);
        current.reloadCodeData();

        if (directClasses == null || directClasses.isEmpty()) {
            if (codeCache != null) {
                codeCache.clear();
            }
            for (JavaClass topClass : current.getClasses()) {
                evictTopClass(topClass);
            }
            return;
        }

        Set<JavaClass> topTargets = new LinkedHashSet<>();
        for (JavaClass cls : directClasses) {
            if (cls == null) {
                continue;
            }
            topTargets.add(cls.getTopParentClass());
            for (JavaNode useNode : cls.getUseIn()) {
                JavaClass useTop = useNode.getTopParentClass();
                if (useTop != null) {
                    topTargets.add(useTop);
                }
            }
        }
        for (JavaClass topClass : topTargets) {
            evictTopClass(topClass);
        }
    }

    private static void evictTopClass(JavaClass topClass) {
        if (topClass == null) {
            return;
        }
        try {
            topClass.getClassNode().unloadFromCache();
            topClass.unload();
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

    public record OpenOptions(
            boolean deobfuscate,
            int deobfMinLen,
            int deobfMaxLen,
            DecompilationMode decompilationMode,
            boolean showInconsistentCode,
            int threadsCount
    ) {
        public static OpenOptions defaults() {
            int defaultThreads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
            return new OpenOptions(false, 3, 64, DecompilationMode.AUTO, true, defaultThreads);
        }
    }
}
