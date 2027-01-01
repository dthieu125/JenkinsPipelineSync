package io.jenkins.plugins.pipelinesync;

import hudson.PluginWrapper;
import hudson.util.VersionNumber;
import java.util.Map;
import java.util.TreeMap;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.w3c.dom.Element;

final class ConfigDependencies {
    private ConfigDependencies() {}

    static JSONObject inspect(Element root) {
        Map<String, VersionNumber> required = new TreeMap<>();
        collect(root, required);
        var nodes = root.getElementsByTagName("*");
        for (int i = 0; i < nodes.getLength(); i++) collect((Element) nodes.item(i), required);
        JSONArray plugins = new JSONArray();
        boolean ready = true;
        for (var entry : required.entrySet()) {
            PluginWrapper installed = Jenkins.get().getPluginManager().getPlugin(entry.getKey());
            String state = installed == null ? "missing" : !installed.isActive() ? "disabled"
                    : installed.getVersionNumber().isOlderThan(entry.getValue()) ? "older" : "ok";
            ready &= state.equals("ok");
            plugins.add(new JSONObject().element("id", entry.getKey()).element("source", entry.getValue().toString())
                    .element("installed", installed == null ? "" : installed.getVersion()).element("state", state));
        }
        return new JSONObject().element("plugins", plugins).element("ready", ready);
    }

    private static void collect(Element element, Map<String, VersionNumber> required) {
        String plugin = element.getAttribute("plugin");
        if (plugin.isEmpty()) return;
        int at = plugin.indexOf('@');
        if (at < 1 || at == plugin.length() - 1 || !plugin.substring(0, at).matches("[a-zA-Z0-9_.-]+"))
            throw new IllegalArgumentException("Invalid plugin declaration");
        VersionNumber version = new VersionNumber(plugin.substring(at + 1));
        required.merge(plugin.substring(0, at), version, (a, b) -> a.isOlderThan(b) ? b : a);
    }
}
