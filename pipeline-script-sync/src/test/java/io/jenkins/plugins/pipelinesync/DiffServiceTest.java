package io.jenkins.plugins.pipelinesync;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.greaterThan;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

/**
 * Pure unit tests for the diff engine (no Jenkins runtime required).
 */
public class DiffServiceTest {

    private static String join(String... lines) {
        return String.join("\n", lines);
    }

    @Test
    public void splitLinesNormalizesCrlf() {
        List<String> lines = DiffService.splitLines("a\r\nb\rc\n");
        assertEquals(java.util.Arrays.asList("a", "b", "c"), lines);
    }

    @Test
    public void unifiedDiffShowsAddedAndRemovedLines() {
        String old = join(
                "pipeline {",
                "  agent any",
                "  stages {",
                "    stage('Build') {",
                "      steps {",
                "        echo 'old version'",
                "      }",
                "    }",
                "  }",
                "}");
        String newS = join(
                "pipeline {",
                "  agent any",
                "  stages {",
                "    stage('Build') {",
                "      steps {",
                "        echo 'new version'",
                "      }",
                "    }",
                "  }",
                "}");
        List<String> diff = DiffService.unifiedDiff(old, newS, 3);
        assertNotNull(diff);
        assertThat(diff, hasItem("-        echo 'old version'"));
        assertThat(diff, hasItem("+        echo 'new version'"));
        assertTrue(diff.get(0).startsWith("---"));
        boolean hasHunkHeader = false;
        for (String line : diff) {
            if (line.startsWith("@@")) {
                hasHunkHeader = true;
            }
        }
        assertTrue("expected @@ hunk header", hasHunkHeader);
    }

    @Test
    public void sideBySidePreservesRawTextAndMarksChangedSegments() {
        List<DiffService.SideBySideRow> rows = DiffService.sideBySide(
                "echo '<b>bold</b>'",
                "echo '<b>bold</b> and more'");
        assertThat(rows.size(), greaterThan(0));
        boolean foundRaw = false;
        boolean foundChanged = false;
        for (DiffService.SideBySideRow row : rows) {
            for (DiffService.Segment seg : row.getNewSegments()) {
                if (seg.getText().contains("<b>bold</b>")) {
                    foundRaw = true;
                }
                if (seg.isChanged()) {
                    foundChanged = true;
                }
            }
        }
        assertTrue("expected raw (unescaped) source text in segments", foundRaw);
        assertTrue("expected inline changed segments", foundChanged);
    }

    @Test
    public void sideBySideDoesNotInjectHtmlAndEscapesOnceInView() {
        List<DiffService.SideBySideRow> rows = DiffService.sideBySide(
                "echo '<script>alert(1)</script>'",
                "echo '<script>alert(2)</script>'");
        for (DiffService.SideBySideRow row : rows) {
            for (DiffService.Segment seg : row.getOldSegments()) {
                assertFalse(seg.getText().contains("<span"));
                assertFalse(seg.getText().contains("&lt;"));
            }
            for (DiffService.Segment seg : row.getNewSegments()) {
                assertFalse(seg.getText().contains("<span"));
                assertFalse(seg.getText().contains("&lt;"));
            }
        }
        assertEquals("&lt;script&gt;alert(1)&lt;/script&gt;", DiffService.esc("<script>alert(1)</script>"));
    }

    @Test
    public void unifiedDiffHandlesDeletingAllContent() {
        List<String> diff = DiffService.unifiedDiff(join("a", "b", "c"), "", 3);
        assertTrue(diff.get(0).startsWith("---"));
        assertThat(diff, hasItem("-a"));
        assertThat(diff, hasItem("-b"));
        assertThat(diff, hasItem("-c"));
        assertTrue(diff.stream().anyMatch(l -> l.startsWith("@@")));
    }

    @Test
    public void unifiedDiffHandlesAddingToEmptyFile() {
        List<String> diff = DiffService.unifiedDiff("", join("a", "b"), 3);
        assertThat(diff, hasItem("+a"));
        assertThat(diff, hasItem("+b"));
        assertTrue(diff.stream().anyMatch(l -> l.startsWith("@@")));
    }

    @Test
    public void unifiedDiffHandlesSingleLineAndLastLineChanges() {
        List<String> replaceSingle = DiffService.unifiedDiff("old", "new", 3);
        assertThat(replaceSingle, hasItem("-old"));
        assertThat(replaceSingle, hasItem("+new"));
        assertTrue(replaceSingle.stream().anyMatch(l -> l.startsWith("@@")));

        List<String> removeLast = DiffService.unifiedDiff(join("a", "b"), "a", 3);
        assertThat(removeLast, hasItem("-b"));

        List<String> addLast = DiffService.unifiedDiff("a", join("a", "b"), 3);
        assertThat(addLast, hasItem("+b"));
    }

    @Test
    public void unifiedDiffTreatsCrlfAndLfAsEquivalent() {
        List<String> diff = DiffService.unifiedDiff("a\r\nb\r\n", "a\nb\n", 3);
        assertEquals(2, diff.size()); // only the --- / +++ header
    }

    @Test
    public void identicalTextsProduceNoDeltas() {
        String text = join("pipeline {", "  agent any", "}");
        List<String> diff = DiffService.unifiedDiff(text, text, 3);
        assertEquals(2, diff.size()); // only the --- / +++ header
    }
}
