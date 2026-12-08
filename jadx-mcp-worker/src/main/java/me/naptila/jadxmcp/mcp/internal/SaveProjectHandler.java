package me.naptila.jadxmcp.mcp.internal;

import com.google.gson.JsonObject;
import me.naptila.jadxmcp.mcp.JadxSessionContext;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Handles internal Bridge {@code save_workspace} requests by atomically writing a {@code .jadx} project.
 */
public final class SaveProjectHandler {
    private final JadxSessionContext sessionContext;

    public SaveProjectHandler(JadxSessionContext sessionContext) {
        this.sessionContext = Objects.requireNonNull(sessionContext, "sessionContext");
    }

    public JsonObject save(String destinationPath, boolean overwrite) throws IOException {
        return save(destinationPath, overwrite, true);
    }

    public JsonObject save(String destinationPath, boolean overwrite, boolean clearDirty) throws IOException {
        Path destination = Path.of(destinationPath);
        if (!destination.isAbsolute()) {
            throw new IllegalArgumentException("destination must be an absolute path");
        }
        return sessionContext.saveProject(destination, overwrite, clearDirty);
    }
}
