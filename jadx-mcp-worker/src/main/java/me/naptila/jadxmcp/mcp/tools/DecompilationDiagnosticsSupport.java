package me.naptila.jadxmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jadx.api.CommentsLevel;
import jadx.core.dex.attributes.AType;
import jadx.core.dex.attributes.IAttributeNode;
import jadx.core.dex.attributes.nodes.JadxCommentsAttr;
import jadx.core.dex.attributes.nodes.JadxError;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts structured pass, instruction-offset, and exception diagnostics from JADX AST nodes and output markers.
 */
final class DecompilationDiagnosticsSupport {
    private static final int MAX_DIAGNOSTIC_ITEMS = 25;
    private static final Pattern PASS_PATTERN = Pattern.compile("in pass:\\s*([A-Za-z0-9_$]+)");
    private static final Pattern INSN_OFFSET_PATTERN = Pattern.compile("(0x[0-9A-Fa-f]{2,8})");
    private static final Pattern INLINE_DIAG_PATTERN = Pattern.compile(
            "/\\*\\s*JADX\\s+(ERROR|WARN|WARNING):\\s*(.*?)(?:\\*/|$)",
            Pattern.DOTALL
    );

    private DecompilationDiagnosticsSupport() {
    }

    static DiagnosticsSummary collect(IAttributeNode node, String emittedSource) {
        JsonArray items = new JsonArray();
        Set<String> dedup = new LinkedHashSet<>();
        int errorCount = 0;
        int warnCount = 0;

        if (node != null) {
            List<JadxError> errors = node.getAll(AType.JADX_ERROR);
            if (errors != null) {
                for (JadxError err : errors) {
                    if (err == null) {
                        continue;
                    }
                    String msg = normalize(err.getError());
                    String cause = formatCause(err.getCause());
                    String combined = msg + (cause != null ? " | " + cause : "");
                    if (dedup.add("ERR:" + combined)) {
                        errorCount++;
                        if (items.size() < MAX_DIAGNOSTIC_ITEMS) {
                            items.add(buildItem("ERROR", msg, cause, combined));
                        }
                    }
                }
            }

            JadxCommentsAttr commentsAttr = node.get(AType.JADX_COMMENTS);
            if (commentsAttr != null) {
                List<String> formatted = commentsAttr.formatAndFilter(CommentsLevel.WARN);
                if (formatted != null) {
                    for (String comment : formatted) {
                        String clean = stripCommentDelimiters(comment);
                        if (clean.isEmpty()) {
                            continue;
                        }
                        String level = clean.contains("ERROR") ? "ERROR" : "WARN";
                        if (dedup.add(level + ":" + clean)) {
                            if ("ERROR".equals(level)) {
                                errorCount++;
                            } else {
                                warnCount++;
                            }
                            if (items.size() < MAX_DIAGNOSTIC_ITEMS) {
                                items.add(buildItem(level, clean, extractInlineCause(clean), clean));
                            }
                        }
                    }
                }
            }
        }

        if (emittedSource != null && !emittedSource.isEmpty()) {
            Matcher matcher = INLINE_DIAG_PATTERN.matcher(emittedSource);
            while (matcher.find()) {
                String rawLevel = matcher.group(1);
                String level = "ERROR".equalsIgnoreCase(rawLevel) ? "ERROR" : "WARN";
                String body = normalize(matcher.group(2));
                if (body.isEmpty()) {
                    continue;
                }
                if (dedup.add(level + ":" + body)) {
                    if ("ERROR".equals(level)) {
                        errorCount++;
                    } else {
                        warnCount++;
                    }
                    if (items.size() < MAX_DIAGNOSTIC_ITEMS) {
                        items.add(buildItem(level, body, extractInlineCause(body), body));
                    }
                }
            }
        }

        boolean hasStubMarkers = emittedSource != null && (
                emittedSource.contains("Method not decompiled:")
                        || emittedSource.contains("Method dump skipped, instructions count:")
                        || emittedSource.contains("Failed to decode insn:")
        );

        return new DiagnosticsSummary(items, errorCount, warnCount, dedup.size() > items.size(), hasStubMarkers);
    }

    private static JsonObject buildItem(String level, String message, String cause, String searchCorpus) {
        JsonObject obj = new JsonObject();
        obj.addProperty("level", level);

        String pass = matchFirst(PASS_PATTERN, searchCorpus);
        if (pass != null) {
            obj.addProperty("pass", pass);
        } else {
            obj.add("pass", JsonNull.INSTANCE);
        }

        String offset = matchFirst(INSN_OFFSET_PATTERN, searchCorpus);
        if (offset != null) {
            obj.addProperty("insn_offset", offset);
        } else {
            obj.add("insn_offset", JsonNull.INSTANCE);
        }

        obj.addProperty("message", bound(message, 400));
        if (cause != null && !cause.isBlank()) {
            obj.addProperty("cause", bound(cause, 400));
        } else {
            obj.add("cause", JsonNull.INSTANCE);
        }
        return obj;
    }

    private static String matchFirst(Pattern pattern, String text) {
        if (text == null) {
            return null;
        }
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String formatCause(Throwable cause) {
        if (cause == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        Throwable cursor = cause;
        int depth = 0;
        while (cursor != null && depth < 4) {
            String msg = cursor.getMessage();
            String part = cursor.getClass().getSimpleName()
                    + (msg != null && !msg.isBlank() ? ": " + normalize(msg) : "");
            if (!sb.isEmpty()) {
                sb.append(" <- ");
            }
            sb.append(part);
            cursor = cursor.getCause();
            depth++;
        }
        return sb.toString();
    }

    private static String extractInlineCause(String text) {
        int idx = text.indexOf("Caused by:");
        if (idx >= 0) {
            return text.substring(idx + "Caused by:".length()).trim();
        }
        int errIdx = text.indexOf("error:");
        if (errIdx >= 0) {
            return text.substring(errIdx + "error:".length()).trim();
        }
        return null;
    }

    private static String stripCommentDelimiters(String text) {
        if (text == null) {
            return "";
        }
        String cleaned = text.replace("/*", "").replace("*/", "");
        return normalize(cleaned);
    }

    private static String normalize(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").strip();
    }

    private static String bound(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen);
    }

    record DiagnosticsSummary(
            JsonArray diagnostics,
            int errorCount,
            int warningCount,
            boolean diagnosticsTruncated,
            boolean hasStubOrSkippedDump
    ) {
        boolean hasFailures() {
            return errorCount > 0 || hasStubOrSkippedDump;
        }
    }
}
