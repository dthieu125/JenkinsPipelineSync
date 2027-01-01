package io.jenkins.plugins.pipelinesync;

import static io.jenkins.plugins.pipelinesync.PipelineConfig.child;

import hudson.model.BooleanParameterDefinition;
import hudson.model.ChoiceParameterDefinition;
import hudson.model.Items;
import hudson.model.ParameterDefinition;
import hudson.model.StringParameterDefinition;
import hudson.model.TextParameterDefinition;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

final class PipelineYaml {
    private static final String VERSION = "pipeline-sync/v1";
    private static final String PARAMETERS = "hudson.model.ParametersDefinitionProperty";
    record Bundle(String name, String xml) {}

    private PipelineYaml() {}

    static String dump(String name, String xml) {
        return encode(fields(name, xml));
    }

    private static Map<String, Object> fields(String name, String xml) {
        Element root = PipelineConfig.parse(xml);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("apiVersion", VERSION);
        data.put("job", name);
        data.put("description", text(root, "description"));
        if (child(root, "description") != null) child(root, "description").setTextContent("");
        Element properties = child(root, "properties");
        Element property = properties == null ? null : child(properties, PARAMETERS);
        Element definitions = property == null ? null : child(property, "parameterDefinitions");
        List<Object> parameters = new ArrayList<>();
        if (definitions != null) {
            // Jenkins serializes varargs as an Arrays$ArrayList with an extra array node.
            Element entries = child(definitions, "a");
            if (entries == null) entries = definitions;
            definitions.removeAttribute("class");
            for (Node n = entries.getFirstChild(); n != null; n = n.getNextSibling())
                if (n instanceof Element p) parameters.add(parameter(p));
            definitions.setTextContent("");
        }
        data.put("parameters", parameters);
        Element script = child(child(root, "definition"), "script");
        if (script != null) {
            data.put("script", script.getTextContent());
            script.setTextContent("");
        }
        data.put("configXml", serialize(root));
        return data;
    }

    static net.sf.json.JSONObject files(String name, String xml) {
        var data = fields(name, xml);
        var files = new net.sf.json.JSONObject();
        if (data.containsKey("script")) files.element("Jenkinsfile", data.remove("script"));
        files.element("parameters.yaml", encode(Map.of("parameters", data.remove("parameters"))));
        return files.element("config.yaml", encode(data));
    }

    static String combine(net.sf.json.JSONObject files, String job) {
        Object config = decode(files.optString("config.yaml"));
        Object parameters = decode(files.optString("parameters.yaml"));
        if (!(config instanceof Map<?, ?> data) || !job.equals(data.get("job"))
                || data.containsKey("script") || data.containsKey("parameters")
                || !(parameters instanceof Map<?, ?> params) || params.size() != 1 || !params.containsKey("parameters"))
            throw new IllegalArgumentException("Invalid folder configuration");
        Map<Object,Object> result = new LinkedHashMap<>(data);
        result.put("parameters", params.get("parameters"));
        if (files.containsKey("Jenkinsfile")) result.put("script",files.getString("Jenkinsfile"));
        return encode(result);
    }

    private static String encode(Object data) {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setSplitLines(false);
        return new Yaml(options).dump(data);
    }

    private static Map<String, Object> parameter(Element p) {
        var param = new LinkedHashMap<String, Object>();
        String type = switch (p.getTagName()) {
            case "hudson.model.StringParameterDefinition" -> "string";
            case "hudson.model.TextParameterDefinition" -> "text";
            case "hudson.model.BooleanParameterDefinition" -> "boolean";
            case "hudson.model.ChoiceParameterDefinition" -> "choice";
            default -> "";
        };
        if (type.isEmpty() || p.hasAttributes() || child(p, "name") == null
                || ("choice".equals(type) && child(p, "defaultValue") != null))
            return Map.of("xml", serialize(p));
        param.put("type", type);
        param.put("name", text(p, "name"));
        param.put("description", text(p, "description"));
        if ("choice".equals(type)) {
            var strings = p.getElementsByTagName("string");
            if (strings.getLength() == 0) return Map.of("xml", serialize(p));
            List<String> values = new ArrayList<>();
            for (int i = 0; i < strings.getLength(); i++) values.add(strings.item(i).getTextContent());
            param.put("choices", values);
        } else if ("boolean".equals(type)) {
            param.put("default", Boolean.parseBoolean(text(p, "defaultValue")));
        } else {
            param.put("default", text(p, "defaultValue"));
            if ("string".equals(type)) param.put("trim", Boolean.parseBoolean(text(p, "trim")));
        }
        return param;
    }

    private static Object decode(String yaml) {
        LoaderOptions limits = new LoaderOptions();
        limits.setAllowDuplicateKeys(false);
        limits.setMaxAliasesForCollections(0);
        limits.setNestingDepthLimit(20);
        limits.setCodePointLimit(SyncService.MAX_REQUEST_BODY_BYTES);
        Object loaded;
        try {
            DumperOptions output = new DumperOptions();
            loaded = new Yaml(new SafeConstructor(limits), new Representer(output), output, limits).load(yaml);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid or unsafe YAML");
        }
        return loaded;
    }

