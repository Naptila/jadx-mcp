package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.ResourceFile;
import me.naptila.jadxmcp.mcp.JadxSessionContext;
import me.naptila.jadxmcp.mcp.McpTool;
import me.naptila.jadxmcp.mcp.tools.ResourceSupport.LoadedResourceContent;
import me.naptila.jadxmcp.mcp.util.ConditionalReadSupport;
import me.naptila.jadxmcp.mcp.util.Hashing;
import me.naptila.jadxmcp.mcp.util.JsonSchemas;
import me.naptila.jadxmcp.mcp.util.ToolArguments;
import me.naptila.jadxmcp.mcp.util.ToolErrors;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decodes AndroidManifest.xml and extracts structured package, SDK, qualified permissions,
 * application flags, exported components, and owner-scoped {@code <meta-data>} entries.
 */
public final class GetManifestTool implements McpTool {
    private static final Set<String> ALLOWED_ARGS = Set.of(ConditionalReadSupport.ARGUMENT);
    private final JadxSessionContext session;

    public GetManifestTool(JadxSessionContext session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "get_manifest";
    }

    @Override
    public String description() {
        return "Read decoded AndroidManifest.xml and extract structured package, SDK versions, application flags, qualified permissions (with maxSdkVersion), components, and owner-scoped <meta-data> entries.";
    }

    @Override
    public JsonObject inputSchema() {
        Map<String, JsonObject> props = new LinkedHashMap<>();
        props.put(ConditionalReadSupport.ARGUMENT, ConditionalReadSupport.schemaProperty());
        return JsonSchemas.object(props, List.of());
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ALLOWED_ARGS);
        String ifSha256 = ConditionalReadSupport.parse(arguments);

        JadxDecompiler decompiler = session.requireDecompiler();
        ResourceFile manifestFile = ResourceSupport.findManifestFile(decompiler);
        if (manifestFile == null) {
            return ToolErrors.error(
                    "manifest_not_found",
                    "AndroidManifest.xml was not found in this workspace (input may be a plain JAR/DEX)."
            );
        }

        LoadedResourceContent loaded;
        try {
            loaded = ResourceSupport.readResourceFile(manifestFile, "AndroidManifest.xml");
        } catch (Exception ex) {
            return ToolErrors.error(
                    "manifest_decode_failed",
                    "Failed to decode AndroidManifest.xml: " + ToolErrors.safeExceptionMessage(ex)
            );
        }

        String xml = loaded.textContent();
        if (xml == null && loaded.binaryBytes() != null) {
            xml = ResourceSupport.tryDecodeUtf8Text(loaded.binaryBytes());
        }
        if (xml == null || xml.isBlank()) {
            return ToolErrors.error("manifest_decode_failed", "Decoded AndroidManifest.xml content is empty.");
        }

        String sha256 = Hashing.sha256(xml);
        JsonObject summary = parseManifestSummary(xml);

        JsonObject structured = new JsonObject();
        structured.addProperty("path", "AndroidManifest.xml");
        structured.add("summary", summary);
        structured.addProperty("sha256", sha256);
        structured.addProperty("line_count", DecompileClassTool.countLines(xml));
        structured.addProperty("unchanged", false);
        structured.addProperty("content_text", xml);

        if (ConditionalReadSupport.matches(ifSha256, sha256)) {
            ConditionalReadSupport.markUnchanged(structured, "content_text");
            return McpTool.successResult(
                    String.format("AndroidManifest.xml is unchanged (sha256=%s).", sha256),
                    structured
            );
        }

