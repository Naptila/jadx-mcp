package me.naptila.jadxmcp.mcp;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Thread-safe health and readiness state shared by the Worker main entry and HTTP handler.
 */
public final class WorkerHealth {
    private final BooleanSupplier workspaceOpen;
    private final String expectedInputPath;
    private final JadxRuntimeInfo jadxRuntime;
    private final AtomicBoolean workspaceReady = new AtomicBoolean();
    private final AtomicBoolean workspaceProjectSaveSupported = new AtomicBoolean();
    private final AtomicReference<String> workspaceOutputFormat = new AtomicReference<>();
    private final AtomicReference<String> actualInputPath = new AtomicReference<>();
    private final AtomicReference<String> startupError = new AtomicReference<>();
    private final AtomicReference<String> lastError = new AtomicReference<>();

    public WorkerHealth(BooleanSupplier workspaceOpen,
                        String expectedInputPath,
                        JadxRuntimeInfo jadxRuntime) {
        this.workspaceOpen = Objects.requireNonNull(workspaceOpen, "workspaceOpen");
        this.expectedInputPath = expectedInputPath;
        this.jadxRuntime = Objects.requireNonNull(jadxRuntime, "jadxRuntime");
        if (!jadxRuntime.compatible()) {
            setLastError("Incompatible JADX runtime: " + String.join("; ", jadxRuntime.errors()));
        }
    }

    public void markWorkspaceReady(String inputPath) {
        actualInputPath.set(inputPath);
        if (expectedInputPath == null) {
            setLastError("workspace opened without an expected input path");
            return;
        }
        if (!expectedInputPath.equals(inputPath)) {
            setLastError("workspace input path does not match the expected input path");
            return;
        }
        workspaceProjectSaveSupported.set(true);
        workspaceOutputFormat.set("jadx");
        workspaceReady.set(true);
    }

    public void setLastError(String message) {
        String error = Objects.requireNonNull(message, "message");
        startupError.compareAndSet(null, error);
        lastError.set(startupError.get());
        workspaceReady.set(false);
    }

    public void recordOperationError(String message) {
        lastError.set(Objects.requireNonNull(message, "message"));
    }

    public void clearOperationError() {
        lastError.set(startupError.get());
    }

    public boolean isReady() {
        if (startupError.get() != null) {
            return false;
        }
        if (expectedInputPath == null) {
            return !workspaceOpen.getAsBoolean();
        }
        return workspaceOpen.getAsBoolean() && workspaceReady.get();
    }

    public boolean isWorkspaceOpen() {
        return workspaceOpen.getAsBoolean();
    }

    public boolean isWorkspaceReady() {
        return workspaceReady.get();
    }

    public boolean isWorkspaceProjectSaveSupported() {
        return workspaceReady.get() && workspaceProjectSaveSupported.get();
    }

    public String getWorkspaceOutputFormat() {
        return workspaceReady.get() ? workspaceOutputFormat.get() : null;
    }

    public String getExpectedInputPath() {
        return expectedInputPath;
    }

    public String getActualInputPath() {
        return actualInputPath.get();
    }

    public String getWorkerBuild() {
        return jadxRuntime.workerBuild();
    }

    public JadxRuntimeInfo getJadxRuntime() {
        return jadxRuntime;
    }

    public String getLastError() {
        return lastError.get();
    }
}