    static Bundle load(String yaml) {
        Object loaded = decode(yaml);
        if (!(loaded instanceof Map<?, ?> data) || !VERSION.equals(data.get("apiVersion"))
                || !(data.get("parameters") instanceof List<?> params))
            throw new IllegalArgumentException("Expected pipeline-sync/v1 and a parameters list");
        keys(data, "apiVersion", "job", "description", "parameters", "script", "configXml", "mappings");
        Element root = PipelineConfig.parse(string(data, "configXml"));
        Element description = child(root, "description");
        String value = string(data, "description");
        if (description == null && !value.isEmpty()) description = append(root, "description");
        if (description != null) {
            if (!description.getTextContent().isEmpty()) throw new IllegalArgumentException("Set description only in YAML");
            description.setTextContent(value);
        }
        Element definition = child(root, "definition");
        Element script = child(definition, "script");
        if (script != null) {
            if (!script.getTextContent().isEmpty()) throw new IllegalArgumentException("Set script only in YAML");
            script.setTextContent(string(data, "script"));
        }
        else if (data.containsKey("script")) throw new IllegalArgumentException("Unexpected inline script");

        Element properties = child(root, "properties");
        if (properties == null && !params.isEmpty()) properties = append(root, "properties");
        Element prop = properties == null ? null : child(properties, PARAMETERS);
        if (prop == null && !params.isEmpty()) prop = append(properties, PARAMETERS);
        if (prop != null) {
            Element definitions = child(prop, "parameterDefinitions");
            if (definitions == null) definitions = append(prop, "parameterDefinitions");
            if (definitions.getElementsByTagName("*").getLength() != 0)
                throw new IllegalArgumentException("Define parameters only in parameters");
            Set<String> names = new HashSet<>();
            for (Object item : params) {
                if (!(item instanceof Map<?, ?> param)) throw new IllegalArgumentException("Invalid parameter");
                Element element = build(param);
                String name = text(element, "name");
                if (name.isBlank() || !names.add(name)) throw new IllegalArgumentException("Missing or duplicate parameter name");
                definitions.appendChild(root.getOwnerDocument().importNode(element, true));
            }
        }
        if (data.containsKey("mappings")) remap(root, data.get("mappings"));
        return new Bundle(string(data, "job"), serialize(root));
    }

    private static void remap(Element root, Object mappings) {
        if (!(mappings instanceof Map<?, ?> groups)) throw new IllegalArgumentException("Expected a mappings object");
        keys(groups, "credentialsId", "assignedNode", "label", "labelExpression");
        for (var group : groups.entrySet()) {
            if (!(group.getValue() instanceof Map<?, ?> values))
                throw new IllegalArgumentException("Expected old and new values for each mapping");
            var nodes = root.getElementsByTagName((String) group.getKey());
            Set<String> matched = new HashSet<>();
            for (int i = 0; i < nodes.getLength(); i++) {
                Element node = (Element) nodes.item(i);
                String old = node.getTextContent();
                if (!values.containsKey(old) || node.getElementsByTagName("*").getLength() != 0) continue;
                String replacement = string(values, old);
                if (replacement.isBlank()) throw new IllegalArgumentException("Empty mapping value");
                node.setTextContent(replacement);
                matched.add(old);
            }
            if (!matched.equals(values.keySet())) throw new IllegalArgumentException("Unmatched configuration mapping");
        }
    }

    private static Element build(Map<?, ?> p) {
        if (p.containsKey("xml")) {
            keys(p, "xml");
            return PipelineConfig.readXml(string(p, "xml"));
        }
        String name = string(p, "name");
        String description = p.containsKey("description") ? string(p, "description") : "";
        String type = string(p, "type");
        if (type.equals("string")) keys(p, "type", "name", "description", "default", "trim");
        else keys(p, "type", "name", "description", type.equals("choice") ? "choices" : "default");
        ParameterDefinition definition = switch (type) {
            case "string" -> new StringParameterDefinition(name, string(p, "default"), description,
                    p.containsKey("trim") && bool(p, "trim"));
            case "text" -> new TextParameterDefinition(name, string(p, "default"), description);
            case "boolean" -> new BooleanParameterDefinition(name, bool(p, "default"), description);
            case "choice" -> {
                if (!(p.get("choices") instanceof List<?> choices) || choices.isEmpty()
                        || !choices.stream().allMatch(String.class::isInstance))
                    throw new IllegalArgumentException("Expected nonempty list of string choices");
                yield new ChoiceParameterDefinition(name, choices.toArray(String[]::new), description);
            }
            default -> throw new IllegalArgumentException("Unknown parameter type");
        };
        return PipelineConfig.readXml(Items.XSTREAM2.toXML(definition));
    }

    private static void keys(Map<?, ?> map, String... allowed) {
        if (!List.of(allowed).containsAll(map.keySet())) throw new IllegalArgumentException("Unknown YAML field");
    }

    private static String string(Map<?, ?> map, String key) {
        if (map.get(key) instanceof String text) return text;
        throw new IllegalArgumentException("Expected a string for " + key + ". Quote numeric and boolean strings.");
    }

    private static boolean bool(Map<?, ?> map, String key) {
        if (map.get(key) instanceof Boolean value) return value;
        throw new IllegalArgumentException("Expected a boolean for " + key);
    }

    private static Element append(Element parent, String name) {
        Element element = parent.getOwnerDocument().createElement(name);
        parent.appendChild(element);
        return element;
    }

    private static String text(Element parent, String name) {
        Element field = child(parent, name);
        return field == null ? "" : field.getTextContent();
    }

    private static String serialize(Element root) {
        try {
            TransformerFactory factory = TransformerFactory.newDefaultInstance();
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
            var transformer = factory.newTransformer();
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
            StringWriter writer = new StringWriter();
            transformer.transform(new DOMSource(root), new StreamResult(writer));
            return writer.toString().replace("\r\n", "\n");
        } catch (javax.xml.transform.TransformerException e) {
            throw new IllegalArgumentException("Cannot serialize configuration");
        }
    }
}
