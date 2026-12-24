package io.jenkins.plugins.pipelinesync;

import com.github.difflib.DiffUtils;
import com.github.difflib.patch.AbstractDelta;
import com.github.difflib.patch.Patch;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Line-based three-way merge (diff3) over base/local/remote scripts.
 *
 * <p>Non-overlapping changes from both sides are combined, identical
 * overlapping changes are applied once, and conflicting overlapping edits are
 * reported as conflict chunks that can be resolved with local, remote, both or
 * base content.</p>
 */
public final class MergeService {

    private MergeService() {
    }

    public static final String CHOICE_LOCAL = "local";
    public static final String CHOICE_REMOTE = "remote";
    public static final String CHOICE_BOTH = "both";
    public static final String CHOICE_BASE = "base";

    /** A changed region in merged output coordinates of the base file. */
    public static final class Chunk {
        final int baseStart;
        final int baseEnd;
        final List<String> baseLines;
        final List<String> localLines;
        final List<String> remoteLines;
        final boolean conflict;

        Chunk(int baseStart, int baseEnd, List<String> baseLines,
              List<String> localLines, List<String> remoteLines, boolean conflict) {
            this.baseStart = baseStart;
            this.baseEnd = baseEnd;
            this.baseLines = baseLines;
            this.localLines = localLines;
            this.remoteLines = remoteLines;
            this.conflict = conflict;
        }

        public int getBaseStart() { return baseStart; }
        public int getBaseEnd() { return baseEnd; }
        public List<String> getBaseLines() { return baseLines; }
        public List<String> getLocalLines() { return localLines; }
        public List<String> getRemoteLines() { return remoteLines; }
        public boolean isConflict() { return conflict; }
    }

    public static final class Conflict {
        private final int index;
        private final Chunk chunk;

        Conflict(int index, Chunk chunk) {
            this.index = index;
            this.chunk = chunk;
        }

        public int getIndex() { return index; }
        /** 1-based conflict number for display. */
        public int getNumber() { return index + 1; }
        public int getBaseStartLine() { return chunk.baseStart + 1; }
        public int getBaseEndLine() { return chunk.baseEnd; }
        public List<String> getBaseLines() { return chunk.baseLines; }
        public List<String> getLocalLines() { return chunk.localLines; }
        public List<String> getRemoteLines() { return chunk.remoteLines; }
        public String getBaseText() { return String.join("\n", chunk.baseLines); }
        public String getLocalText() { return String.join("\n", chunk.localLines); }
        public String getRemoteText() { return String.join("\n", chunk.remoteLines); }
    }

    public static final class Result {
        private final List<String> baseLines;
        private final List<Chunk> chunks;
        private final List<Conflict> conflicts;

        Result(List<String> baseLines, List<Chunk> chunks) {
            this.baseLines = baseLines;
            this.chunks = chunks;
            List<Conflict> found = new ArrayList<>();
            for (Chunk chunk : chunks) {
                if (chunk.conflict) {
                    found.add(new Conflict(found.size(), chunk));
                }
            }
            this.conflicts = Collections.unmodifiableList(found);
        }

        public List<Conflict> getConflicts() {
            return conflicts;
        }

        public boolean hasConflicts() {
            return !conflicts.isEmpty();
        }

        /** Default merge output: local version wins in unresolved conflicts. */
        public String getMerged() {
            return render(Collections.<String>emptyList());
        }

