package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.AsyncPeriodicWork;
import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.sf.json.JSONObject;

/**
 * Periodic snapshot/drift check. Wakes up once per minute and performs a scan
 * only when the configured interval (default 15 minutes) has elapsed since the
 * last persisted scan.
 */
@Extension
public class DriftMonitor extends AsyncPeriodicWork {

    private static final Logger LOGGER = Logger.getLogger(DriftMonitor.class.getName());

    public DriftMonitor() {
        super("PipelineScriptSync-DriftMonitor");
    }

    @Override
    public long getRecurrencePeriod() {
        return 60_000L;
    }

    @Override
    protected void execute(TaskListener listener) throws IOException, InterruptedException {
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long intervalMs = store.getDriftCheckIntervalMinutes() * 60_000L;
        if (now - store.getLastDriftCheckAt() < intervalMs) {
            return;
        }
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            JSONObject result = SyncService.runDriftCheck("system", true);
            if (!"OK".equals(result.optString("status"))) {
                LOGGER.warning("Script Sync: periodic drift check failed: " + result.optString("message"));
            } else if (result.optInt("driftCount") > 0) {
                LOGGER.info("Script Sync: periodic drift check found " + result.optInt("driftCount")
                        + " drifted job(s)");
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Script Sync: periodic drift check error", e);
        }
    }
}
