package me.naptila.jadxmcp.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import me.naptila.jadxmcp.mcp.WorkerOperationCoordinator.OperationCancelledException;
import me.naptila.jadxmcp.mcp.WorkerOperationCoordinator.OperationTimeoutException;
import me.naptila.jadxmcp.mcp.WorkerOperationCoordinator.WorkerClosingException;
import me.naptila.jadxmcp.mcp.internal.HealthHandler;
import me.naptila.jadxmcp.mcp.internal.SaveProjectHandler;
import me.naptila.jadxmcp.mcp.internal.ShutdownHandler;
import me.naptila.jadxmcp.mcp.internal.WorkerMemoryTelemetry;
import me.naptila.jadxmcp.mcp.util.ToolCancellation.OperationInterruptedException;
import me.naptila.jadxmcp.mcp.util.ToolErrors;

import java.nio.file.FileAlreadyExistsException;
import java.util.concurrent.TimeUnit;

/**
 * JSON-RPC 2.0 dispatcher for the JADX Worker HTTP endpoint.
 */
public final class McpRequestHandler {
    private static final Gson GSON = new GsonBuilder().serializeNulls().create();
    private static final int DEFAULT_TOOL_TIMEOUT_SECONDS = 60;

    private final WorkerHealth health;
    private final McpToolRegistry toolRegistry;
    private final WorkerOperationCoordinator operationCoordinator;
    private final HealthHandler healthHandler;
    private final SaveProjectHandler saveProjectHandler;
    private final ShutdownHandler shutdownHandler;

    public McpRequestHandler(WorkerHealth health,
                             McpToolRegistry toolRegistry,
                             WorkerOperationCoordinator operationCoordinator,
                             HealthHandler healthHandler,
                             SaveProjectHandler saveProjectHandler,
                             ShutdownHandler shutdownHandler) {
        this.health = health;
        this.toolRegistry = toolRegistry;
        this.operationCoordinator = operationCoordinator;
        this.healthHandler = healthHandler;
        this.saveProjectHandler = saveProjectHandler;
        this.shutdownHandler = shutdownHandler;
    }

    DispatchResult dispatch(String requestBody) {
        JsonObject request;
        try {
            JsonElement parsed = JsonParser.parseString(requestBody);
            if (!parsed.isJsonObject()) {
                return immediate(error(null, -32600, "Invalid Request"));
            }
            request = parsed.getAsJsonObject();
        } catch (JsonParseException ex) {
            return immediate(error(null, -32700, "Parse error"));
        }

        JsonElement id = responseId(request.get("id"));
        if (!isValidEnvelope(request)) {
            return immediate(error(id, -32600, "Invalid Request"));
        }

        String method = request.get("method").getAsString();
        if ("shutdown".equals(method)) {
            return handleShutdown(id);
        }

        String response = switch (method) {
            case "tools/list" -> success(id, toolRegistry.catalog());
            case "tools/call" -> handleToolCall(id, request.get("params"));
            case "health" -> success(id, healthHandler.get());
            case "cancel_operation" -> handleCancelOperation(id, request.get("params"));
            case "save_workspace" -> handleSaveWorkspace(id, request.get("params"));
            default -> error(id, -32601, "Method not found");
        };
        return immediate(response);
    }

