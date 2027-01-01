package io.jenkins.plugins.pipelinesync;

import hudson.util.AtomicFileWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/** Snapshots belong to the job, so a rename keeps its own rollback history. */
final class ConfigHistory {
    private static final int LIMIT = 10;

    private ConfigHistory() {}

    private static Path directory(WorkflowJob job) {
        return job.getRootDir().toPath().resolve("pipeline-sync-backups");
    }

    private static List<Path> files(WorkflowJob job) throws IOException {
        Path directory = directory(job);
        if (!Files.exists(directory)) return List.of();
        try (var paths = Files.list(directory)) {
            return paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> p.getFileName().toString().matches("[0-9]{13}-[0-9a-f-]{36}[.]xml"))
                    .sorted(Comparator.reverseOrder()).toList();
        }
    }

    static String save(WorkflowJob job, String xml) throws IOException {
        Path dir = Files.createDirectories(directory(job));
        String id = System.currentTimeMillis() + "-" + UUID.randomUUID() + ".xml";
        AtomicFileWriter writer = new AtomicFileWriter(dir.resolve(id), StandardCharsets.UTF_8);
        try {
            writer.write(xml);
            writer.commit();
        } finally {
            writer.abort();
        }
        List<Path> snapshots = files(job);
        for (int i = LIMIT; i < snapshots.size(); i++) Files.delete(snapshots.get(i));
        return id;
    }

    static JSONArray list(WorkflowJob job) throws IOException {
        JSONArray result = new JSONArray();
        for (Path file : files(job)) {
            String id = file.getFileName().toString();
            result.add(new JSONObject().element("id", id).element("timestamp", Long.parseLong(id.substring(0, 13))));
        }
        return result;
    }

    static String read(WorkflowJob job, String id) throws IOException {
        if (job != null) {
            for (Path file : files(job))
                if (file.getFileName().toString().equals(id)) return Files.readString(file);
        }
        throw new IllegalArgumentException("Configuration backup not found");
    }
}