        /**
         * Renders the merged script. {@code choices} supplies one value per
         * conflict ({@code local}, {@code remote}, {@code both}, {@code base});
         * missing values default to {@code local}.
         */
        public String render(List<String> choices) {
            List<String> out = new ArrayList<>();
            int cursor = 0;
            int conflictIndex = 0;
            for (Chunk chunk : chunks) {
                while (cursor < chunk.baseStart && cursor < baseLines.size()) {
                    out.add(baseLines.get(cursor++));
                }
                if (!chunk.conflict) {
                    out.addAll(chunk.localLines);
                } else {
                    String choice = choices != null && conflictIndex < choices.size()
                            ? normalizeChoice(choices.get(conflictIndex)) : CHOICE_LOCAL;
                    switch (choice) {
                        case CHOICE_REMOTE:
                            out.addAll(chunk.remoteLines);
                            break;
                        case CHOICE_BOTH:
                            out.addAll(chunk.localLines);
                            out.addAll(chunk.remoteLines);
                            break;
                        case CHOICE_BASE:
                            out.addAll(chunk.baseLines);
                            break;
                        case CHOICE_LOCAL:
                        default:
                            out.addAll(chunk.localLines);
                            break;
                    }
                    conflictIndex++;
                }
                cursor = chunk.baseEnd;
            }
            while (cursor < baseLines.size()) {
                out.add(baseLines.get(cursor++));
            }
            return String.join("\n", out);
        }
    }

    public static String normalizeChoice(String choice) {
        if (choice == null) {
            return CHOICE_LOCAL;
        }
        String value = choice.trim().toLowerCase(Locale.ROOT);
        switch (value) {
            case CHOICE_REMOTE:
            case CHOICE_BOTH:
            case CHOICE_BASE:
            case CHOICE_LOCAL:
                return value;
            default:
                throw new IllegalArgumentException("invalid merge resolution: " + choice
                        + " (expected local, remote, both or base)");
        }
    }

