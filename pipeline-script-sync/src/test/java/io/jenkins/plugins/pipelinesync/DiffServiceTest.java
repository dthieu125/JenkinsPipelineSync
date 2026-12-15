package io.jenkins.plugins.pipelinesync;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.greaterThan;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.github.difflib.text.DiffRow;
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
    public void sideBySideRowsEscapeHtml() {
        List<DiffRow> rows = DiffService.sideBySide(
                "echo '<b>bold</b>'",
                "echo '<b>bold</b> and more'");
        assertThat(rows.size(), greaterThan(0));
        boolean foundEscaped = false;
        for (DiffRow row : rows) {
            if (row.getOldLine().contains("&lt;b&gt;")) {
                foundEscaped = true;
            }
            if (row.getNewLine().contains("diff-add")) {
                foundEscaped = true;
            }
        }
        assertTrue("expected escaped HTML or diff highlighting spans", foundEscaped);
    }

    @Test
    public void identicalTextsProduceNoDeltas() {
        String text = join("pipeline {", "  agent any", "}");
        List<String> diff = DiffService.unifiedDiff(text, text, 3);
        assertEquals(2, diff.size()); // only the --- / +++ header
    }
}
