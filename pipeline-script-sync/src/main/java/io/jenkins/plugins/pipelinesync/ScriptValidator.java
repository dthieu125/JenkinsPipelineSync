package io.jenkins.plugins.pipelinesync;

import groovy.lang.GroovyClassLoader;
import groovy.lang.GroovyShell;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.ast.expr.Expression;
import org.codehaus.groovy.ast.expr.MethodCallExpression;
import org.codehaus.groovy.ast.stmt.ExpressionStatement;
import org.codehaus.groovy.ast.stmt.Statement;
import org.codehaus.groovy.control.CompilationFailedException;
import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.MultipleCompilationErrorsException;
import org.codehaus.groovy.control.Phases;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.control.messages.SyntaxErrorMessage;
import org.codehaus.groovy.syntax.SyntaxException;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinitionValidator;

/** Compiles candidate pipeline scripts without executing them. */
public final class ScriptValidator {

    private static final String DECLARATIVE_PLUGIN = "pipeline-model-definition";
    private static final String DECLARATIVE_UNAVAILABLE =
            "Declarative Pipeline validation unavailable: install the Pipeline: Declarative plugin "
            + "(pipeline-model-definition) or use the admin validation override.";

    private ScriptValidator() {
    }

    public static final class ValidationError {
        private final String message;
        private final int line;
        private final int column;
        private final String source;

        public ValidationError(String message, int line, int column, String source) {
            this.message = message == null || message.isEmpty() ? "script validation failed" : message;
            this.line = Math.max(0, line);
            this.column = Math.max(0, column);
            this.source = source;
        }

        public String getMessage() {
            return message;
        }

        public int getLine() {
            return line;
        }

        public int getColumn() {
            return column;
        }

        public String getSource() {
            return source;
        }

        public JSONObject toJson() {
            return new JSONObject().element("message", message)
                    .element("line", line).element("column", column).element("source", source);
        }
    }

    public static final class Result {
        private final boolean valid;
        private final boolean declarative;
        private final List<ValidationError> errors;

        private Result(boolean valid, boolean declarative, List<ValidationError> errors) {
            this.valid = valid;
            this.declarative = declarative;
            this.errors = Collections.unmodifiableList(new ArrayList<>(errors));
        }

        public boolean isValid() {
            return valid;
        }

        public boolean isDeclarative() {
            return declarative;
        }

        public List<ValidationError> getErrors() {
            return errors;
        }

        public JSONArray errorsJson() {
            JSONArray arr = new JSONArray();
            for (ValidationError e : errors) {
                arr.add(e.toJson());
            }
            return arr;
        }

