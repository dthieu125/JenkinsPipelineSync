package io.jenkins.plugins.pipelinesync;

import com.github.difflib.DiffUtils;
import com.github.difflib.UnifiedDiffUtils;
import com.github.difflib.patch.AbstractDelta;
import com.github.difflib.patch.Patch;
import com.github.difflib.text.DiffRow;
import com.github.difflib.text.DiffRowGenerator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Diff computation on top of java-diff-utils: unified diffs for the API and
 * structured side-by-side rows with inline highlighting for the web UI.
 *
 * <p>Side-by-side rows carry raw text segments; Jelly's escape-by-default
 * escapes every segment exactly once. No HTML is embedded in the data.</p>
 */
public final class DiffService {

    private static final Pattern TOKEN_PATTERN = Pattern.compile("\\s+|\\S+");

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

    /** Unified diff (git-style) built with java-diff-utils. */
    public static List<String> unifiedDiff(String oldText, String newText, int contextSize) {
        List<String> oldLines = splitLines(oldText);
        List<String> newLines = splitLines(newText);
        try {
            Patch<String> patch = DiffUtils.diff(oldLines, newLines);
            List<String> diff = UnifiedDiffUtils.generateUnifiedDiff(
                    "a/Jenkinsfile", "b/local/Jenkinsfile", oldLines, patch, Math.max(1, contextSize));
            if (diff.isEmpty()) {
                return Arrays.asList("--- a/Jenkinsfile", "+++ b/local/Jenkinsfile");
            }
            return diff;
        } catch (Exception e) {
            return Arrays.asList("(diff computation failed: " + esc(e.getMessage()) + ")");
        }
    }

    /**
     * Side-by-side rows for the web UI. Lines are kept as raw text split into
     * changed/unchanged segments, so the view layer can escape exactly once.
     */
    public static List<SideBySideRow> sideBySide(String oldText, String newText) {
        DiffRowGenerator generator = DiffRowGenerator.create()
                .showInlineDiffs(false)
                .mergeOriginalRevised(false)
                .lineNormalizer(s -> s)
                .processDiffs(s -> s)
                .processEqualities(s -> s)
                .build();
        try {
            List<DiffRow> rows = generator.generateDiffRows(splitLines(oldText), splitLines(newText));
            List<SideBySideRow> result = new ArrayList<>(rows.size());
            for (DiffRow row : rows) {
                List<Segment> oldSegments;
                List<Segment> newSegments;
                switch (row.getTag()) {
                    case CHANGE:
                        InlineSegments inline = inlineSegments(row.getOldLine(), row.getNewLine());
                        oldSegments = inline.oldSegments;
                        newSegments = inline.newSegments;
                        break;
                    case DELETE:
                        oldSegments = singleSegment(row.getOldLine(), true);
                        newSegments = new ArrayList<>();
                        break;
                    case INSERT:
                        oldSegments = new ArrayList<>();
                        newSegments = singleSegment(row.getNewLine(), true);
                        break;
                    default:
                        oldSegments = singleSegment(row.getOldLine(), false);
                        newSegments = singleSegment(row.getNewLine(), false);
                        break;
                }
                result.add(new SideBySideRow(row.getTag(), oldSegments, newSegments));
            }
            return result;
        } catch (Exception e) {
            List<SideBySideRow> result = new ArrayList<>();
            result.add(new SideBySideRow(DiffRow.Tag.CHANGE,
                    singleSegment("(diff computation failed)", false),
                    singleSegment("(" + (e.getMessage() == null ? "error" : e.getMessage()) + ")", false)));
            return result;
        }
    }

    private static List<Segment> singleSegment(String text, boolean changed) {
        List<Segment> segments = new ArrayList<>();
        if (text != null && !text.isEmpty()) {
            segments.add(new Segment(text, changed));
        }
        return segments;
    }

    private static List<String> tokenize(String line) {
        List<String> tokens = new ArrayList<>();
        if (line == null || line.isEmpty()) {
            return tokens;
        }
        Matcher matcher = TOKEN_PATTERN.matcher(line);
        while (matcher.find()) {
            tokens.add(matcher.group());
        }
        return tokens;
    }

    private static InlineSegments inlineSegments(String oldLine, String newLine) {
        List<String> oldTokens = tokenize(oldLine);
        List<String> newTokens = tokenize(newLine);
        boolean[] oldChanged = new boolean[oldTokens.size()];
        boolean[] newChanged = new boolean[newTokens.size()];
        Patch<String> patch = DiffUtils.diff(oldTokens, newTokens);
        for (AbstractDelta<String> delta : patch.getDeltas()) {
            int oldPos = delta.getSource().getPosition();
            for (int i = 0; i < delta.getSource().size() && oldPos + i < oldChanged.length; i++) {
                oldChanged[oldPos + i] = true;
            }
            int newPos = delta.getTarget().getPosition();
            for (int i = 0; i < delta.getTarget().size() && newPos + i < newChanged.length; i++) {
                newChanged[newPos + i] = true;
            }
        }
        return new InlineSegments(segmentsFromTokens(oldTokens, oldChanged), segmentsFromTokens(newTokens, newChanged));
    }

    private static List<Segment> segmentsFromTokens(List<String> tokens, boolean[] changed) {
        List<Segment> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean currentChanged = false;
        for (int i = 0; i < tokens.size(); i++) {
            boolean tokenChanged = changed[i];
            if (current.length() > 0 && tokenChanged != currentChanged) {
                segments.add(new Segment(current.toString(), currentChanged));
                current.setLength(0);
            }
            currentChanged = tokenChanged;
            current.append(tokens.get(i));
        }
        if (current.length() > 0) {
            segments.add(new Segment(current.toString(), currentChanged));
        }
        return segments;
    }

    private static final class InlineSegments {
        private final List<Segment> oldSegments;
        private final List<Segment> newSegments;

        private InlineSegments(List<Segment> oldSegments, List<Segment> newSegments) {
            this.oldSegments = oldSegments;
            this.newSegments = newSegments;
        }
    }

    /** Minimal HTML escaper used for error text and legacy callers. */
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
                    if (c < 0x20 && c != '\t') {
                        sb.append(' ');
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /** One inline segment of a side-by-side cell. */
    public static final class Segment {
        private final String text;
        private final boolean changed;

        public Segment(String text, boolean changed) {
            this.text = text;
            this.changed = changed;
        }

        public String getText() {
            return text;
        }

        public boolean isChanged() {
            return changed;
        }
    }

    /** One row of the side-by-side view. */
    public static final class SideBySideRow {
        private final DiffRow.Tag tag;
        private final List<Segment> oldSegments;
        private final List<Segment> newSegments;

        public SideBySideRow(DiffRow.Tag tag, List<Segment> oldSegments, List<Segment> newSegments) {
            this.tag = tag;
            this.oldSegments = oldSegments;
            this.newSegments = newSegments;
        }

        public String getTag() {
            return tag.name();
        }

        public String getCssClass() {
            switch (tag) {
                case CHANGE:
                    return "diff-change";
                case DELETE:
                    return "diff-del-row";
                case INSERT:
                    return "diff-add-row";
                default:
                    return "diff-row";
            }
        }

        public List<Segment> getOldSegments() {
            return oldSegments;
        }

        public List<Segment> getNewSegments() {
            return newSegments;
        }
    }
}
