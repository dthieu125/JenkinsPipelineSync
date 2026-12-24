package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public class ScopeMatcherTest {

    @Test
    public void emptyOrStarScopeAllowsAllJobs() {
        assertTrue(ScopeMatcher.allows(null, "team-a/job"));
        assertTrue(ScopeMatcher.allows(Collections.<String>emptyList(), "team-a/job"));
        assertTrue(ScopeMatcher.allows(Arrays.asList("*"), "team-a/job"));
        assertFalse(ScopeMatcher.isRestricted(Collections.<String>emptyList()));
        assertFalse(ScopeMatcher.isRestricted(Arrays.asList("*")));
    }

    @Test
    public void folderPatternMatchesFolderAndDescendants() {
        java.util.List<String> scopes = ScopeMatcher.parse("team-a");
        assertTrue(ScopeMatcher.allows(scopes, "team-a"));
        assertTrue(ScopeMatcher.allows(scopes, "team-a/job"));
        assertTrue(ScopeMatcher.allows(scopes, "team-a/sub/job"));
        assertFalse(ScopeMatcher.allows(scopes, "team-ab/job"));
        assertFalse(ScopeMatcher.allows(scopes, "other/job"));
    }

    @Test
    public void singleAndRecursiveFolderWildcards() {
        java.util.List<String> single = ScopeMatcher.parse("team-a/*");
        assertTrue(ScopeMatcher.allows(single, "team-a/job"));
        assertFalse(ScopeMatcher.allows(single, "team-a/sub/job"));
        assertFalse(ScopeMatcher.allows(single, "team-a"));
        java.util.List<String> deep = ScopeMatcher.parse("team-a/**");
        assertTrue(ScopeMatcher.allows(deep, "team-a/sub/job"));
        assertTrue(ScopeMatcher.allows(deep, "team-a/job"));
        assertFalse(ScopeMatcher.allows(deep, "team-a"));
    }

    @Test
    public void globPatternsAndCommaParsing() {
        java.util.List<String> scopes = ScopeMatcher.parse("release-*-job, shared/job, team-?/main");
        assertTrue(ScopeMatcher.allows(scopes, "release-1-job"));
        assertFalse(ScopeMatcher.allows(scopes, "release-a/b-job"));
        assertTrue(ScopeMatcher.allows(scopes, "shared/job"));
        // Plain names also cover descendants so a folder pattern works without a wildcard.
        assertTrue(ScopeMatcher.allows(scopes, "shared/job/child"));
        assertTrue(ScopeMatcher.allows(scopes, "team-a/main"));
        assertFalse(ScopeMatcher.allows(scopes, "team-ab/main"));
        assertEquals("release-*-job, shared/job, team-?/main", ScopeMatcher.display(scopes));
    }

    @Test
    public void validationRejectsBadPatterns() {
        try {
            ScopeMatcher.parse("bad\\pattern");
            org.junit.Assert.fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("separators"));
        }
        try {
            ScopeMatcher.parse("/leading");
            org.junit.Assert.fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        try {
            ScopeMatcher.parse("line\nbreak");
            org.junit.Assert.fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    @Test
    public void editableStringOmitsLegacyStar() {
        assertEquals("", ScopeMatcher.toEditableString(Collections.<String>emptyList()));
        assertEquals("", ScopeMatcher.toEditableString(Arrays.asList("*")));
        assertEquals("team-a/*, shared/job", ScopeMatcher.toEditableString(
                ScopeMatcher.parse("team-a/*, shared/job")));
    }
}
