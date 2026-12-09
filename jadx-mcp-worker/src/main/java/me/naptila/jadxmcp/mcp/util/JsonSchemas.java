package me.naptila.jadxmcp.mcp.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.Map;

/**
 * Concise JSON Schema builders that also embed numeric and enum constraints in descriptions
 * for MCP clients that strip JSON Schema range keywords from model-facing tool signatures.
 */
public final class JsonSchemas {
    private JsonSchemas() {
    }

    public static JsonObject object(Map<String, JsonObject> properties, List<String> required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        for (Map.Entry<String, JsonObject> entry : properties.entrySet()) {
            props.add(entry.getKey(), entry.getValue());
        }
        schema.add("properties", props);
        if (required != null && !required.isEmpty()) {
            JsonArray req = new JsonArray();
            for (String item : required) {
                req.add(item);
            }
            schema.add("required", req);
        }
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    public static JsonObject string(String description) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", "string");
        prop.addProperty("description", description);
        return prop;
    }

    public static JsonObject nonEmptyString(String description) {
        JsonObject prop = string(description);
        prop.addProperty("minLength", 1);
        return prop;
    }

    public static JsonObject enumString(List<String> values, String defaultValue, String description) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", "string");
        JsonArray arr = new JsonArray();
        for (String val : values) {
            arr.add(val);
        }
        prop.add("enum", arr);
        if (defaultValue != null) {
            prop.addProperty("default", defaultValue);
        }
        String constraintSuffix = defaultValue != null
                ? " [allowed: " + String.join(", ", values) + "; default: " + defaultValue + "]"
                : " [allowed: " + String.join(", ", values) + "]";
        prop.addProperty("description", appendOnce(description, "[allowed:", constraintSuffix));
        return prop;
    }

    public static JsonObject integer(int minimum, int maximum, Integer defaultValue, String description) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", "integer");
        prop.addProperty("minimum", minimum);
        prop.addProperty("maximum", maximum);
        if (defaultValue != null) {
            prop.addProperty("default", defaultValue);
        }
        String rangeSuffix = defaultValue != null
                ? " [range: " + minimum + ".." + maximum + ", default: " + defaultValue + "]"
                : " [range: " + minimum + ".." + maximum + "]";
        prop.addProperty("description", appendOnce(description, "[range:", rangeSuffix));
        return prop;
    }

    public static JsonObject optionalInteger(int minimum, int maximum, String description) {
        return integer(minimum, maximum, null, description);
    }

    public static JsonObject optionalLong(long minimum, long maximum, String description) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", "integer");
        prop.addProperty("minimum", minimum);
        prop.addProperty("maximum", maximum);
        String rangeSuffix = " [range: " + minimum + ".." + maximum + "]";
        prop.addProperty("description", appendOnce(description, "[range:", rangeSuffix));
        return prop;
    }

    public static JsonObject stringArray(int maxItems, String description) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", "array");
        JsonObject itemSchema = new JsonObject();
        itemSchema.addProperty("type", "string");
        itemSchema.addProperty("minLength", 1);
        prop.add("items", itemSchema);
        prop.addProperty("maxItems", maxItems);
        prop.addProperty("description", description);
        return prop;
    }

    public static JsonObject bool(boolean defaultValue, String description) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", "boolean");
        prop.addProperty("default", defaultValue);
        String suffix = " [default: " + defaultValue + "]";
        prop.addProperty("description", appendOnce(description, "[default:", suffix));
        return prop;
    }

    public static JsonObject optionalBoolean(String description) {
        JsonObject prop = new JsonObject();
        prop.addProperty("type", "boolean");
        prop.addProperty("description", description);
        return prop;
    }

    private static String appendOnce(String description, String marker, String suffix) {
        String base = description == null ? "" : description.strip();
        if (base.contains(marker)) {
            return base;
        }
        return base + suffix;
    }
}
