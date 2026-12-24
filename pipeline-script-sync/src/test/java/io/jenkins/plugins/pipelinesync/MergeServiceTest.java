package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public class MergeServiceTest {

    private static final String BASE = "pipeline {\n  agent any\n  stages {\n    stage('a') { steps { echo 'one' } }\n    stage('b') { steps { echo 'two' } }\n  }\n}\n";

    @Test
    public void nonOverlappingChangesCombineCleanly() {
        String local = BASE.replace("echo 'one'", "echo 'ONE'");
        String remote = BASE.replace("echo 'two'", "echo 'TWO'");
        MergeService.Result result = MergeService.merge(BASE, local, remote);
        assertFalse(result.hasConflicts());
        assertEquals(BASE.replace("echo 'one'", "echo 'ONE'").replace("echo 'two'", "echo 'TWO'"),
                result.getMerged());
    }

    @Test
    public void identicalOverlappingChangesApplyOnce() {
        String changed = BASE.replace("echo 'one'", "echo 'SAME'");
        MergeService.Result result = MergeService.merge(BASE, changed, changed);
        assertFalse(result.hasConflicts());
        assertEquals(changed, result.getMerged());
    }

    @Test
    public void conflictingChangeCanResolveToEverySide() {
        String local = BASE.replace("echo 'one'", "echo 'local'");
        String remote = BASE.replace("echo 'one'", "echo 'remote'");
        MergeService.Result result = MergeService.merge(BASE, local, remote);
        assertTrue(result.hasConflicts());
        assertEquals(1, result.getConflicts().size());
        assertEquals(local, result.render(Collections.singletonList("local")));
        assertEquals(remote, result.render(Collections.singletonList("remote")));
        assertEquals(BASE, result.render(Collections.singletonList("base")));
        assertEquals(BASE.replace("echo 'one'", "echo 'local'\n    stage('x') { steps { echo 'remote' } }")
                        .contains("remote"),
                result.render(Collections.singletonList("both")).contains("echo 'local'")
                        && result.render(Collections.singletonList("both")).contains("echo 'remote'"));
        assertEquals("local", result.getMerged().contains("echo 'local'") ? "local" : "other");
        assertEquals(local, result.getMerged());
    }

    @Test
    public void unchangedRemoteKeepsLocalAndBaseRemoteKeepsLocal() {
        String local = BASE.replace("echo 'two'", "echo 'two-local'");
        MergeService.Result sameBase = MergeService.merge(BASE, local, BASE);
        assertFalse(sameBase.hasConflicts());
        assertEquals(local, sameBase.getMerged());
        MergeService.Result noLocalChange = MergeService.merge(BASE, BASE, BASE.replace("echo 'one'", "echo 'remote'"));
        assertFalse(noLocalChange.hasConflicts());
        assertEquals(BASE.replace("echo 'one'", "echo 'remote'"), noLocalChange.getMerged());
    }

    @Test
    public void samePointInsertionsConflictAndBothKeepsBoth() {
        String local = BASE.replace("  agent any\n", "  agent any\n  // local\n");
        String remote = BASE.replace("  agent any\n", "  agent any\n  // remote\n");
        MergeService.Result result = MergeService.merge(BASE, local, remote);
        assertTrue(result.hasConflicts());
        String both = result.render(Collections.singletonList("both"));
        assertTrue(both.indexOf("// local") >= 0);
        assertTrue(both.indexOf("// remote") > both.indexOf("// local"));
    }

    @Test
    public void oneSidedInsertionDoesNotConflict() {
        String local = "new line\n" + BASE;
        MergeService.Result result = MergeService.merge(BASE, local, BASE);
        assertFalse(result.hasConflicts());
        assertEquals(local, result.getMerged());
    }

    @Test
    public void choiceValidation() {
        assertTrue(MergeService.isValidChoice("remote"));
        assertFalse(MergeService.isValidChoice("bogus"));
        try {
            MergeService.normalizeChoice(null);
        } catch (IllegalArgumentException unexpected) {
            org.junit.Assert.fail("null defaults to local");
        }
    }

    @Test
    public void trailingNewlinePreserved() {
        String base = "a\nb\n";
        String local = "a\nb-local\n";
        String remote = "a\nb-remote\n";
        MergeService.Result result = MergeService.merge(base, local, remote);
        assertTrue(result.hasConflicts());
        assertEquals(local, result.render(Arrays.asList("local")));
    }
}
