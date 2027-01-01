package io.jenkins.plugins.pipelinesync;

import hudson.model.Item;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.stream.StreamSource;
import jenkins.model.Jenkins;
import jenkins.model.ModifiableTopLevelItemGroup;
import jenkins.security.ExtendedReadRedaction;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

/** Trusted administrator configuration, separate from script-only synchronization. */
final class PipelineConfig {
    private static final Logger LOG = Logger.getLogger(PipelineConfig.class.getName());
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(password|passphrase|privatekey|secret|token|apikey|authToken|sensitiveBuildVariables)$");
    private static final Pattern INLINE_SECRET = Pattern.compile(
            "\\{[A-Za-z0-9+/]{40,}={0,2}}|://[^\\s/<>]+:[^\\s/<>]+@|-----BEGIN [A-Z ]*PRIVATE KEY-----");

    private PipelineConfig() {}

    static JSONObject exportJob(String name) {
        return exportJob(name, false, null);
    }

    static JSONObject exportJob(String name, boolean folder, String ifHash) {
        SyncService.checkAdminPermission();
        synchronized (SyncService.MUTATION_LOCK) {
            try {
                WorkflowJob job = SyncService.findJob(name);
                if (job == null) return error("JOB_NOT_FOUND", "Pipeline not found");
                checkParent(job.getFullName());
                String xml = job.getConfigFile().asString();
                if (folder) {
                    String hash = SyncService.scriptHash(xml);
                    JSONObject result = new JSONObject().element("status","OK")
                            .element("jobFullName",job.getFullName()).element("baseHash",hash);
                    return hash.equals(ifHash) ? result.element("unchanged",true)
                            : result.element("files",PipelineYaml.files(job.getFullName(),xml));
                }
                Element root = parse(xml);
                return new JSONObject().element("yaml", PipelineYaml.dump(job.getFullName(), xml)).element("status", "OK").element("jobFullName", job.getFullName())
                        .element("backups", ConfigHistory.list(job))
                        .element("baseHash", SyncService.scriptHash(xml)).element("xml", xml)
                        .element("dependencies", ConfigDependencies.inspect(root));
            } catch (IllegalArgumentException e) {
                return error("UNSUPPORTED", e.getMessage());
            } catch (IOException e) {
                return error("ERROR", "Cannot read job configuration");
            }
        }
    }