    public static boolean isValidChoice(String choice) {
        try {
            normalizeChoice(choice);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static Result merge(String base, String local, String remote) {
        String safeBase = base == null ? "" : base;
        String safeLocal = local == null ? "" : local;
        String safeRemote = remote == null ? "" : remote;
        List<String> baseLines = splitLines(safeBase);
        List<String> localLines = splitLines(safeLocal);
        List<String> remoteLines = splitLines(safeRemote);
        if (safeLocal.equals(safeRemote)) {
            if (safeBase.equals(safeLocal)) {
                return new Result(baseLines, Collections.<Chunk>emptyList());
            }
            if (baseLines.isEmpty() && localLines.isEmpty()) {
                return new Result(baseLines, Collections.<Chunk>emptyList());
            }
            if (baseLines.isEmpty()) {
                Chunk insert = new Chunk(0, 0, new ArrayList<String>(),
                        new ArrayList<>(localLines), new ArrayList<>(localLines), false);
                return new Result(baseLines, Collections.singletonList(insert));
            }
            // Both sides made the same edit: apply once relative to base so
            // unchanged base content outside the edit is preserved.
            List<Hunk> both = hunks(baseLines, localLines);
            List<Chunk> chunks = new ArrayList<>();
            for (Hunk h : both) {
                List<String> lines = new ArrayList<>(h.lines);
                chunks.add(new Chunk(h.start, h.end,
                        new ArrayList<>(baseLines.subList(h.start, h.end)), lines, lines, false));
            }
            return new Result(baseLines, chunks);
        }
        if (safeBase.equals(safeLocal)) {
            List<String> remoteAll = new ArrayList<>(remoteLines);
            Chunk whole = new Chunk(0, baseLines.size(), new ArrayList<>(baseLines),
                    remoteAll, remoteAll, false);
            return new Result(baseLines, Collections.singletonList(whole));
        }
        if (safeBase.equals(safeRemote)) {
            List<String> localAll = new ArrayList<>(localLines);
            Chunk whole = new Chunk(0, baseLines.size(), new ArrayList<>(baseLines),
                    localAll, localAll, false);
            return new Result(baseLines, Collections.singletonList(whole));
        }

        List<Hunk> localHunks = hunks(baseLines, localLines);
        List<Hunk> remoteHunks = hunks(baseLines, remoteLines);
        List<Chunk> chunks = new ArrayList<>();
        int li = 0;
        int ri = 0;
        while (li < localHunks.size() || ri < remoteHunks.size()) {
            int nextL = li < localHunks.size() ? localHunks.get(li).start : Integer.MAX_VALUE;
            int nextR = ri < remoteHunks.size() ? remoteHunks.get(ri).start : Integer.MAX_VALUE;
            int gs = Math.min(nextL, nextR);
            int ge = gs;
            List<Hunk> groupL = new ArrayList<>();
            List<Hunk> groupR = new ArrayList<>();
            boolean added = true;
            while (added) {
                added = false;
                if (li < localHunks.size() && belongs(localHunks.get(li), gs, ge)) {
                    Hunk h = localHunks.get(li++);
                    groupL.add(h);
                    ge = Math.max(ge, h.end);
                    added = true;
                }
                if (ri < remoteHunks.size() && belongs(remoteHunks.get(ri), gs, ge)) {
                    Hunk h = remoteHunks.get(ri++);
                    groupR.add(h);
                    ge = Math.max(ge, h.end);
                    added = true;
                }
            }
            List<String> baseSlice = new ArrayList<>(baseLines.subList(gs, ge));
            if (!groupL.isEmpty() && groupR.isEmpty()) {
                List<String> replacement = applySide(baseLines, gs, ge, groupL);
                chunks.add(new Chunk(gs, ge, baseSlice, replacement, replacement, false));
            } else if (groupL.isEmpty() && !groupR.isEmpty()) {
                List<String> replacement = applySide(baseLines, gs, ge, groupR);
                chunks.add(new Chunk(gs, ge, baseSlice, replacement, replacement, false));
            } else {
                List<String> localReplacement = applySide(baseLines, gs, ge, groupL);
                List<String> remoteReplacement = applySide(baseLines, gs, ge, groupR);
                if (localReplacement.equals(remoteReplacement)) {
                    chunks.add(new Chunk(gs, ge, baseSlice, localReplacement, remoteReplacement, false));
                } else {
                    chunks.add(new Chunk(gs, ge, baseSlice, localReplacement, remoteReplacement, true));
                }
            }
        }
        return new Result(baseLines, chunks);
    }

    private static boolean belongs(Hunk hunk, int groupStart, int groupEnd) {
        if (groupStart == groupEnd) {
            // First hunk starts a zero-length group (pure insertion); gather
            // hunks starting at the same point, including replacements at it.
            return hunk.start == groupStart;
        }
        return hunk.start < groupEnd
                || (hunk.start == groupStart && hunk.end == groupStart);
    }

    private static List<String> applySide(List<String> baseLines, int gs, int ge, List<Hunk> hunks) {
        List<String> out = new ArrayList<>();
        int cursor = gs;
        for (Hunk h : hunks) {
            int start = Math.max(gs, Math.min(ge, h.start));
            while (cursor < start) {
                out.add(baseLines.get(cursor++));
            }
            int end = Math.max(start, Math.min(ge, h.end));
            out.addAll(h.lines);
            cursor = Math.max(cursor, end);
        }
        while (cursor < ge) {
            out.add(baseLines.get(cursor++));
        }
        return out;
    }

    private static final class Hunk {
        final int start;
        final int end;
        final List<String> lines;

        Hunk(int start, int end, List<String> lines) {
            this.start = start;
            this.end = end;
            this.lines = lines;
        }
    }

    private static List<Hunk> hunks(List<String> baseLines, List<String> sideLines) {
        Patch<String> patch = DiffUtils.diff(baseLines, sideLines);
        List<Hunk> result = new ArrayList<>();
        for (AbstractDelta<String> delta : patch.getDeltas()) {
            result.add(new Hunk(delta.getSource().getPosition(),
                    delta.getSource().getPosition() + delta.getSource().size(),
                    new ArrayList<>(delta.getTarget().getLines())));
        }
        result.sort((a, b) -> Integer.compare(a.start, b.start));
        return result;
    }

    static List<String> splitLines(String text) {
        if (text == null || text.isEmpty()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(Arrays.asList(text.split("\n", -1)));
    }
}