    private String handleToolCall(JsonElement id, JsonElement paramsElement) {
        if (paramsElement == null || !paramsElement.isJsonObject()) {
            return error(id, -32602, "Invalid params");
        }
        if (!health.isReady() || !health.isWorkspaceReady()) {
            return error(id, -32002, "Workspace not ready");
        }

        JsonObject params = paramsElement.getAsJsonObject();
        JsonElement nameElement = params.get("name");
        if (nameElement == null || !nameElement.isJsonPrimitive() || !nameElement.getAsJsonPrimitive().isString()) {
            return error(id, -32602, "Invalid params");
        }
        McpTool tool = toolRegistry.find(nameElement.getAsString());
        if (tool == null) {
            return error(id, -32602, "Unknown tool");
        }

        JsonElement argumentsElement = params.get("arguments");
        JsonObject arguments;
        if (argumentsElement == null) {
            arguments = new JsonObject();
        } else if (argumentsElement.isJsonObject()) {
            arguments = argumentsElement.getAsJsonObject();
        } else {
            return error(id, -32602, "Invalid params");
        }

        String operationId = optionalOperationId(params, id);
        if (operationId == null) {
            return error(id, -32602, "Invalid params");
        }
        try {
            JsonObject toolPayload = operationCoordinator.execute(
                    operationId,
                    timeoutSeconds(tool.name()),
                    TimeUnit.SECONDS,
                    () -> tool.execute(arguments)
            );
            if (toolPayload != null) {
                toolPayload.add("_worker_telemetry", WorkerMemoryTelemetry.sample());
            }
            return success(id, toolPayload);
        } catch (WorkerClosingException ex) {
            return error(id, -32003, "Worker is shutting down");
        } catch (OperationTimeoutException ex) {
            return error(id, -32004, "Tool operation timed out");
        } catch (OperationCancelledException | OperationInterruptedException ex) {
            return error(id, -32005, "Tool operation was cancelled");
        } catch (IllegalArgumentException ex) {
            return error(id, -32602, "Invalid params: " + exceptionMessage(ex));
        } catch (OutOfMemoryError oom) {
            System.gc();
            JsonObject contained = ToolErrors.error(
                    "worker_oom_contained",
                    "Tool '" + tool.name() + "' hit JVM OutOfMemoryError and was aborted to keep the session alive. "
                            + "Narrow query scope, use get_class_smali, or increase JADX_WORKER_MAX_HEAP_MB."
            );
            contained.add("_worker_telemetry", WorkerMemoryTelemetry.sample());
            return success(id, contained);
        } catch (StackOverflowError soe) {
            JsonObject contained = ToolErrors.error(
                    "worker_stack_overflow_contained",
                    "Tool '" + tool.name() + "' hit StackOverflowError and was aborted to keep the session alive."
            );
            contained.add("_worker_telemetry", WorkerMemoryTelemetry.sample());
            return success(id, contained);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return error(id, -32603, "Operation interrupted");
        } catch (Exception ex) {
            return error(id, -32603, "Internal error: " + exceptionMessage(ex));
        }
    }

    private String handleCancelOperation(JsonElement id, JsonElement paramsElement) {
        if (paramsElement == null || !paramsElement.isJsonObject()) {
            return error(id, -32602, "Invalid params");
        }
        String operationId = requiredString(paramsElement.getAsJsonObject(), "operation_id");
        if (operationId == null || operationId.length() > 128) {
            return error(id, -32602, "Invalid params");
        }
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("cancelled", operationCoordinator.cancel(operationId));
        return success(id, result);
    }

    public static int timeoutSeconds(String toolName) {
        return switch (toolName) {
            case "workspace_info", "list_packages", "list_classes", "get_class_info",
                    "list_resources" -> 30;
            case "decompile_class", "decompile_method", "get_method_cfg", "get_class_smali",
                    "get_manifest", "read_resource", "resolve_resource", "inspect_archive",
                    "search_classes_and_members", "rename_symbol",
                    "comment_node", "export_mappings" -> 90;
            case "get_xrefs", "search_resources" -> 180;
            case "search_code", "apply_mappings" -> 300;
            case "export_sources" -> 1800;
            default -> DEFAULT_TOOL_TIMEOUT_SECONDS;
        };
    }

    public static JsonObject toolTimeoutsSummary() {
        JsonObject obj = new JsonObject();
        obj.addProperty("metadata_and_listings_sec", 30);
        obj.addProperty("decompile_and_symbol_ops_sec", 90);
        obj.addProperty("xrefs_and_resource_search_sec", 180);
        obj.addProperty("code_search_and_mapping_import_sec", 300);
        obj.addProperty("export_sources_sec", 1800);
        return obj;
    }

    private DispatchResult handleShutdown(JsonElement id) {
        try {
            shutdownHandler.prepare();
            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            return new DispatchResult(success(id, result), shutdownHandler::afterResponseSent);
        } catch (WorkerClosingException ex) {
            return immediate(error(id, -32003, "Worker is shutting down"));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return immediate(error(id, -32603, "Operation interrupted"));
        }
    }