        String pkg = summary.has("package") && !summary.get("package").isJsonNull()
                ? summary.get("package").getAsString()
                : "unknown";
        return McpTool.successResult(
                String.format("Decoded AndroidManifest.xml (package=%s).", pkg),
                structured
        );
    }

    private static JsonObject parseManifestSummary(String xml) {
        JsonObject summary = new JsonObject();
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);

            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc = builder.parse(new InputSource(new StringReader(xml)));
            Element root = doc.getDocumentElement();
            if (root == null) {
                return summary;
            }

            String pkg = attr(root, "package");
            addNullable(summary, "package", pkg);
            addNullable(summary, "version_code", androidAttr(root, "versionCode"));
            addNullable(summary, "version_name", androidAttr(root, "versionName"));
            addNullable(summary, "shared_user_id", androidAttr(root, "sharedUserId"));

            Element usesSdk = firstChildElement(root, "uses-sdk");
            if (usesSdk != null) {
                addNullable(summary, "min_sdk", androidAttr(usesSdk, "minSdkVersion"));
                addNullable(summary, "target_sdk", androidAttr(usesSdk, "targetSdkVersion"));
                addNullable(summary, "max_sdk", androidAttr(usesSdk, "maxSdkVersion"));
            }

            JsonArray permissions = new JsonArray();
            JsonArray permissionsDetailed = new JsonArray();
            Set<String> distinctPerms = new LinkedHashSet<>();
            collectPermissions(root, "uses-permission", permissions, permissionsDetailed, distinctPerms);
            collectPermissions(root, "uses-permission-sdk-23", permissions, permissionsDetailed, distinctPerms);
            summary.add("uses_permissions", permissions);
            summary.add("permissions_detailed", permissionsDetailed);
            summary.addProperty("permissions_total_count", permissionsDetailed.size());
            summary.addProperty("permissions_distinct_count", distinctPerms.size());

            JsonArray definedPermissions = new JsonArray();
            NodeList defPermNodes = root.getChildNodes();
            for (int i = 0; i < defPermNodes.getLength(); i++) {
                if (defPermNodes.item(i) instanceof Element el && "permission".equals(el.getTagName())) {
                    String name = androidAttr(el, "name");
                    if (name != null) {
                        JsonObject pObj = new JsonObject();
                        pObj.addProperty("name", name);
                        addNullable(pObj, "protection_level", androidAttr(el, "protectionLevel"));
                        definedPermissions.add(pObj);
                    }
                }
            }
            summary.add("defined_permissions", definedPermissions);

            JsonArray scopedMetaData = new JsonArray();
            Element app = firstChildElement(root, "application");
            if (app != null) {
                String appClass = qualifyComponentName(pkg, androidAttr(app, "name"));
                addNullable(summary, "application_class", appClass);
                addNullable(summary, "debuggable", androidAttr(app, "debuggable"));
                addNullable(summary, "allow_backup", androidAttr(app, "allowBackup"));
                addNullable(summary, "extract_native_libs", androidAttr(app, "extractNativeLibs"));
                addNullable(summary, "network_security_config", androidAttr(app, "networkSecurityConfig"));

                String appOwner = appClass != null ? appClass : "<application>";
                JsonArray appMeta = extractDirectMetaData(app, "application", appOwner, scopedMetaData);
                summary.add("application_meta_data", appMeta);

                summary.add("activities", extractComponents(app, pkg, "activity", scopedMetaData, "activity", "activity-alias"));
                summary.add("services", extractComponents(app, pkg, "service", scopedMetaData, "service"));
                summary.add("receivers", extractComponents(app, pkg, "receiver", scopedMetaData, "receiver"));
                summary.add("providers", extractComponents(app, pkg, "provider", scopedMetaData, "provider"));
            }
            summary.add("scoped_meta_data", scopedMetaData);
            summary.addProperty("meta_data_total_count", scopedMetaData.size());
        } catch (Exception ex) {
            summary.addProperty("parse_warning", ToolErrors.safeExceptionMessage(ex));
        }
        return summary;
    }

    private static void collectPermissions(Element root,
                                           String tagName,
                                           JsonArray namesOut,
                                           JsonArray detailedOut,
                                           Set<String> distinctNames) {
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (!(children.item(i) instanceof Element el) || !tagName.equals(el.getTagName())) {
                continue;
            }
            String name = androidAttr(el, "name");
            if (name == null || name.isBlank()) {
                continue;
            }
            namesOut.add(name);
            distinctNames.add(name);

            JsonObject detail = new JsonObject();
            detail.addProperty("name", name);
            detail.addProperty("tag", tagName);
            addNullable(detail, "max_sdk_version", androidAttr(el, "maxSdkVersion"));
            addNullable(detail, "uses_permission_flags", androidAttr(el, "usesPermissionFlags"));
            detailedOut.add(detail);
        }
    }

    private static JsonArray extractDirectMetaData(Element ownerEl,
                                                   String scope,
                                                   String ownerName,
                                                   JsonArray flatScopedSink) {
        JsonArray local = new JsonArray();
        NodeList children = ownerEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (!(children.item(i) instanceof Element el) || !"meta-data".equals(el.getTagName())) {
                continue;
            }
            String metaName = androidAttr(el, "name");
            if (metaName == null || metaName.isBlank()) {
                continue;
            }
            String metaValue = androidAttrAllowEmpty(el, "value");
            String metaRes = androidAttr(el, "resource");

            JsonObject item = new JsonObject();
            item.addProperty("name", metaName);
            addNullablePreserveEmpty(item, "value", metaValue);
            addNullable(item, "resource", metaRes);
            local.add(item);

            JsonObject scoped = new JsonObject();
            scoped.addProperty("scope", scope);
            scoped.addProperty("owner", ownerName != null ? ownerName : scope);
            scoped.addProperty("name", metaName);
            addNullablePreserveEmpty(scoped, "value", metaValue);
            addNullable(scoped, "resource", metaRes);
            flatScopedSink.add(scoped);
        }
        return local;
    }

    private static JsonArray extractComponents(Element app,
                                               String pkg,
                                               String scopeKind,
                                               JsonArray scopedMetaSink,
                                               String... tagNames) {
        JsonArray list = new JsonArray();
        for (String tag : tagNames) {
            NodeList children = app.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node node = children.item(i);
                if (!(node instanceof Element el) || !tag.equals(el.getTagName())) {
                    continue;
                }
                String rawName = androidAttr(el, "name");
                String fullName = qualifyComponentName(pkg, rawName);
                String exportedAttr = androidAttr(el, "exported");
                JsonArray actions = new JsonArray();
                boolean hasIntentFilter = false;

                NodeList sub = el.getChildNodes();
                for (int j = 0; j < sub.getLength(); j++) {
                    if (sub.item(j) instanceof Element filterEl && "intent-filter".equals(filterEl.getTagName())) {
                        hasIntentFilter = true;
                        NodeList actionNodes = filterEl.getElementsByTagName("action");
                        for (int k = 0; k < actionNodes.getLength(); k++) {
                            if (actionNodes.item(k) instanceof Element actEl) {
                                String actName = androidAttr(actEl, "name");
                                if (actName != null) {
                                    actions.add(actName);
                                }
                            }
                        }
                    }
                }

                boolean effectivelyExported = exportedAttr != null
                        ? "true".equalsIgnoreCase(exportedAttr)
                        : hasIntentFilter;

                JsonArray componentMeta = extractDirectMetaData(
                        el,
                        tag,
                        fullName != null ? fullName : tag,
                        scopedMetaSink
                );

                JsonObject item = new JsonObject();
                addNullable(item, "name", fullName);
                item.addProperty("tag", tag);
                if ("activity-alias".equals(tag)) {
                    addNullable(item, "target_activity", qualifyComponentName(pkg, androidAttr(el, "targetActivity")));
                }
                item.addProperty("exported", effectivelyExported);
                addNullable(item, "exported_declared", exportedAttr);
                addNullable(item, "permission", androidAttr(el, "permission"));
                if ("provider".equals(scopeKind)) {
                    addNullable(item, "authorities", androidAttr(el, "authorities"));
                }
                item.add("intent_actions", actions);
                if (!componentMeta.isEmpty()) {
                    item.add("meta_data", componentMeta);
                }
                list.add(item);
            }
        }
        return list;
    }

    private static String qualifyComponentName(String pkg, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        if (pkg == null || pkg.isBlank()) {
            return name;
        }
        if (name.startsWith(".")) {
            return pkg + name;
        }
        if (!name.contains(".")) {
            return pkg + "." + name;
        }
        return name;
    }

    private static Element firstChildElement(Element parent, String tagName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element el && tagName.equals(el.getTagName())) {
                return el;
            }
        }
        return null;
    }

    private static String attr(Element element, String name) {
        return element.hasAttribute(name) ? element.getAttribute(name) : null;
    }

    private static String androidAttr(Element element, String localName) {
        if (element.hasAttribute("android:" + localName)) {
            return element.getAttribute("android:" + localName);
        }
        if (element.hasAttribute(localName)) {
            return element.getAttribute(localName);
        }
        return null;
    }

    private static String androidAttrAllowEmpty(Element element, String localName) {
        if (element.hasAttribute("android:" + localName)) {
            return element.getAttribute("android:" + localName);
        }
        if (element.hasAttribute(localName)) {
            return element.getAttribute(localName);
        }
        return null;
    }

    private static void addNullable(JsonObject obj, String key, String value) {
        if (value == null || value.isBlank()) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }

    private static void addNullablePreserveEmpty(JsonObject obj, String key, String value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }
}
