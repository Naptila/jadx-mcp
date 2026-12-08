package me.naptila.jadxmcp.mcp.internal;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import jadx.api.data.ICodeComment;
import jadx.api.data.ICodeRename;
import jadx.api.data.IJavaCodeRef;
import jadx.api.data.IJavaNodeRef;
import jadx.api.data.impl.JadxCodeComment;
import jadx.api.data.impl.JadxCodeData;
import jadx.api.data.impl.JadxCodeRef;
import jadx.api.data.impl.JadxCodeRename;
import jadx.api.data.impl.JadxNodeRef;
import jadx.core.utils.GsonUtils;
import jadx.gui.settings.data.ProjectData;
import jadx.gui.utils.RelativePathTypeAdapter;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure headless reader and writer for JADX GUI-compatible {@code .jadx} project files.
 * Never instantiates {@code MainWindow} or any AWT/Swing component.
 */
public final class JadxProjectIo {
    private static final int DEFAULT_PROJECT_VERSION = 2;

    private JadxProjectIo() {
    }

    public static Gson buildProjectGson(Path baseDir) {
        return GsonUtils.defaultGsonBuilder()
                .registerTypeHierarchyAdapter(Path.class, new RelativePathTypeAdapter(baseDir))
                .registerTypeAdapter(ICodeComment.class, GsonUtils.interfaceReplace(JadxCodeComment.class))
                .registerTypeAdapter(ICodeRename.class, GsonUtils.interfaceReplace(JadxCodeRename.class))
                .registerTypeAdapter(IJavaNodeRef.class, GsonUtils.interfaceReplace(JadxNodeRef.class))
                .registerTypeAdapter(IJavaCodeRef.class, GsonUtils.interfaceReplace(JadxCodeRef.class))
                .create();
    }

    public static ProjectData load(Path projectFile) throws IOException {
        Path realProject = projectFile.toRealPath();
        Path baseDir = realProject.getParent();
        if (baseDir == null) {
            throw new IOException(".jadx project file has no parent directory");
        }
        ProjectData data;
        try (BufferedReader reader = Files.newBufferedReader(realProject, StandardCharsets.UTF_8)) {
            data = buildProjectGson(baseDir).fromJson(reader, ProjectData.class);
        } catch (Exception ex) {
            throw new IOException("Failed to parse .jadx project file: " + ex.getMessage(), ex);
        }
        if (data == null) {
            throw new IOException(".jadx project file is empty");
        }
        List<Path> rawFiles = data.getFiles();
        if (rawFiles == null || rawFiles.isEmpty()) {
            throw new IOException(".jadx project file contains no input files");
        }
        List<Path> resolvedFiles = new ArrayList<>(rawFiles.size());
        for (Path entry : rawFiles) {
            if (entry == null) {
                continue;
            }
            Path resolved = entry.isAbsolute() ? entry : baseDir.resolve(entry);
            if (!Files.isRegularFile(resolved)) {
                throw new IOException("Input file referenced by .jadx project does not exist: " + resolved);
            }
            resolvedFiles.add(resolved.toRealPath());
        }
        if (resolvedFiles.isEmpty()) {
            throw new IOException(".jadx project file resolved no valid input files");
        }
        data.setFiles(resolvedFiles);
        if (data.getCodeData() == null) {
            data.setCodeData(new JadxCodeData());
        }
        if (data.getProjectVersion() <= 0) {
            data.setProjectVersion(DEFAULT_PROJECT_VERSION);
        }
        return data;
    }

    public static void write(Path destinationFile,
                             Path logicalDestinationParent,
                             ProjectData projectData) throws IOException {
        if (projectData.getProjectVersion() <= 0) {
            projectData.setProjectVersion(DEFAULT_PROJECT_VERSION);
        }
        try (BufferedWriter writer = Files.newBufferedWriter(destinationFile, StandardCharsets.UTF_8)) {
            buildProjectGson(logicalDestinationParent).toJson(projectData, writer);
        }
    }

    public static void validateProjectJson(Path path) throws IOException {
        AtomicFileInstaller.validateNonEmptyFile(path);
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            JsonElement root = JsonParser.parseReader(reader);
            if (root == null || !root.isJsonObject() || !root.getAsJsonObject().has("files")) {
                throw new IOException("written .jadx project is missing required JSON fields");
            }
        } catch (Exception ex) {
            throw new IOException("written .jadx project failed JSON validation: " + ex.getMessage(), ex);
        }
    }
}
