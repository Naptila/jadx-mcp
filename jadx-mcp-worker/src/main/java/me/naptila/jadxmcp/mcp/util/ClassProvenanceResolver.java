package me.naptila.jadxmcp.mcp.util;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jadx.api.plugins.input.data.IClassData;
import jadx.core.dex.nodes.ClassNode;
import me.naptila.jadxmcp.mcp.JadxSessionContext;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Resolves exact input container provenance for {@link ClassNode} instances across multi-APK,
 * nested-plugin, standalone-DEX, and JAR workspaces.
 *
 * <p>JADX's {@code DexFileLoader} records only the inner ZIP entry basename (e.g. {@code "classes.dex"})
 * when loading DEX entries from APKs, making {@code ClassNode.getInputFileName()} ambiguous when multiple
 * APKs are mounted together. This resolver links each {@code DexReader} (via {@code DexClassData.in.getDexReader()})
 * or {@code JavaClassData} source prefix back to its exact {@link JadxSessionContext#loadedBinaryPaths()} index
 * and unwraps staged nested-archive / normalized-copy recipes.
 */
public final class ClassProvenanceResolver {
    private static final int DEX_HEADER_FINGERPRINT_LEN = 36;

    private ClassProvenanceResolver() {
    }

    public static void populateProvenance(JsonObject structured,
                                          JadxSessionContext session,
                                          ClassNode node,
                                          String inputFile) {
        Provenance prov = resolve(session, node, inputFile);
        if (inputFile != null && !inputFile.isBlank()) {
            structured.addProperty("input_file", inputFile);
        } else {
            structured.add("input_file", JsonNull.INSTANCE);
        }
        if (prov == null) {
            structured.add("input_container", JsonNull.INSTANCE);
            structured.add("input_index", JsonNull.INSTANCE);
            structured.add("input_location", (inputFile != null && !inputFile.isBlank())
                    ? new com.google.gson.JsonPrimitive(inputFile)
                    : JsonNull.INSTANCE);
            structured.add("nested_archive_entry", JsonNull.INSTANCE);
            structured.add("input_staged_path", JsonNull.INSTANCE);
            return;
        }
        structured.addProperty("input_container", prov.inputContainer());
        structured.addProperty("input_index", prov.inputIndex());
        structured.addProperty("input_location", prov.inputLocation());
        if (prov.nestedArchiveEntry() != null) {
            structured.addProperty("nested_archive_entry", prov.nestedArchiveEntry());
        } else {
            structured.add("nested_archive_entry", JsonNull.INSTANCE);
        }
        if (prov.inputStagedPath() != null) {
            structured.addProperty("input_staged_path", prov.inputStagedPath());
        } else {
            structured.add("input_staged_path", JsonNull.INSTANCE);
        }
    }

    public static Provenance resolve(JadxSessionContext session, ClassNode node, String rawInputFile) {
        if (session == null || node == null) {
            return null;
        }
        List<Path> loadedPaths = session.loadedBinaryPaths();
        if (loadedPaths == null || loadedPaths.isEmpty()) {
            return null;
        }

        String inputFile = rawInputFile != null ? rawInputFile : node.getInputFileName();
        if (inputFile == null || inputFile.isBlank() || "synthetic".equals(inputFile)) {
            return null;
        }

        // 1. Direct path match (e.g. standalone .dex file whose inputFileName is its absolute path).
        int directIdx = matchDirectPath(loadedPaths, inputFile);
        if (directIdx >= 0) {
            return formatProvenance(session, loadedPaths.get(directIdx), directIdx, null);
        }

        // 2. DexClassData -> SectionReader.getDexReader() cached container lookup.
        IClassData clsData = node.getClsData();
        if (clsData != null) {
            Object dexReader = extractDexReader(clsData);
            if (dexReader != null) {
                int dexIdx = session.resolveCachedContainerIndex(
                        dexReader,
                        () -> matchDexReaderToInputIndex(dexReader, inputFile, loadedPaths)
                );
                if (dexIdx >= 0 && dexIdx < loadedPaths.size()) {
                    Path loaded = loadedPaths.get(dexIdx);
                    String entryInContainer = inputFile.equals(loaded.toString()) ? null : inputFile;
                    return formatProvenance(session, loaded, dexIdx, entryInContainer);
                }
            }
        }

        // 3. JavaClassData ("<jarBasename>:<internalPath>.class") or single-container fallback.
        int colon = inputFile.indexOf(':');
        if (colon > 0) {
            String archiveName = inputFile.substring(0, colon);
            String innerClassPath = inputFile.substring(colon + 1);
            int jarIdx = matchJavaArchiveIndex(loadedPaths, archiveName, innerClassPath);
            if (jarIdx >= 0) {
                return formatProvenance(session, loadedPaths.get(jarIdx), jarIdx, innerClassPath);
            }
        }

        if (loadedPaths.size() == 1) {
            Path only = loadedPaths.getFirst();
            String entry = inputFile.equals(only.getFileName().toString()) ? null : inputFile;
            return formatProvenance(session, only, 0, entry);
        }

        // Fallback: check which archive contains inputFile by entry existence.
        List<Integer> containing = findZipContainersWithEntry(loadedPaths, inputFile);
        if (containing.size() == 1) {
            int idx = containing.getFirst();
            return formatProvenance(session, loadedPaths.get(idx), idx, inputFile);
        }
        return null;
    }

    private static int matchDirectPath(List<Path> loadedPaths, String inputFile) {
        for (int i = 0; i < loadedPaths.size(); i++) {
            Path p = loadedPaths.get(i);
            if (p.toString().equals(inputFile)) {
                return i;
            }
        }
        try {
            Path cand = Path.of(inputFile);
            if (cand.isAbsolute() && Files.exists(cand)) {
                Path real = cand.toRealPath();
                for (int i = 0; i < loadedPaths.size(); i++) {
                    if (loadedPaths.get(i).equals(real)) {
                        return i;
                    }
                }
            }
        } catch (Exception ignored) {
            // inputFile is an archive-relative entry name like "classes.dex".
        }
        return -1;
    }

    private static Object extractDexReader(IClassData clsData) {
        try {
            Field inField = clsData.getClass().getDeclaredField("in");
            inField.setAccessible(true);
            Object sectionReader = inField.get(clsData);
            if (sectionReader != null) {
                Method getDexReader = sectionReader.getClass().getMethod("getDexReader");
                return getDexReader.invoke(sectionReader);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Not a DexClassData instance.
        }
        return null;
    }

    private static int matchDexReaderToInputIndex(Object dexReader, String entryName, List<Path> loadedPaths) {
        int direct = matchDirectPath(loadedPaths, entryName);
        if (direct >= 0) {
            return direct;
        }

        List<Integer> candidates = findZipContainersWithEntry(loadedPaths, entryName);
        if (candidates.isEmpty()) {
            return -1;
        }
        if (candidates.size() == 1) {
            return candidates.getFirst();
        }

        ByteBuffer dexBuf = extractDexReaderBuffer(dexReader);
        if (dexBuf == null || dexBuf.capacity() < DEX_HEADER_FINGERPRINT_LEN) {
            return candidates.getFirst();
        }
        byte[] expectedHeader = new byte[DEX_HEADER_FINGERPRINT_LEN];
        ByteBuffer dup = dexBuf.duplicate();
        dup.position(0);
        dup.get(expectedHeader);
        int expectedCapacity = dexBuf.capacity();

        for (int idx : candidates) {
            Path archive = loadedPaths.get(idx);
            try (ZipFile zf = new ZipFile(archive.toFile())) {
                ZipEntry entry = zf.getEntry(entryName);
                if (entry == null || entry.isDirectory()) {
                    continue;
                }
                if (entry.getSize() >= 0 && entry.getSize() != expectedCapacity) {
                    continue;
                }
                byte[] actualHeader = readUpTo(zf, entry, DEX_HEADER_FINGERPRINT_LEN);
                // Compare DEX header bytes [8..36) (Adler32 + 20-byte SHA-1 signature + file_size),
                // plus magic [0..8) for exact container attribution.
                if (actualHeader.length == DEX_HEADER_FINGERPRINT_LEN
                        && Arrays.equals(expectedHeader, actualHeader)) {
                    return idx;
                }
            } catch (IOException ignored) {
                // Skip unreadable archive candidate.
            }
        }
        return candidates.getFirst();
    }

    private static ByteBuffer extractDexReaderBuffer(Object dexReader) {
        try {
            Method getBuf = dexReader.getClass().getMethod("getBuf");
            Object buf = getBuf.invoke(dexReader);
            if (buf instanceof ByteBuffer bb) {
                return bb;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Ignore reflection mismatch.
        }
        return null;
    }

    private static int matchJavaArchiveIndex(List<Path> loadedPaths, String archiveBasename, String innerEntry) {
        List<Integer> nameMatches = new ArrayList<>();
        for (int i = 0; i < loadedPaths.size(); i++) {
            if (loadedPaths.get(i).getFileName().toString().equals(archiveBasename)) {
                nameMatches.add(i);
            }
        }
        if (nameMatches.size() == 1) {
            return nameMatches.getFirst();
        }
        List<Integer> pool = nameMatches.isEmpty() ? rangeList(loadedPaths.size()) : nameMatches;
        for (int idx : pool) {
            Path p = loadedPaths.get(idx);
            if (!Files.isRegularFile(p)) {
                continue;
            }
            try (ZipFile zf = new ZipFile(p.toFile())) {
                ZipEntry e = zf.getEntry(innerEntry);
                if (e != null && !e.isDirectory()) {
                    return idx;
                }
            } catch (IOException ignored) {
                // Not a zip file or unreadable.
            }
        }
        return nameMatches.isEmpty() ? -1 : nameMatches.getFirst();
    }

    private static List<Integer> findZipContainersWithEntry(List<Path> loadedPaths, String entryName) {
        List<Integer> matches = new ArrayList<>();
        for (int i = 0; i < loadedPaths.size(); i++) {
            Path p = loadedPaths.get(i);
            if (p == null || !Files.isRegularFile(p)) {
                continue;
            }
            try (ZipFile zf = new ZipFile(p.toFile())) {
                ZipEntry entry = zf.getEntry(entryName);
                if (entry != null && !entry.isDirectory()) {
                    matches.add(i);
                }
            } catch (IOException ignored) {
                // Standalone .dex/.class or non-zip file.
            }
        }
        return matches;
    }

    private static byte[] readUpTo(ZipFile zf, ZipEntry entry, int len) throws IOException {
        byte[] out = new byte[len];
        int total = 0;
        try (InputStream in = zf.getInputStream(entry)) {
            while (total < len) {
                int r = in.read(out, total, len - total);
                if (r < 0) {
                    break;
                }
                total += r;
            }
        }
        return total == len ? out : Arrays.copyOf(out, total);
    }

    private static List<Integer> rangeList(int size) {
        List<Integer> out = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            out.add(i);
        }
        return out;
    }

    private static Provenance formatProvenance(JadxSessionContext session,
                                               Path loadedPath,
                                               int inputIndex,
                                               String entryInContainer) {
        String loadedStr = loadedPath.toString();
        Map<String, StagedRecipe> recipes = parseRecipes(session.stagedRecipesJson());
        StagedRecipe recipe = recipes.get(loadedStr);

        String logicalContainer = loadedStr;
        String nestedEntry = null;
        String stagedPath = null;

        if (recipe != null) {
            if ("nested_archive".equals(recipe.kind())
                    && recipe.container() != null
                    && recipe.entry() != null) {
                logicalContainer = recipe.container() + "!/" + recipe.entry();
                nestedEntry = recipe.entry();
                stagedPath = loadedStr;
            } else if ("normalized_copy".equals(recipe.kind()) && recipe.source() != null) {
                logicalContainer = recipe.source();
                stagedPath = loadedStr;
            }
        }

        String location = (entryInContainer != null && !entryInContainer.isBlank())
                ? logicalContainer + "!/" + entryInContainer
                : logicalContainer;
        return new Provenance(
                logicalContainer,
                inputIndex,
                location,
                nestedEntry,
                stagedPath
        );
    }

    private static Map<String, StagedRecipe> parseRecipes(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return Map.of();
        }
        try {
            JsonElement root = JsonParser.parseString(rawJson);
            if (root == null || !root.isJsonObject()) {
                return Map.of();
            }
            Map<String, StagedRecipe> out = new HashMap<>();
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject().entrySet()) {
                if (e.getValue() != null && e.getValue().isJsonObject()) {
                    JsonObject obj = e.getValue().getAsJsonObject();
                    out.put(e.getKey(), new StagedRecipe(
                            optStr(obj, "kind"),
                            optStr(obj, "container"),
                            optStr(obj, "entry"),
                            optStr(obj, "source")
                    ));
                }
            }
            return out;
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }

    private static String optStr(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return (el != null && el.isJsonPrimitive()) ? el.getAsString() : null;
    }

    private record StagedRecipe(String kind, String container, String entry, String source) {}

    public record Provenance(
            String inputContainer,
            int inputIndex,
            String inputLocation,
            String nestedArchiveEntry,
            String inputStagedPath
    ) {}
}