        public String summary() {
            StringBuilder sb = new StringBuilder();
            for (ValidationError e : errors) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                if (e.getLine() > 0) {
                    sb.append("line ").append(e.getLine());
                    if (e.getColumn() > 0) {
                        sb.append(":").append(e.getColumn());
                    }
                    sb.append(": ");
                }
                sb.append(e.getMessage());
            }
            return sb.length() == 0 ? "script validation failed" : sb.toString();
        }
    }

    public static Result validate(String script) {
        boolean available = jenkins.model.Jenkins.get() != null
                && jenkins.model.Jenkins.get().getPlugin(DECLARATIVE_PLUGIN) != null;
        return validate(script, available);
    }

    static Result validate(String script, boolean declarativePluginAvailable) {
        List<ValidationError> errors = new ArrayList<>();
        String compileError = compileWithCps(script, errors);
        if (compileError != null) {
            errors.add(new ValidationError(compileError, 0, 0, "groovy-cps"));
        }
        if (!errors.isEmpty()) {
            return new Result(false, false, errors);
        }
        boolean declarative = isDeclarative(script);
        if (!declarative) {
            return new Result(true, false, Collections.emptyList());
        }
        if (!declarativePluginAvailable) {
            errors.add(new ValidationError(DECLARATIVE_UNAVAILABLE, 0, 0, "declarative"));
            return new Result(false, true, errors);
        }
        validateDeclarative(script, errors);
        return new Result(errors.isEmpty(), true, errors);
    }

    /** Runs the same trusted/sandbox CPS Groovy compilation used by CpsFlowDefinition. */
    private static String compileWithCps(String script, List<ValidationError> errors) {
        try {
            Class<?> factoryClass = Class.forName("org.jenkinsci.plugins.workflow.cps.CpsGroovyShellFactory");
            Class<?> executionClass = Class.forName("org.jenkinsci.plugins.workflow.cps.CpsFlowExecution");
            Constructor<?> ctor = factoryClass.getDeclaredConstructor(executionClass);
            ctor.setAccessible(true);
            Object trustedFactory = invokeAccessible(
                    factoryClass.getMethod("forTrusted"), ctor.newInstance((Object) null));
            Object parentShell = invokeAccessible(factoryClass.getMethod("build"), trustedFactory);
            Object childFactory = ctor.newInstance((Object) null);
            Object withParent = invokeAccessible(
                    factoryClass.getMethod("withParent", GroovyShell.class), childFactory, parentShell);
            Object sandboxFactory = invokeAccessible(
                    factoryClass.getMethod("withSandbox", boolean.class), withParent, true);
            Object shell = invokeAccessible(factoryClass.getMethod("build"), sandboxFactory);
            try {
                ((GroovyShell) shell).getClassLoader().parseClass(script);
            } catch (CompilationFailedException e) {
                appendCompilationErrors(e, errors, "groovy-cps");
            }
            return null;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof CompilationFailedException) {
                appendCompilationErrors((CompilationFailedException) cause, errors, "groovy-cps");
                return null;
            }
            return cause == null ? e.getMessage() : String.valueOf(cause.getMessage());
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "Groovy/CPS validator unavailable: " + e.getMessage();
        }
    }

    private static Object invokeAccessible(Method method, Object target, Object... args) throws ReflectiveOperationException {
        method.setAccessible(true);
        return method.invoke(target, args);
    }

    /** Detects a top-level pipeline(...) method call in the Groovy AST, ignoring comments and strings. */
    static boolean isDeclarative(String script) {
        try {
            CompilerConfiguration config = new CompilerConfiguration();
            SourceUnit source = SourceUnit.create("pipeline-sync.groovy", script);
            CompilationUnit unit = new CompilationUnit(config, null,
                    new GroovyClassLoader(ScriptValidator.class.getClassLoader()));
            unit.addSource(source);
            unit.compile(Phases.CONVERSION);
            ModuleNode module = source.getAST();
            if (module == null) {
                return false;
            }
            for (Statement statement : module.getStatementBlock().getStatements()) {
                if (statement instanceof ExpressionStatement) {
                    Expression expression = ((ExpressionStatement) statement).getExpression();
                    if (expression instanceof MethodCallExpression) {
                        MethodCallExpression call = (MethodCallExpression) expression;
                        if ("pipeline".equals(call.getMethodAsString())) {
                            return true;
                        }
                    }
                }
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Reflection-isolated call to Converter.scriptToPipelineDef(String). */
    private static void validateDeclarative(String script, List<ValidationError> errors) {
        try {
            Class<?> converter = Class.forName(
                    "org.jenkinsci.plugins.pipeline.modeldefinition.parser.Converter",
                    true, ScriptValidator.class.getClassLoader());
            Method parse = converter.getMethod("scriptToPipelineDef", String.class);
            Object model = invokeAccessible(parse, null, script);
            if (model == null) {
                errors.add(new ValidationError("Declarative Pipeline model validation returned no model",
                        0, 0, "declarative"));
            }
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (!appendGroovyErrors(cause, errors)) {
                String msg = cause.getMessage();
                if (msg == null || msg.trim().isEmpty()) {
                    msg = cause.getClass().getSimpleName();
                }
                errors.add(new ValidationError(msg, 0, 0, "declarative"));
            }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            errors.add(new ValidationError(DECLARATIVE_UNAVAILABLE, 0, 0, "declarative"));
        }
    }

    private static boolean appendGroovyErrors(Throwable cause, List<ValidationError> errors) {
        if (!(cause instanceof CompilationFailedException)) {
            return false;
        }
        return appendCompilationErrors((CompilationFailedException) cause, errors, "declarative");
    }

    private static boolean appendCompilationErrors(CompilationFailedException cause,
                                                   List<ValidationError> errors, String source) {
        int before = errors.size();
        if (cause instanceof MultipleCompilationErrorsException) {
            for (Object message : ((MultipleCompilationErrorsException) cause)
                    .getErrorCollector().getErrors()) {
                if (message instanceof SyntaxErrorMessage) {
                    SyntaxException syntax = ((SyntaxErrorMessage) message).getCause();
                    errors.add(new ValidationError(syntax.getOriginalMessage(), syntax.getLine(),
                            syntax.getStartColumn(), source));
                } else {
                    errors.add(new ValidationError(String.valueOf(message), 0, 0, source));
                }
            }
        }
        if (errors.size() == before) {
            for (CpsFlowDefinitionValidator.CheckStatus status
                    : CpsFlowDefinitionValidator.toCheckStatus(cause)) {
                errors.add(new ValidationError(status.getMessage(), status.getLine(), status.getColumn(), source));
            }
        }
        return errors.size() > before;
    }
}
