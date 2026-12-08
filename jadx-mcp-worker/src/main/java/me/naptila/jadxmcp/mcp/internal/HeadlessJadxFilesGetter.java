package me.naptila.jadxmcp.mcp.internal;

import jadx.core.plugins.files.IJadxFilesGetter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Isolates per-session JADX config, cache, and temp directories away from global user state.
 */
public final class HeadlessJadxFilesGetter implements IJadxFilesGetter {
    private final Path configDir;
    private final Path cacheDir;
    private final Path tempDir;

    public HeadlessJadxFilesGetter(Path sessionDataDir) {
        Objects.requireNonNull(sessionDataDir, "sessionDataDir");
        this.configDir = ensureDirectory(sessionDataDir.resolve("config"));
        this.cacheDir = ensureDirectory(sessionDataDir.resolve("cache"));
        this.tempDir = ensureDirectory(sessionDataDir.resolve("temp"));
    }

    @Override
    public Path getConfigDir() {
        return configDir;
    }

    @Override
    public Path getCacheDir() {
        return cacheDir;
    }

    @Override
    public Path getTempDir() {
        return tempDir;
    }

    private static Path ensureDirectory(Path dir) {
        try {
            return Files.createDirectories(dir);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to create isolated JADX directory: " + dir, ex);
        }
    }
}
