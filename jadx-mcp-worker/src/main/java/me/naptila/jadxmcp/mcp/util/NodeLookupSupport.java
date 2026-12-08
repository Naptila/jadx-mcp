package me.naptila.jadxmcp.mcp.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.JavaField;
import jadx.api.JavaMethod;
import jadx.api.JavaNode;
import jadx.api.JavaPackage;
import jadx.core.dex.info.ClassInfo;
import jadx.core.dex.info.FieldInfo;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.FieldNode;
import jadx.core.dex.nodes.MethodNode;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Normalizes class/member names across slash, dot, descriptor, raw, alias, and Unicode-escaped forms
 * without triggering accidental {@link JavaClass#load()} decompilations.
 */
public final class NodeLookupSupport {
    private NodeLookupSupport() {
    }

    public static String unescapeUnicode(String input) {
        if (input == null || !input.contains("\\u")) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length());
        int len = input.length();
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '\\' && i + 5 < len && input.charAt(i + 1) == 'u') {
                String hex = input.substring(i + 2, i + 6);
                try {
                    int codePoint = Integer.parseInt(hex, 16);
                    sb.append((char) codePoint);
                    i += 5;
                    continue;
                } catch (NumberFormatException ignored) {
                    // Leave invalid escape untouched.
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    public static String normalizeClassQuery(String rawInput) {
        String text = unescapeUnicode(rawInput.trim());
        if (text.length() > 2 && text.startsWith("L") && text.endsWith(";")) {
            text = text.substring(1, text.length() - 1);
        }
        return text.replace('/', '.');
    }

    public static ClassLookupResult findClass(JadxDecompiler decompiler, String query) {
        String normalized = normalizeClassQuery(query);
        Set<String> variants = new LinkedHashSet<>();
        addQueryVariants(variants, normalized);
        if (hasNonAscii(normalized)) {
            addQueryVariants(variants, Normalizer.normalize(normalized, Normalizer.Form.NFC));
            addQueryVariants(variants, Normalizer.normalize(normalized, Normalizer.Form.NFD));
        }

        for (String variant : variants) {
            JavaClass byAlias = decompiler.searchJavaClassByAliasFullName(variant);
            if (byAlias != null) {
                return ClassLookupResult.found(byAlias);
            }
            JavaClass byOrig = decompiler.searchJavaClassByOrigFullName(variant);
            if (byOrig != null) {
                return ClassLookupResult.found(byOrig);
            }
        }

        List<JavaClass> allClasses = decompiler.getClassesWithInners();
        for (JavaClass cls : allClasses) {
            for (String variant : variants) {
                if (matchesClassExact(cls, variant)) {
                    return ClassLookupResult.found(cls);
                }
            }
        }

        if (hasNonAscii(normalized)) {
            String nfcTarget = Normalizer.normalize(normalized, Normalizer.Form.NFC);
            for (JavaClass cls : allClasses) {
                if (matchesClassNormalizedNfc(cls, nfcTarget)) {
                    return ClassLookupResult.found(cls);
                }
            }
        }

        List<String> suggestions = suggestClasses(allClasses, normalized, 5);
        return ClassLookupResult.notFound(suggestions);
    }

    private static void addQueryVariants(Set<String> variants, String candidate) {
        if (candidate == null || candidate.isEmpty()) {
            return;
        }
        variants.add(candidate);
        if (candidate.contains("$")) {
            variants.add(candidate.replace('$', '.'));
        }
        if (!candidate.contains(".")) {
            variants.add("defpackage." + candidate);
            if (candidate.contains("$")) {
                variants.add("defpackage." + candidate.replace('$', '.'));
            }
        }
    }

    private static boolean hasNonAscii(String text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static boolean equalsUnicodeEquivalent(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.equals(b)) {
            return true;
        }
        if (!hasNonAscii(a) && !hasNonAscii(b)) {
            return false;
        }
        return Normalizer.normalize(a, Normalizer.Form.NFC)
                .equals(Normalizer.normalize(b, Normalizer.Form.NFC));
    }

    private static boolean matchesClassNormalizedNfc(JavaClass cls, String nfcTarget) {
        ClassNode node = cls.getClassNode();
        ClassInfo info = node.getClassInfo();
        String[] candidates = new String[]{
                cls.getFullName(),
                cls.getRawName(),
                node.getAlias(),
                info.getShortName(),
                info.makeRawFullName(),
                info.makeAliasRawFullName(),
                info.getAliasFullName()
        };
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isEmpty()) {
                String candNfc = Normalizer.normalize(candidate, Normalizer.Form.NFC);
                if (nfcTarget.equals(candNfc) || ("defpackage." + nfcTarget).equals(candNfc)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesClassExact(JavaClass cls, String normalized) {
        if (normalized.equals(cls.getFullName()) || normalized.equals(cls.getRawName())) {
            return true;
        }
        ClassInfo info = cls.getClassNode().getClassInfo();
        return normalized.equals(info.makeRawFullName())
                || normalized.equals(info.makeAliasRawFullName())
                || normalized.equals(info.getAliasFullName());
    }

    public static List<String> suggestClasses(List<JavaClass> allClasses, String query, int limit) {
        String lower = query.toLowerCase(Locale.ROOT);
        String shortQuery = lower.contains(".")
                ? lower.substring(lower.lastIndexOf('.') + 1)
                : lower;
        if (shortQuery.contains("$")) {
            shortQuery = shortQuery.substring(shortQuery.lastIndexOf('$') + 1);
        }

        record Scored(String name, int score) {}
        List<Scored> candidates = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (JavaClass cls : allClasses) {
            String fullName = cls.getFullName();
            String rawName = cls.getRawName();
            for (String candidate : List.of(fullName, rawName)) {
                if (candidate == null || !seen.add(candidate)) {
                    continue;
                }
                String candLower = candidate.toLowerCase(Locale.ROOT);
                if (candLower.endsWith("." + lower)
                        || candLower.endsWith("$" + lower)
                        || candLower.equals(shortQuery)
                        || candLower.endsWith("." + shortQuery)
                        || candLower.endsWith("$" + shortQuery)) {
                    candidates.add(new Scored(candidate, 0));
                } else if (!shortQuery.isEmpty() && candLower.contains(shortQuery)) {
                    int diff = Math.abs(candLower.length() - lower.length());
                    candidates.add(new Scored(candidate, 10 + Math.min(diff, 80)));
                } else if (Math.abs(candLower.length() - lower.length()) <= 4) {
                    int dist = boundedLevenshtein(candLower, lower, 4);
                    if (dist <= 4) {
                        candidates.add(new Scored(candidate, 100 + dist));
                    }
                }
            }
        }

        return candidates.stream()
                .sorted(Comparator.comparingInt(Scored::score).thenComparing(Scored::name))
                .map(Scored::name)
                .distinct()
                .limit(limit)
                .toList();
    }

    /**
     * Resolves a method directly from {@link ClassNode#getMethods()} without forcing class decompilation.
     */
    public static MethodLookupResult findMethod(JadxDecompiler decompiler,
                                                JavaClass cls,
                                                String methodName,
                                                String methodShortId) {
        String targetShortId = methodShortId != null ? unescapeUnicode(methodShortId.trim()) : null;
        String targetName = methodName != null ? unescapeUnicode(methodName.trim()) : null;
        ClassNode clsNode = cls.getClassNode();

        if (targetShortId == null && targetName != null && targetName.contains("(")) {
            MethodNode exactNode = clsNode.searchMethodByShortId(targetName);
            if (exactNode != null) {
                return MethodLookupResult.found(toJavaMethod(decompiler, cls, exactNode));
            }
        }

        List<MethodNode> allMethods = clsNode.getMethods();
        List<MethodNode> matches = new ArrayList<>();
        for (MethodNode mthNode : allMethods) {
            MethodInfo info = mthNode.getMethodInfo();
            String rawShortId = info.getShortId();
            int paren = rawShortId.indexOf('(');
            String desc = paren >= 0 ? rawShortId.substring(paren) : "";
            String alias = mthNode.getAlias();
            String aliasShortId = alias != null && !desc.isEmpty() ? alias + desc : null;

            if (targetShortId != null) {
                if (equalsUnicodeEquivalent(targetShortId, rawShortId)
                        || (aliasShortId != null && equalsUnicodeEquivalent(targetShortId, aliasShortId))) {
                    return MethodLookupResult.found(toJavaMethod(decompiler, cls, mthNode));
                }
                continue;
            }
            if (targetName != null) {
                if (equalsUnicodeEquivalent(targetName, alias)
                        || equalsUnicodeEquivalent(targetName, info.getName())
                        || equalsUnicodeEquivalent(targetName, rawShortId)
                        || (aliasShortId != null && equalsUnicodeEquivalent(targetName, aliasShortId))
                        || equalsUnicodeEquivalent(targetName, info.makeSignature(false))
                        || equalsUnicodeEquivalent(targetName, info.makeSignature(true))) {
                    matches.add(mthNode);
                }
            }
        }

        if (matches.size() == 1) {
            return MethodLookupResult.found(toJavaMethod(decompiler, cls, matches.getFirst()));
        }
        if (matches.size() > 1) {
            return MethodLookupResult.ambiguous(matches);
        }
        return MethodLookupResult.notFound(allMethods);
    }

    /**
     * Resolves a field directly from {@link ClassNode#getFields()} without forcing class decompilation.
     */
    public static FieldLookupResult findField(JadxDecompiler decompiler,
                                              JavaClass cls,
                                              String fieldName,
                                              String fieldShortId) {
        String targetShortId = fieldShortId != null ? unescapeUnicode(fieldShortId.trim()) : null;
        String targetName = fieldName != null ? unescapeUnicode(fieldName.trim()) : null;
        List<FieldNode> allFields = cls.getClassNode().getFields();

        List<FieldNode> matches = new ArrayList<>();
        for (FieldNode fldNode : allFields) {
            FieldInfo info = fldNode.getFieldInfo();
            String rawShortId = info.getShortId();
            int colon = rawShortId.indexOf(':');
            String desc = colon >= 0 ? rawShortId.substring(colon) : "";
            String alias = fldNode.getAlias();
            String aliasShortId = alias != null && !desc.isEmpty() ? alias + desc : null;

            if (targetShortId != null) {
                if (equalsUnicodeEquivalent(targetShortId, rawShortId)
                        || (aliasShortId != null && equalsUnicodeEquivalent(targetShortId, aliasShortId))) {
                    return FieldLookupResult.found(toJavaField(decompiler, fldNode));
                }
                continue;
            }
            if (targetName != null) {
                if (equalsUnicodeEquivalent(targetName, alias)
                        || equalsUnicodeEquivalent(targetName, fldNode.getName())
                        || equalsUnicodeEquivalent(targetName, info.getName())
                        || equalsUnicodeEquivalent(targetName, rawShortId)
                        || (aliasShortId != null && equalsUnicodeEquivalent(targetName, aliasShortId))) {
                    matches.add(fldNode);
                }
            }
        }
        if (matches.size() == 1) {
            return FieldLookupResult.found(toJavaField(decompiler, matches.getFirst()));
        }
        if (matches.size() > 1) {
            return FieldLookupResult.ambiguous(matches);
        }
        return FieldLookupResult.notFound(allFields);
    }

    public static JavaMethod toJavaMethod(JadxDecompiler decompiler, JavaClass cls, MethodNode node) {
        JavaNode converted = decompiler.getJavaNodeByRef(node);
        if (converted instanceof JavaMethod jm) {
            return jm;
        }
        JavaMethod viaCls = cls.searchMethodByShortId(node.getMethodInfo().getShortId());
        if (viaCls != null) {
            return viaCls;
        }
        throw new IllegalStateException("Failed to wrap MethodNode: " + node);
    }

    public static JavaField toJavaField(JadxDecompiler decompiler, FieldNode node) {
        JavaNode converted = decompiler.getJavaNodeByRef(node);
        if (converted instanceof JavaField jf) {
            return jf;
        }
        throw new IllegalStateException("Failed to wrap FieldNode: " + node);
    }

    public static JavaPackage findPackage(JadxDecompiler decompiler, String packageName) {
        String normalized = unescapeUnicode(packageName.trim()).replace('/', '.');
        for (JavaPackage pkg : decompiler.getPackages()) {
            if (normalized.equals(pkg.getFullName()) || normalized.equals(pkg.getRawFullName())) {
                return pkg;
            }
        }
        return null;
    }

    public static JsonObject describeClassNode(ClassNode clsNode) {
        ClassInfo info = clsNode.getClassInfo();
        JsonObject obj = new JsonObject();
        obj.addProperty("kind", "class");
        obj.addProperty("full_name", clsNode.getFullName());
        obj.addProperty("display_name", clsNode.getAlias());
        obj.addProperty("raw_name", clsNode.getRawName());
        obj.addProperty("raw_short_name", info.getShortName());
        obj.addProperty("access_flags", clsNode.getAccessFlags().makeString(true).trim());
        return obj;
    }

    public static JsonObject describeMethodNode(MethodNode mthNode) {
        MethodInfo info = mthNode.getMethodInfo();
        ClassNode decl = mthNode.getParentClass();
        JsonObject obj = new JsonObject();
        obj.addProperty("kind", "method");
        obj.addProperty("declaring_class", decl.getFullName());
        obj.addProperty("declaring_raw_class", decl.getRawName());
        obj.addProperty("name", mthNode.getAlias());
        obj.addProperty("display_name", mthNode.getAlias());
        obj.addProperty("raw_name", info.getName());
        obj.addProperty("short_id", info.getShortId());
        obj.addProperty("signature", info.makeSignature(true));
        obj.addProperty("access_flags", mthNode.getAccessFlags().makeString(true).trim());
        obj.addProperty("is_native", mthNode.getAccessFlags().isNative());
        return obj;
    }

    public static JsonObject describeFieldNode(FieldNode fldNode) {
        FieldInfo info = fldNode.getFieldInfo();
        ClassNode decl = fldNode.getParentClass();
        JsonObject obj = new JsonObject();
        obj.addProperty("kind", "field");
        obj.addProperty("declaring_class", decl.getFullName());
        obj.addProperty("declaring_raw_class", decl.getRawName());
        obj.addProperty("name", fldNode.getAlias());
        obj.addProperty("display_name", fldNode.getAlias());
        obj.addProperty("raw_name", info.getName());
        obj.addProperty("short_id", info.getShortId());
        obj.addProperty("type", String.valueOf(fldNode.getType()));
        obj.addProperty("access_flags", fldNode.getAccessFlags().makeString(true).trim());
        return obj;
    }

    public static JsonObject describeNode(JavaNode node) {
        return switch (node) {
            case JavaClass cls -> describeClassNode(cls.getClassNode());
            case JavaMethod mth -> describeMethodNode(mth.getMethodNode());
            case JavaField fld -> describeFieldNode(fld.getFieldNode());
            case JavaPackage pkg -> {
                JsonObject obj = new JsonObject();
                obj.addProperty("kind", "package");
                obj.addProperty("full_name", pkg.getFullName());
                obj.addProperty("raw_name", pkg.getRawFullName());
                yield obj;
            }
            default -> {
                JsonObject obj = new JsonObject();
                obj.addProperty("kind", "node");
                obj.addProperty("full_name", node.getFullName());
                obj.addProperty("name", node.getName());
                yield obj;
            }
        };
    }

    public static JsonArray formatMethodNodeCandidates(List<MethodNode> methods) {
        JsonArray arr = new JsonArray();
        for (MethodNode mth : methods) {
            MethodInfo info = mth.getMethodInfo();
            JsonObject item = new JsonObject();
            item.addProperty("name", mth.getAlias());
            item.addProperty("raw_name", info.getName());
            item.addProperty("short_id", info.getShortId());
            item.addProperty("signature", info.makeSignature(true));
            item.addProperty("access_flags", mth.getAccessFlags().makeString(true).trim());
            arr.add(item);
        }
        return arr;
    }

    public static JsonArray formatFieldNodeCandidates(List<FieldNode> fields) {
        JsonArray arr = new JsonArray();
        for (FieldNode fld : fields) {
            FieldInfo info = fld.getFieldInfo();
            JsonObject item = new JsonObject();
            item.addProperty("name", fld.getAlias());
            item.addProperty("raw_name", info.getName());
            item.addProperty("short_id", info.getShortId());
            item.addProperty("type", String.valueOf(fld.getType()));
            item.addProperty("access_flags", fld.getAccessFlags().makeString(true).trim());
            arr.add(item);
        }
        return arr;
    }

    private static int boundedLevenshtein(String a, String b, int maxDist) {
        int lenA = a.length();
        int lenB = b.length();
        if (Math.abs(lenA - lenB) > maxDist) {
            return maxDist + 1;
        }
        int[] prev = new int[lenB + 1];
        int[] curr = new int[lenB + 1];
        for (int j = 0; j <= lenB; j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= lenA; i++) {
            curr[0] = i;
            int minRow = curr[0];
            for (int j = 1; j <= lenB; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(
                        Math.min(curr[j - 1] + 1, prev[j] + 1),
                        prev[j - 1] + cost
                );
                minRow = Math.min(minRow, curr[j]);
            }
            if (minRow > maxDist) {
                return maxDist + 1;
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[lenB];
    }

    public record ClassLookupResult(JavaClass javaClass, List<String> suggestions) {
        public static ClassLookupResult found(JavaClass cls) {
            return new ClassLookupResult(cls, List.of());
        }

        public static ClassLookupResult notFound(List<String> suggestions) {
            return new ClassLookupResult(null, suggestions);
        }

        public boolean isFound() {
            return javaClass != null;
        }
    }

    public record MethodLookupResult(JavaMethod method,
                                     boolean isAmbiguous,
                                     List<MethodNode> candidates) {
        public static MethodLookupResult found(JavaMethod method) {
            return new MethodLookupResult(method, false, List.of());
        }

        public static MethodLookupResult ambiguous(List<MethodNode> candidates) {
            return new MethodLookupResult(null, true, candidates);
        }

        public static MethodLookupResult notFound(List<MethodNode> available) {
            return new MethodLookupResult(null, false, available);
        }

        public boolean isFound() {
            return method != null;
        }
    }

    public record FieldLookupResult(JavaField field,
                                    boolean isAmbiguous,
                                    List<FieldNode> candidates) {
        public static FieldLookupResult found(JavaField field) {
            return new FieldLookupResult(field, false, List.of());
        }

        public static FieldLookupResult ambiguous(List<FieldNode> candidates) {
            return new FieldLookupResult(null, true, candidates);
        }

        public static FieldLookupResult notFound(List<FieldNode> available) {
            return new FieldLookupResult(null, false, available);
        }

        public boolean isFound() {
            return field != null;
        }
    }
}
