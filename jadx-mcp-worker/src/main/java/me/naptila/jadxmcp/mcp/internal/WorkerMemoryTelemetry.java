package me.naptila.jadxmcp.mcp.internal;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Samples JVM heap, peak heap, metaspace, and OS process RSS / high-water mark (VmHWM).
 */
public final class WorkerMemoryTelemetry {
    private static final Path PROC_SELF_STATUS = Path.of("/proc/self/status");

    private WorkerMemoryTelemetry() {
    }

    public static JsonObject sample() {
        JsonObject mem = new JsonObject();
        try {
            MemoryMXBean mxBean = ManagementFactory.getMemoryMXBean();
            MemoryUsage heap = mxBean.getHeapMemoryUsage();
            MemoryUsage nonHeap = mxBean.getNonHeapMemoryUsage();

            long peakHeapUsed = 0L;
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() == MemoryType.HEAP) {
                    MemoryUsage peak = pool.getPeakUsage();
                    if (peak != null && peak.getUsed() > 0) {
                        peakHeapUsed += peak.getUsed();
                    }
                }
            }

            mem.addProperty("heap_used_bytes", Math.max(0L, heap.getUsed()));
            mem.addProperty("heap_committed_bytes", Math.max(0L, heap.getCommitted()));
            addNullableLong(mem, "heap_max_bytes", heap.getMax() > 0 ? heap.getMax() : null);
            mem.addProperty("heap_peak_used_bytes", Math.max(heap.getUsed(), peakHeapUsed));
            mem.addProperty("non_heap_used_bytes", Math.max(0L, nonHeap.getUsed()));
            mem.addProperty("non_heap_committed_bytes", Math.max(0L, nonHeap.getCommitted()));
        } catch (RuntimeException ignored) {
            // Leave JVM MXBean fields best-effort.
        }

        Long rssBytes = null;
        Long peakRssBytes = null;
        try {
            if (Files.isReadable(PROC_SELF_STATUS)) {
                List<String> lines = Files.readAllLines(PROC_SELF_STATUS, StandardCharsets.UTF_8);
                for (String line : lines) {
                    if (line.startsWith("VmRSS:")) {
                        rssBytes = parseProcKbToBytes(line);
                    } else if (line.startsWith("VmHWM:")) {
                        peakRssBytes = parseProcKbToBytes(line);
                    }
                }
            }
        } catch (Exception ignored) {
            // Non-Linux platforms will report null RSS fields.
        }
        addNullableLong(mem, "process_rss_bytes", rssBytes);
        addNullableLong(mem, "process_peak_rss_bytes", peakRssBytes);
        return mem;
    }

    private static Long parseProcKbToBytes(String line) {
        int colon = line.indexOf(':');
        if (colon < 0) {
            return null;
        }
        String rest = line.substring(colon + 1).trim();
        int space = rest.indexOf(' ');
        String numPart = (space >= 0 ? rest.substring(0, space) : rest).trim();
        try {
            return Long.parseLong(numPart) * 1024L;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static void addNullableLong(JsonObject obj, String key, Long value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }
}
