package me.naptila.jadxmcp.mcp.internal;

import me.naptila.jadxmcp.mcp.WorkerOperationCoordinator;

import java.util.Objects;

/**
 * Coordinates shutdown with workspace operations and defers JVM exit until after HTTP response delivery.
 */
public final class ShutdownHandler {
    private final WorkerOperationCoordinator operationCoordinator;
    private final Runnable shutdownAction;

    public ShutdownHandler(WorkerOperationCoordinator operationCoordinator, Runnable shutdownAction) {
        this.operationCoordinator = Objects.requireNonNull(
                operationCoordinator,
                "operationCoordinator"
        );
        this.shutdownAction = Objects.requireNonNull(shutdownAction, "shutdownAction");
    }

    public void prepare() throws InterruptedException {
        operationCoordinator.beginShutdown();
    }

    public void afterResponseSent() {
        shutdownAction.run();
    }
}