    static JSONObject prepare(JSONObject body, boolean apply) {
        SyncService.checkAdminPermission();
        synchronized (SyncService.MUTATION_LOCK) {
            try {
                if (body.has("files")) {
                    if (body.has("xml") || body.has("yaml") || body.has("rollbackId"))
                        return error("BAD_REQUEST", "Provide only folder files");
                    body.element("yaml", PipelineYaml.combine(body.getJSONObject("files"), body.optString("jobFullName")));
                }
                PipelineYaml.Bundle bundle = body.has("yaml") ? PipelineYaml.load(body.getString("yaml")) : null;
                String name = body.optString("jobFullName", bundle == null ? "" : bundle.name());
                ModifiableTopLevelItemGroup parent = checkParent(name);
                Item item = Jenkins.get().getItemByFullName(name);
                if (item != null && !(item instanceof WorkflowJob)) return error("UNSUPPORTED", "Not a Pipeline job");
                WorkflowJob job = (WorkflowJob) item;
                String current = job == null ? "" : job.getConfigFile().asString();
                if (job != null && !job.getFullName().equals(name)) return error("BAD_REQUEST", "Job name must match exactly");
                String base = job == null ? "missing" : SyncService.scriptHash(current);
                if (body.has("files") && (job == null || !base.equals(body.optString("baseHash"))))
                    return error("CONFLICT", "The job changed since the last folder sync");
                String xml = body.has("rollbackId") ? ConfigHistory.read(job, body.optString("rollbackId"))
                        : bundle == null ? body.optString("xml") : bundle.xml();
                Element root = parse(xml);
                JSONObject dependencies = ConfigDependencies.inspect(root);
                if (!dependencies.getBoolean("ready")) {
                    return error("UNSUPPORTED", "Install or upgrade the listed plugins before applying")
                            .element("dependencies", dependencies);
                }
                Element definition = child(root, "definition");
                if (CpsFlowDefinition.class.getName().equals(definition.getAttribute("class"))) {
                    Element script = child(definition, "script");
                    if (script == null || script.getTextContent().length() > SyncService.MAX_SCRIPT_LENGTH)
                        return error("BAD_REQUEST", "Invalid inline script");
                    JSONObject invalid = SyncService.validateScriptOrFail(script.getTextContent(), false);
                    if (invalid != null) return invalid;
                }
                String digest = SyncService.scriptHash(name + "\n" + base + "\n" + xml);
                JSONObject result = new JSONObject().element("jobFullName", name).element("baseHash", base)
                        .element("dependencies", dependencies).element("previewHash", digest).element("action", job == null ? "create" : "update");
                String before = job == null ? "" : PipelineYaml.dump(name, current);
                String after = PipelineYaml.dump(name, xml);
                if (before.lines().count() + after.lines().count() > 20000)
                    return error("TOO_LARGE", "Configuration diff exceeds 20000 lines");
                if (!apply) {
                    var diff = DiffService.unifiedDiff(before, after, 3);
                    return result.element("status", "DRY_RUN").element("changed", !before.equals(after))
                            .element("diff", String.join("\n", diff).replaceFirst("a/Jenkinsfile", "a/pipeline.yaml")
                                    .replaceFirst("b/local/Jenkinsfile", "b/pipeline.yaml"));
                }
                if (!digest.equals(body.optString("previewHash")))
                    return error("CONFLICT", "Preview again before applying");
                if (before.equals(after)) return result.element("status", "UNCHANGED");
                if (job == null) {
                    String leaf = name.substring(name.lastIndexOf('/') + 1);
                    parent.createProjectFromXML(leaf, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
                } else {
                    if (!current.equals(job.getConfigFile().asString()))
                        return error("CONFLICT", "Job changed while preparing the import");
                    String backupId = ConfigHistory.save(job, current);
                    result.element("backupId", backupId);
                    try {
                        job.updateByXml(new StreamSource(new StringReader(xml)));
                    } catch (IOException | RuntimeException failed) {
                        try {
                            job.updateByXml(new StreamSource(new StringReader(current)));
                            return error("ERROR", "Update failed. Original configuration restored.")
                                    .element("backupId", backupId);
                        } catch (IOException | RuntimeException restoreFailed) {
                            return error("ERROR", "Update and automatic restore failed. Inspect the job backup.")
                                    .element("backupId", backupId);
                        }
                    }
                }
                LOG.info("Pipeline configuration applied by " + SyncService.currentUserId() + " to " + name);
                return result.element("status", "APPLIED");
            } catch (IllegalArgumentException e) {
                return error("BAD_REQUEST", e.getMessage());
            } catch (IOException | RuntimeException e) {
                return error("ERROR", "Jenkins could not process this configuration. Check the target job.");
            }
        }
    }

    private static ModifiableTopLevelItemGroup checkParent(String name) {
        if (name == null || name.isBlank() || name.length() > SyncService.MAX_JOB_NAME_LENGTH)
            throw new IllegalArgumentException("Invalid full job name");
        for (String segment : name.split("/", -1)) {
            if (!segment.equals(segment.trim()) || segment.isEmpty() || segment.equals(".") || segment.equals(".."))
                throw new IllegalArgumentException("Invalid job path");
            try {
                Jenkins.checkGoodName(segment);
            } catch (hudson.model.Failure e) {
                throw new IllegalArgumentException("Invalid job name");
            }
        }
        int slash = name.lastIndexOf('/');
        Object parent = slash < 0 ? Jenkins.get() : Jenkins.get().getItemByFullName(name.substring(0, slash));
        if (!(parent instanceof ModifiableTopLevelItemGroup group))
            throw new IllegalArgumentException("Create the destination folder first. Generated branch jobs are unsupported.");
        return group;
    }

    static Element parse(String xml) {
        if (xml.isBlank() || xml.length() > SyncService.MAX_REQUEST_BODY_BYTES)
            throw new IllegalArgumentException("Empty or oversized job configuration");
        Element root = readXml(xml);
        checkRoot(root);
        if (!xml.equals(ExtendedReadRedaction.applyAll(xml)) || INLINE_SECRET.matcher(xml).find())
            throw new IllegalArgumentException("Remove embedded credentials and use credential IDs");
        checkSecrets(root);
        return root;
    }

    static Element readXml(String xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setAttribute("jdk.xml.maxElementDepth", "100");
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler());
            return builder.parse(new InputSource(new StringReader(xml))).getDocumentElement();
        } catch (javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException | IOException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid configuration XML");
        }
    }

    private static void checkRoot(Element root) {
        if (!"flow-definition".equals(root.getTagName()) || root.hasAttribute("class"))
            throw new IllegalArgumentException("Expected a Pipeline flow-definition");
        Element definition = child(root, "definition");
        String type = definition == null ? "" : definition.getAttribute("class");
        if (!CpsFlowDefinition.class.getName().equals(type) && !CpsScmFlowDefinition.class.getName().equals(type))
            throw new IllegalArgumentException("Only inline and SCM Pipelines are supported");
    }

    private static void checkSecrets(Element element) {
        if (element.getTagName().endsWith("PasswordParameterDefinition")
                || (child(element, "name") != null && SECRET.matcher(child(element, "name").getTextContent()).find()
                && child(element, "defaultValue") != null && !child(element, "defaultValue").getTextContent().isEmpty()))
            throw new IllegalArgumentException("Remove password parameters and sensitive defaults. Use credential IDs.");
        if (SECRET.matcher(element.getTagName()).find() && !element.getTextContent().isBlank())
            throw new IllegalArgumentException("Sensitive configuration field. Use credential IDs instead");
        for (int i = 0; i < element.getAttributes().getLength(); i++) {
            Node attr = element.getAttributes().item(i);
            if (SECRET.matcher(attr.getNodeName()).find() && !attr.getNodeValue().isBlank())
                throw new IllegalArgumentException("Sensitive configuration attribute");
        }
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling())
            if (node instanceof Element nested) checkSecrets(nested);
    }

    static Element child(Element parent, String name) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element element && name.equals(element.getTagName())) return element;
        return null;
    }

    private static JSONObject error(String status, String message) {
        return new JSONObject().element("status", status).element("message", message);
    }
}
