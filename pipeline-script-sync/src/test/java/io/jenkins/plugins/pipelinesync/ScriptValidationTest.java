package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class ScriptValidationTest {
    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String VALID_DECLARATIVE =
            "pipeline {\n  agent any\n  stages {\n    stage('a') {\n      steps {\n        echo 'ok'\n      }\n    }\n  }\n}\n";
    private static final String VALID_SCRIPTED = "node {\n  echo 'ok'\n}\n";

    @Test
    public void validScriptedGroovyPasses() {
        ScriptValidator.Result result = ScriptValidator.validate(VALID_SCRIPTED);
        assertTrue(result.getErrors().toString(), result.isValid());
        assertFalse(result.isDeclarative());
    }

    @Test
    public void syntaxErrorReportsLineColumnAndMessage() {
        ScriptValidator.Result result = ScriptValidator.validate("node {\n  echo 'oops'\n");
        assertFalse(result.isValid());
        assertFalse(result.getErrors().isEmpty());
        ScriptValidator.ValidationError err = result.getErrors().get(0);
        assertEquals("groovy-cps", err.getSource());
        assertTrue(!err.getMessage().isEmpty());
        assertTrue(result.getErrors().toString(), err.getLine() >= 1);
    }

    @Test
    public void validDeclarativeScriptUsesDeclarativeValidator() {
        ScriptValidator.Result result = ScriptValidator.validate(VALID_DECLARATIVE);
        assertTrue(result.getErrors().toString(), result.isValid());
        assertTrue(result.isDeclarative());
    }

    @Test
    public void invalidDeclarativeScriptFailsModelValidation() {
        ScriptValidator.Result result = ScriptValidator.validate("pipeline {\n  agent any\n}\n");
        assertFalse(result.isValid());
        assertTrue(result.isDeclarative());
        assertFalse(result.getErrors().isEmpty());
        assertEquals("declarative", result.getErrors().get(0).getSource());
    }

    @Test
    public void missingDeclarativePluginFailsClosedOnlyForDeclarative() {
        ScriptValidator.Result declarative = ScriptValidator.validate(VALID_DECLARATIVE, false);
        assertFalse(declarative.isValid());
        assertTrue(declarative.getErrors().get(0).getMessage().contains("pipeline-model-definition"));

        ScriptValidator.Result scripted = ScriptValidator.validate(VALID_SCRIPTED, false);
        assertTrue(scripted.getErrors().toString(), scripted.isValid());
    }

    @Test
    public void pipelineWordInCommentOrStringIsNotDeclarative() {
        assertFalse(ScriptValidator.isDeclarative("// pipeline { }\necho 'pipeline {}'\n"));
        assertTrue(ScriptValidator.isDeclarative("pipeline { agent any }\n"));
    }
}
