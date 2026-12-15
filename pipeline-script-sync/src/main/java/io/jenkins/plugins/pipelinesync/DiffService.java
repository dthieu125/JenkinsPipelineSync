package io.jenkins.plugins.pipelinesync;

import com.github.difflib.DiffUtils;
import com.github.difflib.patch.AbstractDelta;
import com.github.difflib.patch.Patch;
import com.github.difflib.text.DiffRow;
import com.github.difflib.text.DiffRowGenerator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Diff computation on top of java-diff-utils: unified diffs for the API and
 * pre-escaped side-by-side rows with inline highlighting for the web UI.
 */
public final class DiffService {

    private DiffService() {
    }

    /** Splits text into lines, normalizing CRLF/CR and dropping the trailing-newline artifact. */
    public static List<String> splitLines(String text) {
        if (text == null) {
            text = "";
        }
        String normalized = text.replace("\r\n", "\n").replace("\r", "\n");
        List<String> lines = new ArrayList<>(Arrays.asList(normalized.split("\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        return lines;
    }

    /** Unified diff (git-style) built from the patch deltas. */
    public static List<String> unifiedDiff(String oldText, String newText, int contextSize) {
        List<String> oldLines = splitLines(oldText);
        List<String> newLines = splitLines(newText);
        try {
            Patch<String> patch = DiffUtils.diff(oldLines, newLines);
            return generateUnified(oldLines, newLines, patch, Math.max(1, contextSize));
        } catch (Exception e) {
            return Arrays.asList("(diff computation failed: " + e.getMessage() + ")");
        }
    }

    /**
     * Renders a unified diff (hunks with @@ headers) from a computed patch,
     * independent of the optional UnifiedDiff module.
     */
    private static List<String> generateUnified(List<String> oldLines, List<String> newLines,
                                                 Patch<String> patch, int contextSize) {
        List<String> out = new ArrayList<>();
        out.add("--- a/Jenkinsfile");
        out.add("+++ b/local/Jenkinsfile");
        if (patch.getDeltas().isEmpty()) {
            return out;
        }
        // Group neighbouring deltas into hunks separated by more than 2*context lines.
        List<AbstractDelta<String>> deltas = patch.getDeltas();
        int i = 0;
        while (i < deltas.size()) {
            int start = i;
            int end = i;
            while (end + 1 < deltas.size()
                    && deltas.get(end + 1).getSource().getPosition()
                        - deltas.get(end).getSource().getPosition() <= 2 * contextSize + 1) {
                end++;
            }
            int hunkSrcStart = Math.max(0, deltas.get(start).getSource().getPosition() - contextSize);
            int hunkSrcEnd = Math.min(oldLines.size() - 1,
                    deltas.get(end).getSource().getPosition()
                            + Math.max(0, deltas.get(end).getSource().size() - 1) + contextSize);
            int hunkDstStart = Math.max(0, deltas.get(start).getTarget().getPosition() - contextSize);
            int hunkDstEnd = Math.min(newLines.size() - 1,
                    deltas.get(end).getTarget().getPosition()
                            + Math.max(0, deltas.get(end).getTarget().size() - 1) + contextSize);
            out.add(String.format("@@ -%d,%d +%d,%d @@",
                    hunkSrcStart + 1, hunkSrcEnd - hunkSrcStart + 1,
                    hunkDstStart + 1, hunkDstEnd - hunkDstStart + 1));
            int srcIdx = hunkSrcStart;
            int dstIdx = hunkDstStart;
            int deltaIdx = start;
            while (srcIdx <= hunkSrcEnd || dstIdx <= hunkDstEnd) {
                boolean emitted = false;
                if (deltaIdx <= end) {
                    AbstractDelta<String> delta = deltas.get(deltaIdx);
                    int dSrc = delta.getSource().getPosition();
                    int dDst = delta.getTarget().getPosition();
                    if (srcIdx < dSrc || dstIdx < dDst) {
                        // context lines before the delta
                        while (srcIdx < dSrc && srcIdx <= hunkSrcEnd) {
                            out.add(" " + oldLines.get(srcIdx));
                            srcIdx++;
                            dstIdx++;
                            emitted = true;
                        }
                    }
                    if (srcIdx == dSrc && dstIdx == dDst) {
                        for (String l : delta.getSource().getLines()) {
                            out.add("-" + l);
                        }
                        for (String l : delta.getTarget().getLines()) {
                            out.add("+" + l);
                        }
                        srcIdx += delta.getSource().size();
                        dstIdx += delta.getTarget().size();
                        deltaIdx++;
                        emitted = true;
                    }
                }
                if (!emitted) {
                    if (srcIdx <= hunkSrcEnd && srcIdx < oldLines.size()) {
                        out.add(" " + oldLines.get(srcIdx));
                        srcIdx++;
                        dstIdx++;
                    } else if (dstIdx <= hunkDstEnd && dstIdx < newLines.size()) {
                        out.add("+" + newLines.get(dstIdx));
                        dstIdx++;
                    } else {
                        break;
                    }
                }
            }
            i = end + 1;
        }
        return out;
    }

    /**
     * Side-by-side rows for the web UI. Input lines are HTML-escaped before
     * the generator injects span tags, so rows are safe to render raw.
     */
    public static List<DiffRow> sideBySide(String oldText, String newText) {
        DiffRowGenerator generator = DiffRowGenerator.create()
                .showInlineDiffs(true)
                .mergeOriginalRevised(false)
                .inlineDiffByWord(true)
                .oldTag(f -> f ? "</span>" : "<span class=\"diff-del\">")
                .newTag(f -> f ? "</span>" : "<span class=\"diff-add\">")
                .build();
        try {
            return generator.generateDiffRows(escapeAll(splitLines(oldText)), escapeAll(splitLines(newText)));
        } catch (Exception e) {
            DiffRow row = new DiffRow(DiffRow.Tag.CHANGE, "(diff computation failed)", "(" + esc(e.getMessage()) + ")");
            List<DiffRow> result = new ArrayList<>();
            result.add(row);
            return result;
        }
    }

    private static List<String> escapeAll(List<String> lines) {
        List<String> result = new ArrayList<>(lines.size());
        for (String line : lines) {
            result.add(esc(line));
        }
        return result;
    }

    /** Minimal HTML escaper (no extra dependencies). */
    public static String esc(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (char c : s.toCharArray()) {
            switch (c) {
                case '&':
                    sb.append("&amp;");
                    break;
                case '<':
                    sb.append("&lt;");
                    break;
                case '>':
                    sb.append("&gt;");
                    break;
                case '"':
                    sb.append("&quot;");
                    break;
                case '\'':
                    sb.append("&#39;");
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }
}
