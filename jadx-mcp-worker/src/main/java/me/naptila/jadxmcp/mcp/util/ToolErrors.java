package me.naptila.jadxmcp.mcp.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import me.naptila.jadxmcp.mcp.McpTool;

import java.util.List;

/**
 * Bounded, sanitized structured error builders for Worker MCP tools.
 */
public final class ToolErrors {
    private ToolErrors() {
    }

    public static JsonObject error(String errorCode, String message) {
        String bounded = bound(message);
        JsonObject structured = new JsonObject();
        structured.addProperty("error", errorCode);
        structured.addProperty("message", bounded);
        return McpTool.errorResult(bounded, structured);
    }

    public static JsonObject notFoundWithSuggestions(String errorCode,
                                                     String message,
                                                     List<String> suggestions) {
        String bounded = bound(message);
        JsonObject structured = new JsonObject();
        structured.addProperty("error", errorCode);
        structured.addProperty("message", bounded);
        if (suggestions != null && !suggestions.isEmpty()) {
            JsonArray arr = new JsonArray();
            for (String candidate : suggestions) {
                arr.add(candidate);
            }
            structured.add("did_you_mean", arr);
            bounded = bounded + " Did you mean: " + String.join(", ", suggestions) + "?";
        }
        return McpTool.errorResult(bounded, structured);
    }

    public static String safeExceptionMessage(Throwable throwable) {
        if (throwable == null) {
            return "unknown error";
        }
        String msg = throwable.getMessage();
        if (msg == null || msg.isBlank()) {
            return throwable.getClass().getSimpleName();
        }
        return bound(msg.replace('\n', ' ').replace('\r', ' ').strip());
    }

    private static String bound(String text) {
        if (text == null || text.isBlank()) {
            return "operation failed";
        }
        return text.length() <= 600 ? text : text.substring(0, 600);
    }
}
