package me.naptila.jadxmcp.mcp.util;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;

/**
 * Strict helpers for tool argument validation beyond advertised JSON schemas.
 */
public final class ToolArguments {
    private ToolArguments() {
    }

    public static void rejectUnknown(JsonObject arguments, Set<String> allowed) {
        for (String name : arguments.keySet()) {
            if (!allowed.contains(name)) {
                throw new IllegalArgumentException("unknown argument: " + name);
            }
        }
    }

    public static String requiredString(JsonObject arguments, String name) {
        String value = optionalString(arguments, name);
        if (value == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    public static String optionalString(JsonObject arguments, String name) {
        JsonElement element = arguments.get(name);
        if (element == null || element instanceof JsonNull) {
            return null;
        }
        if (!element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isString()
                || element.getAsString().isBlank()) {
            throw new IllegalArgumentException(name + " must be a nonblank string");
        }
        return element.getAsString();
    }

    /**
     * Allows empty strings (for example when clearing a comment) while still requiring a JSON string.
     */
    public static String optionalAllowEmptyString(JsonObject arguments, String name) {
        JsonElement element = arguments.get(name);
        if (element == null || element instanceof JsonNull) {
            return null;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(name + " must be a string");
        }
        return element.getAsString();
    }

    public static String enumString(JsonObject arguments,
                                    String name,
                                    String defaultValue,
                                    Set<String> allowedLowercase) {
        String raw = optionalString(arguments, name);
        String value = (raw == null ? defaultValue : raw).trim().toLowerCase(Locale.ROOT);
        if (!allowedLowercase.contains(value)) {
            throw new IllegalArgumentException(
                    name + " must be one of: " + String.join(", ", allowedLowercase)
            );
        }
        return value;
    }

    public static int integer(JsonObject arguments,
                              String name,
                              int defaultValue,
                              int minimum,
                              int maximum) {
        JsonElement element = arguments.get(name);
        if (element == null || element instanceof JsonNull) {
            return defaultValue;
        }
        if (!element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
        try {
            int value = new BigDecimal(element.getAsString()).intValueExact();
            if (value < minimum || value > maximum) {
                throw new IllegalArgumentException(
                        name + " must be between " + minimum + " and " + maximum
                );
            }
            return value;
        } catch (ArithmeticException | NumberFormatException ex) {
            throw new IllegalArgumentException(name + " must be an integer", ex);
        }
    }

    public static Integer optionalInteger(JsonObject arguments,
                                          String name,
                                          int minimum,
                                          int maximum) {
        JsonElement element = arguments.get(name);
        if (element == null || element instanceof JsonNull) {
            return null;
        }
        return integer(arguments, name, minimum, minimum, maximum);
    }

    public static Long optionalLong(JsonObject arguments,
                                    String name,
                                    long minimum,
                                    long maximum) {
        JsonElement element = arguments.get(name);
        if (element == null || element instanceof JsonNull) {
            return null;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
        try {
            long value = new BigDecimal(element.getAsString()).longValueExact();
            if (value < minimum || value > maximum) {
                throw new IllegalArgumentException(
                        name + " must be between " + minimum + " and " + maximum
                );
            }
            return value;
        } catch (ArithmeticException | NumberFormatException ex) {
            throw new IllegalArgumentException(name + " must be an integer", ex);
        }
    }

    public static boolean bool(JsonObject arguments, String name, boolean defaultValue) {
        JsonElement element = arguments.get(name);
        if (element == null || element instanceof JsonNull) {
            return defaultValue;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(name + " must be a boolean");
        }
        return element.getAsBoolean();
    }

    public static Boolean optionalBoolean(JsonObject arguments, String name) {
        JsonElement element = arguments.get(name);
        if (element == null || element instanceof JsonNull) {
            return null;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(name + " must be a boolean");
        }
        return element.getAsBoolean();
    }
}
