package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.security.csrf.CrumbExclusion;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * Exempts {@code /script-sync-api/} from CSRF crumb checks. Endpoints
 * authenticate via Jenkins admin authorization, Basic API tokens or the
 * {@code X-Script-Sync-Token} device header, and unauthenticated enrollment
 * must work from a headless setup script without a browser session.
 */
@Extension
public class ScriptSyncCrumbExclusion extends CrumbExclusion {

    static final String API_PREFIX = "/script-sync-api/";

    @Override
    public boolean process(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws IOException, ServletException {
        String path = req.getRequestURI();
        String contextPath = req.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        if (path.startsWith(API_PREFIX) && !path.startsWith(API_PREFIX + "configImport") && !path.startsWith(API_PREFIX + "heartbeat")) {
            chain.doFilter(req, resp);
            return true;
        }
        return false;
    }
}
