package me.naptila.jadxmcp.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Probes the loaded JADX runtime and exposes build/runtime compatibility metadata.
 */
public record JadxRuntimeInfo(
        String workerBuild,
        String jadxVersion,
        String jadxBuildVersion,
        List<String> errors
) {
    private static final String BUILD_PROPERTIES_RESOURCE = "/me/naptila/jadxmcp/build.properties";
    private static final List<String> REQUIRED_CLASSES = List.of(
            "jadx.api.JadxDecompiler",
            "jadx.api.JadxArgs",
            "jadx.api.data.impl.JadxCodeData",
            "jadx.gui.settings.data.ProjectData",
            "jadx.core.utils.GsonUtils",
            "net.fabricmc.mappingio.MappingReader",
            "net.fabricmc.mappingio.MappingWriter"
    );

    public JadxRuntimeInfo {
        workerBuild = (workerBuild == null || workerBuild.isBlank()) ? "unknown" : workerBuild;
        jadxVersion = (jadxVersion == null || jadxVersion.isBlank()) ? "unknown" : jadxVersion;
        jadxBuildVersion = (jadxBuildVersion == null || jadxBuildVersion.isBlank()) ? "unknown" : jadxBuildVersion;
        errors = List.copyOf(errors == null ? List.of() : errors);
    }

    public static JadxRuntimeInfo probe() {
        Properties props = new Properties();
        try (InputStream stream = JadxRuntimeInfo.class.getResourceAsStream(BUILD_PROPERTIES_RESOURCE)) {
            if (stream != null) {
                props.load(stream);
            }
        } catch (IOException ignored) {
            // Fall back to defaults below.
        }
        String workerBuild = props.getProperty("worker.version", "0.1.0").trim();
        String jadxBuildVersion = props.getProperty("jadx.build.version", "1.5.7").trim();

        List<String> errors = new ArrayList<>();
        ClassLoader loader = JadxRuntimeInfo.class.getClassLoader();
        for (String className : REQUIRED_CLASSES) {
            try {
                Class.forName(className, false, loader);
            } catch (ClassNotFoundException ex) {
                errors.add("Missing required JADX runtime class: " + className);
            }
        }

        String runtimeVersion = "unknown";
        try {
            String detected = JadxDecompiler.getVersion();
            if (detected == null || detected.isBlank()) {
                errors.add("JadxDecompiler.getVersion() returned blank");
            } else {
                runtimeVersion = detected.trim();
            }
        } catch (Throwable ex) {
            errors.add("Failed to query JadxDecompiler.getVersion(): " + ex.getClass().getSimpleName());
        }

        return new JadxRuntimeInfo(workerBuild, runtimeVersion, jadxBuildVersion, errors);
    }

    public boolean compatible() {
        return errors.isEmpty();
    }

    public void addTo(JsonObject target) {
        target.addProperty("worker_build", workerBuild);
        target.addProperty("jadx_version", jadxVersion);
        target.addProperty("jadx_build_version", jadxBuildVersion);
        target.addProperty("jadx_compatible", compatible());
        JsonArray errArr = new JsonArray();
        for (String err : errors) {
            errArr.add(err);
        }
        target.add("jadx_compatibility_errors", errArr);
    }
}
