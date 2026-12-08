package me.naptila.jadxmcp.mcp.util;

import com.google.gson.JsonObject;

import java.util.regex.Pattern;

/**
 * Shared validation and response shaping for whole-content conditional reads.
 */
public final class ConditionalReadSupport {
    public static final String ARGUMENT = "if_sha256";
    private static final Pattern SHA_256 = Pattern.compile("[0-9a-f]{64}");

    private ConditionalReadSupport() {
    }

    public static String parse(JsonObject arguments) {
        String value = ToolArguments.optionalString(arguments, ARGUMENT);
        if (value != null && !SHA_256.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    ARGUMENT + " must be 64 lowercase hexadecimal characters"
            );
        }
        return value;
    }

    public static boolean matches(String expected, String actual) {
        return expected != null && expected.equals(actual);
    }

    public static void markUnchanged(JsonObject target, String... omittedFields) {
        for (String field : omittedFields) {
            target.remove(field);
        }
        target.remove("page_sha256");
        if (target.has("returned_lines")) {
            target.addProperty("returned_lines", 0);
        }
        if (target.has("returned_chars")) {
            target.addProperty("returned_chars", 0);
        }
        if (target.has("end_line")) {
            target.addProperty("end_line", 0);
        }
        if (target.has("has_more")) {
            target.addProperty("has_more", false);
        }
        if (target.has("truncated")) {
            target.addProperty("truncated", false);
        }
        if (target.has("next_line")) {
            target.add("next_line", com.google.gson.JsonNull.INSTANCE);
        }
        target.addProperty("unchanged", true);
    }

    public static JsonObject schemaProperty() {
        JsonObject property = new JsonObject();
        property.addProperty("type", "string");
        property.addProperty("pattern", "^[0-9a-f]{64}$");
        property.addProperty("description", "Omit the full body when its SHA-256 matches this digest.");
        return property;
    }
}
