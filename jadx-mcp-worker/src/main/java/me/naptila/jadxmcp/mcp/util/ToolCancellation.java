package me.naptila.jadxmcp.mcp.util;

/**
 * Cooperative cancellation helper checked inside long-running Worker loops.
 */
public final class ToolCancellation {
    private ToolCancellation() {
    }

    public static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) {
            throw new OperationInterruptedException();
        }
    }

    public static final class OperationInterruptedException extends RuntimeException {
        public OperationInterruptedException() {
            super("operation interrupted");
        }
    }
}
