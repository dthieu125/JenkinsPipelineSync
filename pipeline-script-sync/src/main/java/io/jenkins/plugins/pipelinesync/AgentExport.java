package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.FilePath;
import hudson.model.AsyncPeriodicWork;
import hudson.model.Node;
import hudson.model.TaskListener;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/** Controller-owned settings live outside config.xml. A job import must never enable an agent export. */
@Extension
public final class AgentExport extends AsyncPeriodicWork {
    private static final java.util.Map<WorkflowJob,Object> LOCKS = new java.util.WeakHashMap<>();
    private static synchronized Object lock(WorkflowJob job) {
        return LOCKS.computeIfAbsent(job, ignored -> new Object());
    }

    public AgentExport() { super("Pipeline Sync agent export"); }

    @Override public long getRecurrencePeriod() { return 60000L; }

    private static Path settings(WorkflowJob job) {
        return job.getRootDir().toPath().resolve("pipeline-sync-agent.json");
    }

    static String destination(WorkflowJob job) {
        // Hash the full name to avoid Windows device names, path traversal and case collisions.
        String slug = job.getName().replaceAll("[^a-zA-Z0-9_-]", "_");
        return "pipeline-sync/" + slug.substring(0, Math.min(48, slug.length())) + "-"
                + SyncService.scriptHash(job.getFullName()).substring(0,16) + "/Jenkinsfile";
    }

    static JSONObject read(WorkflowJob job) throws IOException {
        Path path = settings(job);
        return Files.exists(path) ? JSONObject.fromObject(Files.readString(path)) : new JSONObject();
    }

    private static void save(WorkflowJob job, JSONObject data) throws IOException {
        Path tmp = Files.createTempFile(job.getRootDir().toPath(), "agent-sync", ".tmp");
        try {
            Files.writeString(tmp, data.toString());
            Files.move(tmp, settings(job), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void configure(WorkflowJob job, String name) throws IOException, InterruptedException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        synchronized (lock(job)) {
            if (name == null || name.isBlank()) {
                Files.deleteIfExists(settings(job));
                return;
            }
            if (Jenkins.get().getNode(name) == null || SyncService.currentScript(job) == null)
                throw new IllegalArgumentException("Choose a Jenkins agent and an inline Pipeline");
            JSONObject data = new JSONObject().element("node",name);
            save(job,data);
            publish(job,data);
        }
    }

    static void refresh(WorkflowJob job) throws IOException, InterruptedException {
        if (!Files.exists(settings(job))) return;
        synchronized (lock(job)) {
            JSONObject data = read(job);
            if (data.has("node")) publish(job,data);
        }
    }

    private static void publish(WorkflowJob job, JSONObject data) throws IOException, InterruptedException {
        Node node = Jenkins.get().getNode(data.getString("node"));
        FilePath root = node == null ? null : node.getRootPath();
        String script = SyncService.currentScript(job);
        if (root == null || !root.isRemote() || script == null) return;
        String relative = destination(job);
        String hash = SyncService.scriptHash(script);
        FilePath target = root.child(relative);
        if (hash.equals(data.optString("hash")) && relative.equals(data.optString("path")) && target.exists()) return;
        root.mkdirs();
        if (!root.isDescendant(relative)) throw new IOException("Unsafe agent destination");
        root.child(relative.substring(0,relative.lastIndexOf('/'))).mkdirs();
        target.write(script,"UTF-8");
        data.element("hash",hash).element("path",relative).element("time",java.time.Instant.now().toString());
        save(job,data);
    }

    static List<String> nodes() {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        return Jenkins.get().getNodes().stream().map(Node::getNodeName).sorted().toList();
    }

    @Override protected void execute(TaskListener listener) throws InterruptedException {
        for (WorkflowJob job : Jenkins.get().getAllItems(WorkflowJob.class)) {
            try {
                refresh(job);
            } catch (IOException | RuntimeException e) {
                listener.error("Failed to export %s. Check the agent and its remote root.",job.getFullName());
            }
        }
    }
}