    private String handleSaveWorkspace(JsonElement id, JsonElement paramsElement) {
        if (!health.isReady() || !health.isWorkspaceReady()) {
            return error(id, -32002, "Workspace not ready");
        }
        if (paramsElement == null || !paramsElement.isJsonObject()) {
            return error(id, -32602, "Invalid params");
        }

        JsonObject params = paramsElement.getAsJsonObject();
        String destination = requiredString(params, "destination");
        JsonElement overwriteElement = params.get("overwrite");
        if (destination == null
                || overwriteElement == null
                || !overwriteElement.isJsonPrimitive()
                || !overwriteElement.getAsJsonPrimitive().isBoolean()) {
            return error(id, -32602, "Invalid params");
        }

        JsonElement clearDirtyEl = params.get("clear_dirty");
        boolean clearDirty = true;
        if (clearDirtyEl != null && !clearDirtyEl.isJsonNull()) {
            if (!clearDirtyEl.isJsonPrimitive() || !clearDirtyEl.getAsJsonPrimitive().isBoolean()) {
                return error(id, -32602, "Invalid params");
            }
            clearDirty = clearDirtyEl.getAsBoolean();
        }
        boolean finalClearDirty = clearDirty;

        try {
            JsonObject result = operationCoordinator.execute(
                    () -> saveProjectHandler.save(destination, overwriteElement.getAsBoolean(), finalClearDirty)
            );
            health.clearOperationError();
            return success(id, result);
        } catch (WorkerClosingException ex) {
            return error(id, -32003, "Worker is shutting down");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return error(id, -32603, "Operation interrupted");
        } catch (FileAlreadyExistsException ex) {
            String message = "Project save failed: destination already exists; "
                    + "set overwrite=true to replace it (" + exceptionMessage(ex) + ")";
            health.recordOperationError(message);
            return error(id, -32011, message);
        } catch (Exception ex) {
            String message = "Project save failed: " + exceptionMessage(ex);
            health.recordOperationError(message);
            return error(id, -32011, message);
        }
    }

    private static String optionalOperationId(JsonObject params, JsonElement id) {
        JsonElement value = params.get("operation_id");
        if (value == null) {
            String fallback = "rpc-" + GSON.toJson(id);
            return fallback.length() <= 128 ? fallback : null;
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            return null;
        }
        String operationId = value.getAsString();
        return operationId.isBlank() || operationId.length() > 128 ? null : operationId;
    }

    private static String requiredString(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            return null;
        }
        String text = value.getAsString();
        return text.isBlank() ? null : text;
    }

    private static String exceptionMessage(Exception exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            return exception.getClass().getSimpleName();
        }
        String singleLine = message.replace('\n', ' ').replace('\r', ' ').strip();
        return singleLine.length() <= 512 ? singleLine : singleLine.substring(0, 512);
    }

    private static boolean isValidEnvelope(JsonObject request) {
        JsonElement version = request.get("jsonrpc");
        JsonElement method = request.get("method");
        JsonElement id = request.get("id");
        JsonElement params = request.get("params");
        return version != null
                && version.isJsonPrimitive()
                && version.getAsJsonPrimitive().isString()
                && "2.0".equals(version.getAsString())
                && method != null
                && method.isJsonPrimitive()
                && method.getAsJsonPrimitive().isString()
                && id != null
                && isValidId(id)
                && (params == null || params.isJsonObject() || params.isJsonArray());
    }

    private static boolean isValidId(JsonElement id) {
        return id.isJsonNull()
                || id.isJsonPrimitive()
                && (id.getAsJsonPrimitive().isString() || id.getAsJsonPrimitive().isNumber());
    }

    private static JsonElement responseId(JsonElement id) {
        return id != null && isValidId(id) ? id : null;
    }

    private static String success(JsonElement id, JsonElement result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", copyId(id));
        response.add("result", result);
        return GSON.toJson(response);
    }

    private static String error(JsonElement id, int code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);

        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", copyId(id));
        response.add("error", error);
        return GSON.toJson(response);
    }

    private static JsonElement copyId(JsonElement id) {
        if (id == null) {
            return JsonParser.parseString("null");
        }
        return id.deepCopy();
    }

    private static DispatchResult immediate(String body) {
        return new DispatchResult(body, () -> {});
    }

    record DispatchResult(String body, Runnable afterResponse) {}
}
