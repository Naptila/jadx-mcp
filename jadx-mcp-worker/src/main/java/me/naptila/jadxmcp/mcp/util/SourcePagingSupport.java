package me.naptila.jadxmcp.mcp.util;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Shared line- and character-bounded pagination for decompiled Java and disassembly text.
 */
public final class SourcePagingSupport {
    public static final int DEFAULT_MAX_CHARS = 200_000;
    public static final int MAX_ALLOWED_CHARS = 2_000_000;
    public static final int MAX_ALLOWED_LINES = 100_000;

    private SourcePagingSupport() {
    }

    public static void addSchemaProperties(Map<String, JsonObject> props) {
        props.put("start_line", JsonSchemas.integer(
                1,
                10_000_000,
                1,
                "1-based starting line number for paginated source/assembly reads."
        ));
        props.put("max_lines", JsonSchemas.optionalInteger(
                1,
                MAX_ALLOWED_LINES,
                "Optional maximum number of lines to return from start_line."
        ));
        props.put("max_chars", JsonSchemas.integer(
                64,
                MAX_ALLOWED_CHARS,
                DEFAULT_MAX_CHARS,
                "Maximum characters to return in this page (use next_line to fetch subsequent pages)."
        ));
    }

    public static PageRequest parse(JsonObject arguments) {
        int startLine = ToolArguments.integer(arguments, "start_line", 1, 1, 10_000_000);
        Integer maxLines = ToolArguments.optionalInteger(arguments, "max_lines", 1, MAX_ALLOWED_LINES);
        int maxChars = ToolArguments.integer(arguments, "max_chars", DEFAULT_MAX_CHARS, 64, MAX_ALLOWED_CHARS);
        return new PageRequest(startLine, maxLines, maxChars);
    }

    public static PageSlice paginate(String fullText, PageRequest request) {
        String safe = fullText == null ? "" : fullText;
        if (safe.isEmpty()) {
            return new PageSlice("", 0, 0, 1, 0, 0, 0, false, null);
        }

        List<Integer> lineStarts = computeLineStarts(safe);
        int totalLines = lineStarts.size();
        int totalChars = safe.length();

        if (request.startLine() > totalLines) {
            return new PageSlice("", totalLines, totalChars, request.startLine(), totalLines, 0, 0, false, null);
        }

        int startIdx = request.startLine() - 1;
        int startCharOffset = lineStarts.get(startIdx);
        int lineBoundIdx = request.maxLines() != null
                ? Math.min(totalLines, startIdx + request.maxLines())
                : totalLines;

        int endIdxExclusive = startIdx;
        int accumulatedChars = 0;
        for (int i = startIdx; i < lineBoundIdx; i++) {
            int lineStart = lineStarts.get(i);
            int lineEnd = (i + 1 < totalLines) ? lineStarts.get(i + 1) : totalChars;
            int lineLen = lineEnd - lineStart;
            if (i > startIdx && accumulatedChars + lineLen > request.maxChars()) {
                break;
            }
            accumulatedChars += lineLen;
            endIdxExclusive = i + 1;
            if (accumulatedChars >= request.maxChars()) {
                break;
            }
        }

        int endCharOffset = (endIdxExclusive < totalLines)
                ? lineStarts.get(endIdxExclusive)
                : totalChars;
        boolean charClippedSingleLine = false;
        if (endCharOffset - startCharOffset > request.maxChars()) {
            endCharOffset = startCharOffset + request.maxChars();
            charClippedSingleLine = true;
        }

        String slice = safe.substring(startCharOffset, endCharOffset);
        if (slice.endsWith("\n") && endIdxExclusive < totalLines) {
            slice = slice.substring(0, slice.length() - 1);
            if (slice.endsWith("\r")) {
                slice = slice.substring(0, slice.length() - 1);
            }
        }

        int returnedLines = endIdxExclusive - startIdx;
        int endLine = startIdx + returnedLines;
        boolean hasMore = endIdxExclusive < totalLines || charClippedSingleLine;
        boolean truncated = request.startLine() > 1 || hasMore;
        Integer nextLine;
        if (endIdxExclusive < totalLines) {
            nextLine = Integer.valueOf(endIdxExclusive + 1);
        } else if (charClippedSingleLine) {
            nextLine = Integer.valueOf(endLine);
        } else {
            nextLine = null;
        }

        return new PageSlice(
                slice,
                totalLines,
                totalChars,
                request.startLine(),
                endLine,
                returnedLines,
                slice.length(),
                hasMore || truncated,
                nextLine
        );
    }

    public static void applyMetadata(JsonObject target, PageSlice page, String fullSha256) {
        target.addProperty("line_count", page.totalLines());
        target.addProperty("total_lines", page.totalLines());
        target.addProperty("char_count", page.totalChars());
        target.addProperty("total_chars", page.totalChars());
        target.addProperty("start_line", page.startLine());
        target.addProperty("end_line", page.endLine());
        target.addProperty("returned_lines", page.returnedLines());
        target.addProperty("returned_chars", page.returnedChars());
        boolean hasMore = page.nextLine() != null;
        target.addProperty("has_more", hasMore);
        target.addProperty("truncated", page.truncated());
        if (page.nextLine() != null) {
            target.addProperty("next_line", page.nextLine());
        } else {
            target.add("next_line", JsonNull.INSTANCE);
        }
        target.addProperty("sha256", fullSha256);
        target.addProperty("sha256_scope", "full_content");
        if (page.truncated()) {
            target.addProperty("page_sha256", Hashing.sha256(page.text()));
        }
    }

    private static List<Integer> computeLineStarts(String text) {
        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        int len = text.length();
        for (int i = 0; i < len; i++) {
            if (text.charAt(i) == '\n' && i + 1 < len) {
                starts.add(i + 1);
            }
        }
        return starts;
    }

    public record PageRequest(int startLine, Integer maxLines, int maxChars) {
        public boolean isFullFirstPage() {
            return startLine == 1 && maxLines == null;
        }
    }

    public record PageSlice(
            String text,
            int totalLines,
            int totalChars,
            int startLine,
            int endLine,
            int returnedLines,
            int returnedChars,
            boolean truncated,
            Integer nextLine
    ) {}
}
