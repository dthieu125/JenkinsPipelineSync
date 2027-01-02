package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.*;

import hudson.scm.NullSCM;
import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.net.URL;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockFolder;

public class ImportApiTest {
    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String INITIAL = "pipeline {\n  agent any\n  stages { stage('a') { steps { echo 'v1' } } }\n}\n";
    private static final String UPDATED = INITIAL.replace("v1", "v2");
    private static final String INVALID = "node {\n  echo 'broken'\n";

    @Before
    public void setUpSecurity() {
        SyncAuthService.resetForTests();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
    }

    private JenkinsRule.WebClient admin() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.withBasicApiToken("admin");
        return wc;
    }

    @Test public void agentReceivesOnlyInlineScript() throws Exception {
        WorkflowJob job = createJob("Test_App","echo 'one'",true);
        var agent = r.createOnlineSlave();
        var client = admin();
        client.getOptions().setJavaScriptEnabled(false);
        String endpoint = "job/Test_App/pipeline-sync/exportAgent?node=";
        var enable = new WebRequest(new URL(r.getURL(), endpoint + java.net.URLEncoder.encode(
                agent.getNodeName(), java.nio.charset.StandardCharsets.UTF_8)),HttpMethod.POST);
        assertEquals(200,client.getPage(enable).getWebResponse().getStatusCode());
        var target = agent.getRootPath().child(AgentExport.destination(job));
        assertEquals("echo 'one'",target.readToString());
        target.write("echo 'agent'","UTF-8");
        AgentExport.refresh(job);
        assertEquals("echo 'one'",SyncService.currentScript(job));
        job.setDefinition(new CpsFlowDefinition("echo 'two'",true));
        AgentExport.refresh(job);
        assertEquals("echo 'two'",target.readToString());
        assertEquals(200,client.getPage(new WebRequest(new URL(r.getURL(),endpoint),HttpMethod.POST)).getWebResponse().getStatusCode());
        job.setDefinition(new CpsFlowDefinition("echo 'three'",true));
        AgentExport.refresh(job);
        assertEquals("echo 'two'",target.readToString());
    }

    @Test public void windowsPackageEndToEnd() throws Exception {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar == '\\');
        WorkflowJob job = createJob("Test_App", "echo 'hello'", true);
        var dir = r.createTmpDir().toPath();
        var pkg = admin().getPage(new URL(r.getURL(), "job/Test_App/pipeline-sync/download")).getWebResponse();
        try (var zip = new java.util.zip.ZipInputStream(pkg.getContentAsStream())) {
            for (String filename : java.util.List.of("setup.ps1", "job.json")) {
                assertEquals(filename, zip.getNextEntry().getName());
                java.nio.file.Files.copy(zip, dir.resolve(filename));
            }
        }
        String script = """
                $ErrorActionPreference = 'Stop'
                $env:LOCALAPPDATA = $PSScriptRoot
                function Get-Credential {
                    [pscredential]::new('admin', (ConvertTo-SecureString $env:SYNC_TEST_TOKEN -AsPlainText -Force))
                }
                function Read-Host {
                    if ($args[0] -like 'Type APPLY*') {return 'APPLY'}
                    return $env:LOCALAPPDATA
                }
                $job = Get-Content -LiteralPath ./job.json -Raw | ConvertFrom-Json
                if (!([uri]$job.url).IsLoopback) {throw 'Expected a test server'}
                & ./setup.ps1
                if ([IO.File]::ReadAllText("$PSScriptRoot/Test_App/Jenkinsfile") -ne "echo 'hello'") {throw 'Missing script'}
                & ./Test_App/sync.ps1 -Once
                [IO.File]::WriteAllText("$PSScriptRoot/Test_App/Jenkinsfile", "echo 'automatic'")
                & ./Test_App/sync.ps1 -Once
                $parameters = "parameters:`n  - type: string`n    name: VERSION`n    default: '2.0'`n    trim: true`n    description: Demo"
                [IO.File]::WriteAllText("$PSScriptRoot/Test_App/parameters.yaml", $parameters)
                & ./Test_App/sync.ps1 -Once -Review
                if (!(Test-Path ./Test_App/.sync/preview.diff)) {throw 'Missing preview'}
                """;
        java.nio.file.Files.writeString(dir.resolve("exercise.ps1"), script);
        ProcessBuilder command = new ProcessBuilder("powershell.exe","-NoProfile","-NonInteractive","-File","exercise.ps1")
                .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(dir.resolve("output.log").toFile());
        command.environment().put("SYNC_TEST_TOKEN", r.createApiToken(hudson.model.User.getById("admin",true)));
        Process client = command.start();
        try {
            assertTrue(client.waitFor(90, java.util.concurrent.TimeUnit.SECONDS));
            String log = new String(java.nio.file.Files.readAllBytes(dir.resolve("output.log")), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(log, 0, client.exitValue());
            assertEquals(log,"echo 'automatic'",SyncService.currentScript(job));
            assertEquals(0,PluginImpl.get().actionableCountForJob("Test_App"));
            assertEquals(ChangeStatus.APPLIED, PluginImpl.get().listForJob("Test_App").get(0).getStatus());
            assertTrue(log, job.getConfigFile().asString().contains("VERSION"));
            assertEquals(log,"Synced",new ConnectionDashboard().getRows().get(0).getString("state"));
        } finally {
            client.destroyForcibly();
        }
    }

    @Test public void folderRoundTrip() throws Exception {
        createJob("Test_App", "echo 'demo'", true);
        String path = "script-sync-api/configExport?job=Test_App&folder=true";
        JSONObject result = json(admin().getPage(new URL(r.getURL(),path)).getWebResponse());
        assertTrue(json(admin().getPage(new URL(r.getURL(),path + "&ifHash=" + result.getString("baseHash")))
                .getWebResponse()).getBoolean("unchanged"));
        JSONObject files = result.getJSONObject("files");
        assertEquals("echo 'demo'", files.getString("Jenkinsfile"));
        assertTrue(files.getString("config.yaml").contains("configXml"));
        files.put("parameters.yaml","parameters:\n  - type: string\n    name: VERSION\n    default: '1.2'\n    trim: true\n    description: Test\n");
        JSONObject request = new JSONObject().element("files",files).element("jobFullName","Test_App")
                .element("baseHash",result.getString("baseHash"));
        JSONObject preview = json(postAdmin("script-sync-api/configImport", request));
        assertEquals(preview.toString(),"DRY_RUN",preview.optString("status"));
        request.element("previewHash",preview.getString("previewHash")).element("apply",true);
        assertEquals(200,postAdmin("script-sync-api/configImport", request).getStatusCode());
        assertTrue(json(admin().getPage(new URL(r.getURL(),path)).getWebResponse())
                .getJSONObject("files").getString("parameters.yaml").contains("VERSION"));
        assertEquals(409,postAdmin("script-sync-api/configImport", request).getStatusCode());
    }

    @Test public void windowsConnections() throws Exception {
        WorkflowJob demo = createJob("Test_App", "echo 'base'", true);
        JSONObject row = new JSONObject().element("folder","S:/pipeline/Test_App")
                .element("job","Test_App").element("state","Synced");
        JSONObject body = new JSONObject().element("register",true).element("device","pc").element("links",java.util.List.of(row));
        assertEquals(200, post(admin(), "script-sync-api/heartbeat", body, null).getStatusCode());
        assertEquals(200, post(admin(), "script-sync-api/heartbeat", body, null).getStatusCode());
        assertEquals(1, new ConnectionDashboard().getRows().size());
        var browser = admin();
        browser.getOptions().setJavaScriptEnabled(false);
        var live = admin().goTo("pipeline-sync/");
        assertTrue(live.asNormalizedText().contains("Connections"));
        String page = browser.goTo("pipeline-sync/").getWebResponse().getContentAsString();
        assertTrue(page, page.contains("S:/pipeline/Test_App"));
        assertTrue(browser.goTo("job/Test_App/pipeline-sync/").getWebResponse().getContentAsString().contains("Download Sync Package"));
        WebResponse pkg = browser.getPage(new URL(r.getURL(), "job/Test_App/pipeline-sync/download")).getWebResponse();
        try (var zip = new java.util.zip.ZipInputStream(pkg.getContentAsStream())) {
            assertTrue(pkg.getResponseHeaderValue("Content-Disposition").contains("Test_App.zip"));
            assertEquals("setup.ps1", zip.getNextEntry().getName());
            assertTrue(zip.readAllBytes().length > 100);
            assertEquals("job.json", zip.getNextEntry().getName());
            assertEquals("Test_App", JSONObject.fromObject(new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).getString("job"));
            assertNull(zip.getNextEntry());
        }
        body.element("check",true);
        assertEquals(1,json(postAdmin("script-sync-api/heartbeat",body)).getJSONArray("allowed").size());
        var dashboard = hudson.ExtensionList.lookupSingleton(ConnectionDashboard.class);
        String id = dashboard.getRows().get(0).getString("id");
        JSONObject report = json(postAdmin("script-sync-api/report",new JSONObject()
                .element("jobFullName","Test_App").element("script","echo 'approved'")));
        String approve = "job/Test_App/pipeline-sync/approve?id=" + report.getString("id")
                + "&hash=" + report.getString("baseHash") + "-" + report.getString("proposedHash");
        r.jenkins.setAuthorizationStrategy(new org.jvnet.hudson.test.MockAuthorizationStrategy()
                .grant(jenkins.model.Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(jenkins.model.Jenkins.READ).everywhere().to("alice","bob","manager")
                .grant(hudson.model.Item.READ,hudson.model.Item.CONFIGURE).onItems(demo).to("manager")
                .grant(hudson.model.Item.READ).onItems(r.jenkins.getItem("Test_App")).to("alice"));
        var alice = r.createWebClient().withBasicApiToken("alice");
        alice.setThrowExceptionOnFailingStatusCode(false);
        alice.getOptions().setJavaScriptEnabled(false);
        String shared = alice.goTo("pipeline-sync/").getWebResponse().getContentAsString();
        assertTrue(shared.contains("Private"));
        assertFalse(shared.contains("S:/pipeline/Test_App"));
        var bob = r.createWebClient().withBasicApiToken("bob");
        bob.getOptions().setJavaScriptEnabled(false);
        assertFalse(bob.goTo("pipeline-sync/").getWebResponse().getContentAsString().contains("Test_App"));
        assertEquals(403,alice.getPage(new WebRequest(new URL(r.getURL(),approve),HttpMethod.POST)).getWebResponse().getStatusCode());
        var manager = r.createWebClient().withBasicApiToken("manager");
        manager.getOptions().setJavaScriptEnabled(false);
        assertTrue(manager.goTo("job/Test_App/pipeline-sync/").getWebResponse().getContentAsString().contains("Apply script"));
        assertEquals(200,manager.getPage(new WebRequest(new URL(r.getURL(),approve),HttpMethod.POST)).getWebResponse().getStatusCode());
        assertEquals("echo 'approved'",SyncService.currentScript(demo));
        var disconnect = new WebRequest(new URL(r.getURL(), "pipeline-sync/disconnect?id=" + id),HttpMethod.POST);
        assertEquals(403, alice.getPage(disconnect).getWebResponse().getStatusCode());
        disconnect = new WebRequest(new URL(r.getURL(), "pipeline-sync/disconnect?id=" + id),HttpMethod.POST);
        assertEquals(200, browser.getPage(disconnect).getWebResponse().getStatusCode());
        assertTrue(json(postAdmin("script-sync-api/heartbeat",body)).getJSONArray("allowed").isEmpty());
        assertEquals("Unstable", ConnectionDashboard.connection(30001));
        assertEquals("Offline", ConnectionDashboard.connection(90001));
    }

    private String enrollToken() {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        return SyncAuthService.enroll(code, "pc-import", "127.0.0.1").getString("token");
    }

    private WebResponse post(JenkinsRule.WebClient wc, String path, JSONObject body, String token) throws Exception {
        WebRequest req = new WebRequest(new URL(r.getURL(), path), HttpMethod.POST);
        req.setAdditionalHeader("Content-Type", "application/json");
        if (token != null) {
            req.setAdditionalHeader("X-Script-Sync-Token", token);
        }
        req.setRequestBody(body.toString());
        return wc.getPage(req).getWebResponse();
    }

    private WebResponse postAdmin(String path, JSONObject body) throws Exception {
        return post(admin(), path, body, null);
    }

    private static JSONObject json(WebResponse response) throws Exception {
        return JSONObject.fromObject(response.getContentAsString());
    }

    private WorkflowJob createJob(String name, String script, boolean sandbox) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(script, sandbox));
        job.save();
        return job;
    }

    private JSONObject config(String name) throws Exception {
        return json(admin().getPage(new URL(r.getURL(), "script-sync-api/configExport?job=" + name)).getWebResponse());
    }

    @Test
    public void configurationScmSecretsAndMapping() throws Exception {
        WorkflowJob scm = r.createProject(WorkflowJob.class, "scm-config");
        scm.setDefinition(new CpsScmFlowDefinition(new NullSCM(), "ci/Jenkinsfile"));
        scm.save();
        JSONObject exported = config("scm-config");
        assertEquals(exported.toString(), "OK", exported.optString("status"));
        String yaml = exported.getString("yaml");
        assertTrue(yaml.contains("ci/Jenkinsfile"));
        String route = "script-sync-api/configImport";
        JSONObject request = new JSONObject().element("yaml", yaml).element("jobFullName", "copy-scm");
        JSONObject plan = json(postAdmin(route, request));
        assertEquals(plan.toString(), "DRY_RUN", plan.optString("status"));
        request.element("apply", true).element("previewHash", plan.getString("previewHash"));
        assertEquals("APPLIED", json(postAdmin(route, request)).getString("status"));
        assertEquals("ci/Jenkinsfile", ((CpsScmFlowDefinition) SyncService.findJob("copy-scm").getDefinition()).getScriptPath());
        assertEquals(400, postAdmin(route, new JSONObject().element("yaml", yaml + "\njob: duplicate\n")).getStatusCode());
        assertEquals(400, postAdmin(route, new JSONObject().element("yaml", yaml)
                .element("jobFullName", "missing-folder/job")).getStatusCode());
        String withId = yaml.replace("</scm>", "<credentialsId>old-id</credentialsId></scm>");
        if (withId.equals(yaml)) withId = yaml.replace("</definition>", "<credentialsId>old-id</credentialsId></definition>");
        assertTrue(PipelineYaml.load(withId + "\nmappings:\n  credentialsId:\n    old-id: new-id\n")
                .xml().contains("<credentialsId>new-id</credentialsId>"));

        WorkflowJob sensitive = createJob("sensitive", INITIAL, true);
        sensitive.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.StringParameterDefinition("API_TOKEN", "fixture-value", "")));
        sensitive.save();
        JSONObject refused = config("sensitive");
        assertEquals("UNSUPPORTED", refused.getString("status"));
        assertFalse(refused.toString().contains("fixture-value"));
        JenkinsRule.WebClient anon = r.createWebClient();
        anon.setThrowExceptionOnFailingStatusCode(false);
        WebRequest get = new WebRequest(new URL(r.getURL(), "script-sync-api/configExport?job=scm-config"), HttpMethod.GET);
        get.setAdditionalHeader("X-Script-Sync-Token", enrollToken());
        assertEquals(403, anon.getPage(get).getWebResponse().getStatusCode());
    }

    @Test
    public void configurationRoundTrip() throws Exception {
        WorkflowJob source = createJob("source", INITIAL, true);
        source.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.StringParameterDefinition("VERSION", "1.0", "Release version"),
                new hudson.model.BooleanParameterDefinition("SKIP", false, "Skip tests"),
                new hudson.model.FileParameterDefinition("ARTIFACT", "Opaque XML parameter"),
                new hudson.model.TextParameterDefinition("NOTES", "line one\nline two", "Notes"),
                new hudson.model.ChoiceParameterDefinition("ENV", new String[]{"dev", "prod"}, "Target")));
        source.setDescription("Deploy");
        source.setConcurrentBuild(false);
        source.addTrigger(new hudson.triggers.TimerTrigger("0 4 1 1 *"));
        source.save();
        JSONObject bundle = config("source");
        assertEquals(bundle.toString(), "OK", bundle.optString("status"));
        String route = "script-sync-api/configImport";
        assertTrue(bundle.getJSONObject("dependencies").getBoolean("ready"));
        assertTrue(bundle.getJSONObject("dependencies").getJSONArray("plugins").size() >= 2);
        JSONObject missing = new JSONObject().element("jobFullName", "copy")
                .element("xml", bundle.getString("xml").replace("workflow-cps@", "absent-test-plugin@"));
        JSONObject denied = json(postAdmin(route, missing));
        assertEquals("UNSUPPORTED", denied.getString("status"));
        assertFalse(denied.getJSONObject("dependencies").getBoolean("ready"));
        assertNull(SyncService.findJob("copy"));
        bundle.element("jobFullName", "copy");
        JSONObject preview = json(postAdmin(route, bundle));
        assertEquals(preview.toString(), "DRY_RUN", preview.optString("status"));
        assertNull(SyncService.findJob("copy"));
        bundle.element("previewHash", preview.getString("previewHash")).element("apply", true);
        assertEquals("APPLIED", json(postAdmin(route, bundle)).getString("status"));
        WorkflowJob copy = SyncService.findJob("copy");
        assertEquals("Deploy", copy.getDescription());
        assertEquals(INITIAL, SyncService.currentScript(copy));
        var params = copy.getProperty(hudson.model.ParametersDefinitionProperty.class);
        assertEquals(5, params.getParameterDefinitions().size());
        assertTrue(params.getParameterDefinition("ARTIFACT") instanceof hudson.model.FileParameterDefinition);
        assertEquals("line one\nline two", params.getParameterDefinition("NOTES").getDefaultParameterValue().getValue());
        assertFalse(copy.isConcurrentBuild());
        assertEquals("0 4 1 1 *", copy.getTriggers().values().iterator().next().getSpec());
        assertEquals(409, postAdmin(route, bundle).getStatusCode());
        String yaml = bundle.getString("yaml");
        assertTrue(yaml, yaml.contains("type: choice"));
        JSONObject edit = new JSONObject().element("jobFullName", "copy")
                .element("yaml", yaml.replace("'1.0'", "'1.1'").replace("Deploy", "Revised"));
        JSONObject plan = json(postAdmin(route, edit));
        assertEquals(plan.toString(), "DRY_RUN", plan.getString("status"));
        assertTrue(plan.getString("diff").contains("Revised"));
        edit.element("apply", true).element("previewHash", plan.getString("previewHash"));
        assertEquals("APPLIED", json(postAdmin(route, edit)).getString("status"));
        assertEquals("Revised", copy.getDescription());
        assertEquals("1.1", copy.getProperty(hudson.model.ParametersDefinitionProperty.class)
                .getParameterDefinition("VERSION").getDefaultParameterValue().getValue());
        assertEquals(400, postAdmin(route, new JSONObject().element("yaml", "!!java.util.Date {}")).getStatusCode());
        JSONObject saved = config("copy");
        String id = saved.getJSONArray("backups").getJSONObject(0).getString("id");
        JSONObject undo = new JSONObject().element("jobFullName", "copy").element("rollbackId", id);
        JSONObject rollbackPreview = json(postAdmin(route, undo));
        assertEquals("DRY_RUN", rollbackPreview.getString("status"));
        assertEquals("Revised", copy.getDescription());
        undo.element("apply", true).element("previewHash", rollbackPreview.getString("previewHash"));
        assertEquals("APPLIED", json(postAdmin(route, undo)).getString("status"));
        assertEquals("Deploy", copy.getDescription());
        assertEquals("1.0", copy.getProperty(hudson.model.ParametersDefinitionProperty.class)
                .getParameterDefinition("VERSION").getDefaultParameterValue().getValue());
        assertEquals(2, config("copy").getJSONArray("backups").size());
        JSONObject same = json(postAdmin(route, new JSONObject().element("yaml", config("copy").getString("yaml"))));
        assertEquals(same.toString(), "DRY_RUN", same.getString("status"));
        assertFalse(same.getBoolean("changed"));
        assertEquals("copy", same.getString("jobFullName"));
        assertEquals(400, postAdmin(route, new JSONObject().element("jobFullName", "copy")
                .element("rollbackId", "../config.xml")).getStatusCode());
        assertEquals(400, postAdmin(route, new JSONObject().element("jobFullName", "copy")
                .element("xml", "<!DOCTYPE x><flow-definition/>")).getStatusCode());
        JenkinsRule.WebClient anon = r.createWebClient();
        anon.setThrowExceptionOnFailingStatusCode(false);
        assertEquals(403, post(anon, route, bundle, enrollToken()).getStatusCode());
    }

    @Test
    public void dryRunUpdateAndCreateAndSkipMakeNoWrites() throws Exception {
        createJob("exist", INITIAL, false);
        WebResponse resUpdate = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "exist").element("script", UPDATED).element("dryRun", true));
        assertEquals(200, resUpdate.getStatusCode());
        assertEquals("DRY_RUN", json(resUpdate).getString("status"));
        assertEquals("update", json(resUpdate).getString("action"));
        assertEquals(INITIAL, SyncService.currentScript(SyncService.findJob("exist")));

        WebResponse resSkip = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "missing").element("script", UPDATED).element("dryRun", true));
        assertEquals(200, resSkip.getStatusCode());
        assertEquals("skip", json(resSkip).getString("action"));
        assertEquals("job-not-found", json(resSkip).getString("reason"));

        WebResponse resCreate = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "new-top").element("script", UPDATED)
                        .element("createMissing", true).element("dryRun", true));
        assertEquals(200, resCreate.getStatusCode());
        assertEquals("create", json(resCreate).getString("action"));
        assertTrue(json(resCreate).getBoolean("sandbox"));
        assertNull(SyncService.findJob("new-top"));
        assertTrue(PluginImpl.get().listHistory("exist").isEmpty());
    }

    @Test
    public void realUpdatePreservesSandboxRecordsImportAndReconcilesPending() throws Exception {
        WorkflowJob job = createJob("upd", INITIAL, false);
        SyncService.report("upd", UPDATED, "x.groovy", null, "admin");
        WebResponse response = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "upd").element("script", UPDATED));
        assertEquals(200, response.getStatusCode());
        JSONObject body = json(response);
        assertEquals("APPLIED", body.getString("status"));
        assertEquals("updated", body.getString("action"));
        assertFalse(body.getBoolean("sandbox"));
        assertTrue(body.has("historyVersionId"));
        assertEquals(UPDATED, SyncService.currentScript(job));
        assertFalse(SyncService.isSandbox(job));
        assertEquals(ChangeStatus.APPLIED, PluginImpl.get().listForJob("upd").get(0).getStatus());
        assertEquals("import", PluginImpl.get().listHistory("upd").get(0).getSource());
    }

    @Test
    public void createMissingCreatesTopLevelAndFolderJobWithSandboxTrue() throws Exception {
        MockFolder folder = r.createFolder("team");
        WebResponse top = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "top-new").element("script", UPDATED)
                        .element("createMissing", true));
        assertEquals(200, top.getStatusCode());
        assertEquals("created", json(top).getString("action"));
        assertTrue(SyncService.isSandbox(SyncService.findJob("top-new")));
        assertTrue(PluginImpl.get().listHistory("top-new").size() == 1);
        assertEquals("import", PluginImpl.get().listHistory("top-new").get(0).getSource());

        WebResponse child = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "team/app").element("script", UPDATED)
                        .element("createMissing", true));
        assertEquals(200, child.getStatusCode());
        assertNotNull(folder.getItem("app"));
        assertTrue(SyncService.isSandbox(SyncService.findJob("team/app")));
    }

    @Test
    public void missingParentNonPipelineAndNonInlineAreUnsupportedWithoutWrites() throws Exception {
        WebResponse missingParent = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "nope/app").element("script", UPDATED)
                        .element("createMissing", true));
        assertEquals(409, missingParent.getStatusCode());
        assertEquals("UNSUPPORTED", json(missingParent).getString("status"));
        assertEquals("parent-folder-not-found", json(missingParent).getString("reason"));
        assertNull(r.jenkins.getItemByFullName("nope"));

        r.createProject(hudson.model.FreeStyleProject.class, "freestyle");
        WebResponse nonPipeline = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "freestyle").element("script", UPDATED));
        assertEquals(409, nonPipeline.getStatusCode());
        assertEquals("not-pipeline", json(nonPipeline).getString("reason"));

        WorkflowJob scm = r.createProject(WorkflowJob.class, "scm-job");
        scm.setDefinition(new CpsScmFlowDefinition(new NullSCM(), "Jenkinsfile"));
        scm.save();
        WebResponse nonInline = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "scm-job").element("script", UPDATED));
        assertEquals(409, nonInline.getStatusCode());
        assertEquals("non-inline", json(nonInline).getString("reason"));
    }

    @Test
    public void validationFailureAndSkipOverrideAndIdempotenceWork() throws Exception {
        createJob("val", INITIAL, true);
        WebResponse failed = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "val").element("script", INVALID));
        assertEquals(422, failed.getStatusCode());
        assertEquals("VALIDATION_FAILED", json(failed).getString("status"));
        assertEquals(INITIAL, SyncService.currentScript(SyncService.findJob("val")));
        assertTrue(PluginImpl.get().listHistory("val").isEmpty());

        WebResponse skipped = postAdmin("script-sync-api/import?skipValidation=true",
                new JSONObject().element("jobFullName", "val").element("script", INVALID));
        assertEquals(200, skipped.getStatusCode());
        assertTrue(json(skipped).getBoolean("validationSkipped"));
        assertEquals(INVALID, SyncService.currentScript(SyncService.findJob("val")));

        WebResponse unchanged = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "val").element("script", INVALID));
        assertEquals(200, unchanged.getStatusCode());
        assertEquals("UNCHANGED", json(unchanged).getString("status"));
        assertEquals(2, PluginImpl.get().listHistory("val").size());
    }

    @Test
    public void deviceIsForbiddenAndContentTypeMatters() throws Exception {
        String token = enrollToken();
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        WebRequest req = new WebRequest(new URL(r.getURL(), "script-sync-api/import"), HttpMethod.POST);
        req.setAdditionalHeader("X-Script-Sync-Token", token);
        req.setRequestBody(new JSONObject().element("jobFullName", "x").element("script", UPDATED).toString());
        WebResponse noType = wc.getPage(req).getWebResponse();
        assertEquals(403, noType.getStatusCode());

        WebRequest wrongType = new WebRequest(new URL(r.getURL(), "script-sync-api/import"), HttpMethod.POST);
        wrongType.setAdditionalHeader("Content-Type", "text/plain");
        wrongType.setRequestBody("{}");
        assertEquals(415, admin().getPage(wrongType).getWebResponse().getStatusCode());
    }
}
