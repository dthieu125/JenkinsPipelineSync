'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');
const crypto = require('crypto');
const { spawnSync, spawn } = require('child_process');

const cli = path.resolve(__dirname, '..', 'scriptsync.js');
const helpers = require(cli);

function sha256(text) {
    return crypto.createHash('sha256').update(String(text == null ? '' : text), 'utf8').digest('hex');
}

function tempDir(prefix) {
    return fs.mkdtempSync(path.join(os.tmpdir(), prefix || 'scriptsync-test-'));
}

function rmrf(dir) {
    fs.rmSync(dir, { recursive: true, force: true });
}

function writeJson(file, data, mode) {
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, JSON.stringify(data, null, 2) + '\n', mode ? { mode } : undefined);
}

function runCli(args, options) {
    return new Promise((resolve) => {
        const child = spawn(process.execPath, [cli, ...args], {
            cwd: options.cwd,
            env: Object.assign({}, process.env, options.env || {}),
            stdio: ['ignore', 'pipe', 'pipe']
        });
        const out = [];
        const err = [];
        child.stdout.on('data', (chunk) => out.push(chunk));
        child.stderr.on('data', (chunk) => err.push(chunk));
        child.on('error', (e) => resolve({ status: -1, stdout: '', stderr: String(e) }));
        child.on('close', (status) => resolve({
            status,
            stdout: Buffer.concat(out).toString('utf8'),
            stderr: Buffer.concat(err).toString('utf8')
        }));
    });
}

async function startMockServer() {
    const state = {
        jobs: {
            'team/deploy': "pipeline {\n  agent any\n  stages { stage('deploy') { steps { echo 'v1' } } }\n}\n",
            'team/build': "pipeline {\n  agent any\n  stages { stage('build') { steps { echo 'v1' } } }\n}\n",
            'other/job': "pipeline {\n  agent any\n  stages { stage('x') { steps { echo 'v1' } } }\n}\n"
        },
        changes: {},
        changeSeq: 0,
        alerts: [
            { id: 'a1', jobFullName: 'team/deploy', acknowledged: false }
        ],
        driftCount: 0,
        mergePreviews: {},
        importConflictJob: null,
        requests: [],
        lastPush: null,
        lastReport: null,
        lastMerge: null,
        lastImport: null
    };
    let baseUrl = null;
    const server = http.createServer((req, res) => {
        const chunks = [];
        req.on('data', (c) => chunks.push(c));
        req.on('end', () => {
            const url = new URL(req.url, 'http://localhost');
            const prefix = '/jenkins/script-sync-api';
            const route = url.pathname.startsWith(prefix) ? url.pathname.slice(prefix.length) : url.pathname;
            let body = null;
            const raw = Buffer.concat(chunks).toString('utf8');
            if (raw.trim()) {
                try { body = JSON.parse(raw); } catch (e) { body = { raw }; }
            }
            state.requests.push({
                method: req.method,
                route,
                query: url.search,
                headers: req.headers,
                body
            });
            const json = (status, data) => {
                res.writeHead(status, { 'Content-Type': 'application/json' });
                res.end(JSON.stringify(data));
            };
            const q = (name) => url.searchParams.get(name);
            const jobState = (name) => {
                if (!state.jobs[name]) {
                    return null;
                }
                const script = state.jobs[name];
                return { name, script, scriptHash: sha256(script), definitionType: 'inline' };
            };

            try {
                if (req.method === 'POST' && route === '/enroll') {
                    if (!body || body.code !== 'ENROLL-SECRET') {
                        json(401, { status: 'INVALID_CODE', message: 'bad code' });
                        return;
                    }
                    json(200, {
                        status: 'ENROLLED',
                        token: 'dev-token-123',
                        deviceId: 'dev-1',
                        deviceName: body.deviceName,
                        scopes: 'team/*'
                    });
                    return;
                }

                const requireBasic = () => {
                    const expected = 'Basic ' + Buffer.from('admin:secret-api').toString('base64');
                    if (req.headers.authorization !== expected) {
                        json(403, { status: 'FORBIDDEN', message: 'admin basic auth required' });
                        return false;
                    }
                    return true;
                };
                const requireDevice = () => {
                    if (req.headers['x-script-sync-token'] !== 'dev-token-123') {
                        json(401, { status: 'UNAUTHORIZED', message: 'device token required' });
                        return false;
                    }
                    return true;
                };

                if (route === '/configExport' || route === '/configImport') {
                    if (!requireBasic()) return;
                    if (route === '/configExport') {
                        json(200, { status: 'OK', jobFullName: q('job'), backups: [{ id: 'old' }], yaml: 'job: ' + q('job') + '\n' });
                    } else if (body.apply && body.previewHash !== sha256(body.yaml || body.rollbackId)) {
                        json(409, { status: 'CONFLICT' });
                    } else {
                        json(200, { status: body.apply ? 'APPLIED' : 'DRY_RUN', previewHash: sha256(body.yaml || body.rollbackId) });
                    }
                    return;
                }
                if (req.method === 'GET' && route === '/jobs') {
                    if (!(req.headers.authorization ? requireBasic() : requireDevice())) {
                        return;
                    }
                    json(200, { jobs: Object.keys(state.jobs).map((name) => jobState(name)) });
                    return;
                }
                if (req.method === 'GET' && route === '/pull') {
                    if (state.beforePull) state.beforePull();
                    const job = jobState(q('job'));
                    if (!job) {
                        json(404, { status: 'JOB_NOT_FOUND', message: 'no job' });
                        return;
                    }
                    if (q('ifHash') === job.scriptHash) {
                        json(200, { unchanged: true, scriptHash: job.scriptHash });
                        return;
                    }
                    json(200, {
                        jobFullName: job.name,
                        definitionType: 'inline',
                        sandbox: true,
                        scriptHash: job.scriptHash,
                        script: job.script
                    });
                    return;
                }
                if (req.method === 'GET' && route === '/status') {
                    const job = jobState(q('job'));
                    if (!job) {
                        json(404, { status: 'JOB_NOT_FOUND', message: 'no job' });
                        return;
                    }
                    json(200, {
                        name: job.name,
                        scriptHash: job.scriptHash,
                        pendingChanges: 0,
                        actionableChanges: []
                    });
                    return;
                }
                if (req.method === 'POST' && route === '/report') {
                    if (!requireBasic()) {
                        return;
                    }
                    state.lastReport = body;
                    const id = 'change-' + (++state.changeSeq);
                    state.changes[id] = Object.assign({ id }, body);
                    json(200, Object.assign({
                        status: 'REPORTED',
                        id,
                        jobFullName: body.jobFullName,
                        created: true,
                        baseHash: sha256(state.jobs[body.jobFullName] || '')
                    }, body.branch ? { branch: body.branch } : {},
                    body.commitSha ? { commitSha: body.commitSha } : {},
                    body.pullRequestUrl ? { pullRequestUrl: body.pullRequestUrl } : {}));
                    return;
                }
                if (req.method === 'POST' && route === '/push') {
                    if (!requireBasic()) {
                        return;
                    }
                    state.lastPush = body;
                    const name = body.jobFullName;
                    if (!state.jobs[name]) {
                        json(404, { status: 'JOB_NOT_FOUND', message: 'no job' });
                        return;
                    }
                    const current = state.jobs[name];
                    const currentHash = sha256(current);
                    const newHash = sha256(body.script);
                    if (currentHash === newHash) {
                        json(200, { status: 'UNCHANGED', jobFullName: name, scriptHash: currentHash });
                        return;
                    }
                    if (body.baseHash && body.baseHash !== currentHash) {
                        json(409, {
                            status: 'CONFLICT',
                            jobFullName: name,
                            currentHash,
                            expectedBaseHash: body.baseHash,
                            message: 'stale base hash'
                        });
                        return;
                    }
                    state.jobs[name] = body.script;
                    json(200, { status: 'APPLIED', jobFullName: name, scriptHash: newHash });
                    return;
                }
                if (req.method === 'POST' && route === '/validate') {
                    if (!requireBasic()) {
                        return;
                    }
                    const valid = typeof body.script === 'string' && /pipeline\s*\{/.test(body.script);
                    json(200, {
                        status: 'OK',
                        valid,
                        declarative: valid,
                        errors: valid ? [] : [{ message: 'missing pipeline block' }]
                    });
                    return;
                }
                if (req.method === 'GET' && route === '/export') {
                    if (!requireBasic()) {
                        return;
                    }
                    const limit = Number(q('limit') || '100');
                    const cursor = q('cursor');
                    let after = null;
                    if (cursor) {
                        after = Buffer.from(cursor, 'base64url').toString('utf8');
                    }
                    const names = Object.keys(state.jobs).sort();
                    const remaining = names.filter((n) => !after || n > after);
                    const page = remaining.slice(0, limit);
                    const more = remaining.length > page.length;
                    const jobs = page.map((name) => ({
                        jobFullName: name,
                        url: '/job/' + name,
                        sandbox: true,
                        scriptHash: sha256(state.jobs[name]),
                        script: state.jobs[name]
                    }));
                    const nextCursor = more && page.length
                        ? Buffer.from(page[page.length - 1], 'utf8').toString('base64url') : null;
                    json(200, {
                        jobs,
                        nextCursor,
                        totalInline: names.length,
                        unsupported: [{ jobFullName: 'scm-job', definitionType: 'scm' }]
                    });
                    return;
                }
                if (req.method === 'POST' && route === '/import') {
                    if (!requireBasic()) {
                        return;
                    }
                    state.lastImport = body;
                    if (body.jobFullName === 'conflict-job') {
                        json(409, { status: 'CONFLICT', jobFullName: body.jobFullName });
                        return;
                    }
                    if (body.jobFullName === 'missing-job' && !body.createMissing && !body.dryRun) {
                        json(200, { status: 'SKIPPED', jobFullName: body.jobFullName, reason: 'job-not-found' });
                        return;
                    }
                    if (body.dryRun) {
                        json(200, { status: 'DRY_RUN', action: 'update', jobFullName: body.jobFullName });
                        return;
                    }
                    state.jobs[body.jobFullName] = body.script;
                    json(200, {
                        status: 'APPLIED',
                        action: 'updated',
                        jobFullName: body.jobFullName,
                        newHash: sha256(body.script)
                    });
                    return;
                }
                if (req.method === 'GET' && route === '/history') {
                    if (!requireBasic()) {
                        return;
                    }
                    const job = q('job');
                    if (job === 'unknown-job') {
                        json(404, { status: 'NOT_FOUND', message: 'unknown job' });
                        return;
                    }
                    json(200, {
                        jobFullName: job,
                        jobExists: !!state.jobs[job],
                        definitionType: 'inline',
                        versions: [
                            { id: 'v1', revision: 1, scriptHash: sha256(state.jobs[job] || ''), source: 'baseline' },
                            { id: 'v2', revision: 2, scriptHash: sha256(state.jobs[job] || ''), source: 'push' }
                        ]
                    });
                    return;
                }
                if (req.method === 'POST' && route === '/rollback') {
                    if (!requireBasic()) {
                        return;
                    }
                    if (body.versionId === 'missing-version') {
                        json(404, { status: 'NOT_FOUND', message: 'unknown version' });
                        return;
                    }
                    json(200, {
                        status: 'APPLIED',
                        jobFullName: body.jobFullName || 'team/deploy',
                        historyVersionId: 'v3',
                        rolledBackTo: body.versionId
                    });
                    return;
                }
                if (req.method === 'GET' && route === '/merge') {
                    if (!requireBasic()) {
                        return;
                    }
                    const preview = state.mergePreviews[q('id')] || {
                        status: 'OK', id: q('id'), conflictCount: 0, baseMatchesRemote: false,
                        merged: 'merged-script'
                    };
                    json(200, preview);
                    return;
                }
                if (req.method === 'POST' && route === '/merge') {
                    if (!requireBasic()) {
                        return;
                    }
                    state.lastMerge = body;
                    const preview = state.mergePreviews[body.id] || { conflictCount: 0 };
                    if (preview.conflictCount > 0
                            && (!Array.isArray(body.resolutions) || body.resolutions.length === 0)) {
                        json(400, { status: 'BAD_REQUEST', message: 'resolutions required' });
                        return;
                    }
                    json(200, {
                        status: 'APPLIED',
                        id: body.id,
                        jobFullName: 'team/deploy',
                        resolutions: body.resolutions || []
                    });
                    return;
                }
                if (req.method === 'GET' && route === '/drift') {
                    if (!requireBasic()) {
                        return;
                    }
                    json(200, {
                        status: 'OK',
                        unacknowledged: state.alerts.filter((a) => !a.acknowledged).length,
                        intervalMinutes: 15,
                        alerts: state.alerts
                    });
                    return;
                }
                if (req.method === 'POST' && route === '/drift') {
                    if (!requireBasic()) {
                        return;
                    }
                    if (body.action === 'check') {
                        json(200, { status: 'OK', jobCount: 3, driftCount: state.driftCount, snapshotCount: 0, drifts: [] });
                        return;
                    }
                    if (body.action === 'snapshot') {
                        json(200, { status: 'OK', jobCount: 3, driftCount: 0, snapshotCount: 2, drifts: [] });
                        return;
                    }
                    if (body.action === 'ack') {
                        const alert = state.alerts.find((a) => a.id === body.alertId);
                        if (!alert) {
                            json(404, { status: 'NOT_FOUND', message: 'unknown alert' });
                            return;
                        }
                        alert.acknowledged = true;
                        json(200, { status: 'ACKNOWLEDGED', id: alert.id, alreadyAcknowledged: false });
                        return;
                    }
                    if (body.action === 'settings') {
                        json(200, { status: 'OK', driftCheckIntervalMinutes: Number(body.intervalMinutes) });
                        return;
                    }
                    json(400, { status: 'BAD_REQUEST', message: 'bad action' });
                    return;
                }
                json(404, { status: 'NOT_FOUND', message: 'unknown endpoint ' + route });
            } catch (e) {
                json(500, { status: 'ERROR', message: e.message });
            }
        });
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    const port = server.address().port;
    baseUrl = 'http://127.0.0.1:' + port + '/jenkins';
    return {
        baseUrl,
        state,
        close: () => new Promise((resolve) => server.close(resolve))
    };
}

function adminConfig(server, dir, extra) {
    return Object.assign({
        jenkinsUrl: server.baseUrl,
        userId: 'admin',
        apiTokenEnv: 'JENKINS_API_TOKEN',
        stateDir: '.state',
        jobs: { 'scripts/deploy.groovy': 'team/deploy' }
    }, extra || {});
}

test('helper parseArgs, unifiedDiff, atomicWrite, and locks', () => {
    const opts = helpers.parseArgs(['--config', 'a.json', '--once', '--base-hash=abc', 'extra']);
    assert.equal(opts.config, 'a.json');
    assert.equal(opts.once, true);
    assert.equal(opts.baseHash, 'abc');
    assert.deepEqual(opts._, ['extra']);

    assert.equal(helpers.unifiedDiff('a\nb\n', 'a\nb\n', 'old', 'new'), '');
    const diff = helpers.unifiedDiff('a\nb\n', 'a\nc\n', 'local.groovy', 'team/deploy');
    assert.match(diff, /--- a\/local\.groovy/);
    assert.match(diff, /\+\+\+ b\/team\/deploy/);
    assert.match(diff, /-b/);
    assert.match(diff, /\+c/);

    const dir = tempDir();
    try {
        const target = path.join(dir, 'nested', 'file.txt');
        helpers.atomicWrite(target, 'one');
        helpers.atomicWrite(target, 'two');
        assert.equal(fs.readFileSync(target, 'utf8'), 'two');

        const lockPath = path.join(dir, 'locks', 'watcher.lock');
        const first = helpers.acquireLock(lockPath, 60000, {});
        assert.ok(first);
        assert.equal(helpers.acquireLock(lockPath, 60000, {}), null);
        first.release();
        assert.equal(fs.existsSync(lockPath), false);

        // Stale lock is expired and replaced.
        fs.mkdirSync(lockPath, { recursive: true });
        fs.writeFileSync(path.join(lockPath, 'owner.json'), JSON.stringify({
            pid: 999999, host: os.hostname(), startedAt: Date.now() - 120000
        }));
        const replaced = helpers.acquireLock(lockPath, 1000, {});
        assert.ok(replaced);
        replaced.release();
    } finally {
        rmrf(dir);
    }
});

test('full configuration preview, apply and stale preview handling', async () => {
    const server = await startMockServer();
    const dir = tempDir();
    try {
        writeJson(path.join(dir, '.scriptsync.json'), adminConfig(server, dir));
        const run = (...args) => runCli(args, { cwd: dir, env: { JENKINS_API_TOKEN: 'secret-api' } });
        const file = 'pipeline.yaml';
        assert.equal((await run('config-export', '--job', 'team/build', '--out', file)).status, 0);
        assert.equal((await run('config-export', '--job', 'team/build', '--out', file)).status, 1);
        const args = ['config-import', '--file', file, '--job', 'target'];
        const plan = JSON.parse((await run(...args)).stdout);
        assert.equal(plan.status, 'DRY_RUN');
        assert.equal(server.state.requests.at(-1).body.jobFullName, 'target');
        assert.equal((await run(...args, '--dry-run', '--apply', plan.previewHash)).status, 1);
        assert.equal(server.state.requests.filter(r => r.body?.apply).length, 0);
        assert.equal((await run(...args, '--apply', plan.previewHash)).status, 0);
        fs.appendFileSync(path.join(dir, file), '# change');
        assert.equal((await run(...args, '--apply', plan.previewHash)).status, 2);
    } finally {
        await server.close();
        rmrf(dir);
    }
});

test('batch backup and restore preflight every job and reject stale and unsafe manifests', async () => {
    const server = await startMockServer();
    const dir = tempDir();
    try {
        writeJson(path.join(dir, '.scriptsync.json'), adminConfig(server, dir));
        const run = (...args) => runCli(args, { cwd: dir, env: { JENKINS_API_TOKEN: 'secret-api' } });
        const backup = await run('config-backup', '--folder', 'team', '--out', 'saved');
        assert.equal(backup.status, 0, backup.stderr);
        const { entries } = JSON.parse(backup.stdout);
        assert.deepEqual(entries.map(e => e.job), ['team/build', 'team/deploy']);
        const args = ['config-restore', '--dir', 'saved'];
        const plan = await run(...args);
        assert.equal(plan.status, 0, plan.stderr);
        assert.equal(server.state.requests.filter(r => r.body?.apply).length, 0);
        const hash = JSON.parse(plan.stdout).previewHash;
        assert.equal((await run(...args, '--apply', hash)).status, 0);
        fs.appendFileSync(path.join(dir, 'saved', entries[1].file), 'change');
        assert.equal((await run(...args, '--apply', hash)).status, 1);
        assert.equal(server.state.requests.filter(r => r.body?.apply).length, 2);
        entries[0].file = '../other.yaml';
        writeJson(path.join(dir, 'saved', 'manifest.json'), { entries, failed: [] });
        assert.equal((await run(...args)).status, 1);
        const history = await run('config-history', '--job', 'team/build');
        assert.equal(JSON.parse(history.stdout).backups[0].id, 'old');
        const rollback = await run('config-rollback', '--job', 'team/build', '--id', 'old');
        assert.equal(JSON.parse(rollback.stdout).status, 'DRY_RUN');
        assert.equal(server.state.requests.at(-1).body.rollbackId, 'old');
    } finally {
        await server.close();
        rmrf(dir);
    }
});

test('pull updates clean jobs and preserves edited files and their baseline', async () => {
    const server = await startMockServer();
    const dir = tempDir();
    try {
        const jobs = { 'a.groovy': 'team/deploy', 'b.groovy': 'team/build' };
        writeJson(path.join(dir, '.scriptsync.json'), adminConfig(server, dir, { jobs }));
        const run = () => runCli(['pull'], { cwd: dir, env: { JENKINS_API_TOKEN: 'secret-api' } });
        assert.equal((await run()).status, 0);
        const base = sha256(server.state.jobs['team/deploy']);
        fs.writeFileSync(path.join(dir, 'a.groovy'), 'edited');
        server.state.jobs['team/deploy'] = 'remote A';
        server.state.jobs['team/build'] = 'remote B';
        assert.equal((await run()).status, 2);
        assert.equal(fs.readFileSync(path.join(dir, 'a.groovy'), 'utf8'), 'edited');
        assert.equal(fs.readFileSync(path.join(dir, 'b.groovy'), 'utf8'), 'remote B');
        const state = JSON.parse(fs.readFileSync(path.join(dir, '.state', 'state.json')));
        assert.equal(state.jobs['team/deploy'].scriptHash, base);
        assert.equal(state.jobs['team/build'].scriptHash, sha256('remote B'));
    } finally {
        await server.close();
        rmrf(dir);
    }
});

test('config token resolution never requires a raw token on disk', () => {
    const dir = tempDir();
    try {
        const configPath = path.join(dir, '.scriptsync.json');
        const config = helpers.defaultConfig(configPath);
        config.tokenEnv = 'MY_SYNC_TOKEN';
        config.tokenFile = '.scriptsync/token';
        helpers.writeConfigFile(configPath, config);
        const saved = fs.readFileSync(configPath, 'utf8');
        assert.equal(saved.includes('MY_SYNC_TOKEN_VALUE'), false);
        assert.equal(helpers.readDeviceToken(config, configPath, { MY_SYNC_TOKEN: 'from-env' }), 'from-env');

        const tokenFile = path.join(dir, '.scriptsync', 'token');
        helpers.atomicWrite(tokenFile, 'from-file\n', 0o600);
        assert.equal(helpers.readDeviceToken(config, configPath, {}), 'from-file');
        if (process.platform !== 'win32') {
            assert.equal(fs.statSync(tokenFile).mode & 0o777, 0o600);
        }
        assert.equal(helpers.readApiToken({ apiTokenEnv: 'API_ENV' }, configPath, { API_ENV: 'api-token' }), 'api-token');
    } finally {
        rmrf(dir);
    }
});

test('init and enroll write config and a separate 0600 token file', async () => {
    const server = await startMockServer();
    const dir = tempDir();
    try {
        const configPath = path.join(dir, '.scriptsync.json');
        let result = await runCli(['init', '--config', configPath, '--url', server.baseUrl,
            '--user', 'admin', '--api-token-env', 'JENKINS_API_TOKEN'], { cwd: dir });
        assert.equal(result.status, 0, result.stderr);
        const initConfig = JSON.parse(fs.readFileSync(configPath, 'utf8'));
        assert.equal(initConfig.jenkinsUrl, server.baseUrl);
        assert.deepEqual(initConfig.jobs, {});

        result = await runCli(['enroll', '--config', configPath, '--code', 'ENROLL-SECRET',
            '--device-name', 'WORKSTATION-01'], { cwd: dir });
        assert.equal(result.status, 0, result.stderr);
        const enrolled = JSON.parse(result.stdout);
        assert.equal(enrolled.status, 'ENROLLED');
        assert.equal(enrolled.deviceId, 'dev-1');
        assert.equal(enrolled.scopes, 'team/*');
        assert.equal(enrolled.tokenFile, path.join(dir, '.scriptsync', 'token'));

        const tokenFile = path.join(dir, '.scriptsync', 'token');
        assert.equal(fs.readFileSync(tokenFile, 'utf8').trim(), 'dev-token-123');
        const configText = fs.readFileSync(configPath, 'utf8');
        assert.equal(configText.includes('dev-token-123'), false);
        assert.equal(JSON.parse(configText).token, undefined);
        if (process.platform !== 'win32') {
            assert.equal(fs.statSync(tokenFile).mode & 0o777, 0o600);
        }

        // Device token header is sent for device-scoped endpoints.
        result = await runCli(['pull', '--config', configPath, '--job', 'team/deploy', '--out', 'deploy.groovy'],
            { cwd: dir });
        assert.equal(result.status, 0, result.stderr);
        const pullRequest = server.state.requests.filter((r) => r.route === '/pull').pop();
        assert.equal(pullRequest.headers['x-script-sync-token'], 'dev-token-123');

        // Invalid code fails with exit 1 and does not overwrite the token file.
        result = await runCli(['enroll', '--config', configPath, '--code', 'WRONG', '--device-name', 'WS'],
            { cwd: dir });
        assert.equal(result.status, 1);
        assert.equal(fs.readFileSync(tokenFile, 'utf8').trim(), 'dev-token-123');
    } finally {
        await server.close();
        rmrf(dir);
    }
});

test('pull, diff --check, push baseHash conflict and report metadata', async () => {
    const server = await startMockServer();
    const dir = tempDir();
    try {
        const configPath = path.join(dir, '.scriptsync.json');
        writeJson(configPath, adminConfig(server, dir));
        const env = { JENKINS_API_TOKEN: 'secret-api' };
        const run = (args) => runCli(['--config', configPath].concat(args), { cwd: dir, env });

        let result = await run(['pull']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(fs.readFileSync(path.join(dir, 'scripts', 'deploy.groovy'), 'utf8'),
            server.state.jobs['team/deploy']);
        const stateFile = path.join(dir, '.state', 'state.json');
        const state = JSON.parse(fs.readFileSync(stateFile, 'utf8'));
        assert.equal(state.jobs['team/deploy'].scriptHash, sha256(server.state.jobs['team/deploy']));
        const pullRequest = server.state.requests.filter((r) => r.route === '/pull').pop();
        assert.equal(pullRequest.headers.authorization,
            'Basic ' + Buffer.from('admin:secret-api').toString('base64'));

        result = await run(['diff', '--check']);
        assert.equal(result.status, 0, result.stderr);

        const localFile = path.join(dir, 'scripts', 'deploy.groovy');
        fs.writeFileSync(localFile, server.state.jobs['team/deploy'].replace("echo 'v1'", "echo 'local'"));
        result = await run(['diff', '--check']);
        assert.equal(result.status, 2);
        assert.match(result.stdout, /--- a\/scripts\/deploy\.groovy/);
        assert.match(result.stdout, /-.*echo 'local'/);
        assert.match(result.stdout, /\+.*echo 'v1'/);

        // Remote moved after our pull, so the optimistic baseHash conflicts (exit 2).
        server.state.jobs['team/deploy'] = server.state.jobs['team/deploy'].replace("echo 'v1'", "echo 'remote'");
        result = await run(['push']);
        assert.equal(result.status, 2, result.stderr);
        assert.equal(JSON.parse(result.stdout).status, 'CONFLICT');
        assert.equal(server.state.lastPush.baseHash, state.jobs['team/deploy'].scriptHash);
        assert.match(server.state.jobs['team/deploy'], /echo 'remote'/);

        const saved = fs.readFileSync(localFile, 'utf8');
        result = await run(['pull']);
        assert.equal(result.status, 2);
        assert.equal(fs.readFileSync(localFile, 'utf8'), saved);
        assert.deepEqual(JSON.parse(fs.readFileSync(stateFile)), state);
        result = await run(['pull', '--force']);
        assert.equal(result.status, 0, result.stderr);
        fs.writeFileSync(localFile, server.state.jobs['team/deploy'].replace("echo 'remote'", "echo 'v2'"));
        result = await run(['push']);
        assert.equal(result.status, 0, result.stderr);
        assert.match(server.state.jobs['team/deploy'], /echo 'v2'/);
        assert.equal(server.state.lastPush.baseHash, sha256(server.state.jobs['team/deploy'].replace("echo 'v2'", "echo 'remote'")));

        // Report includes git review metadata.
        result = await run(['report', '--job', 'team/deploy', '--branch', 'feature/demo',
            '--commit-sha', '0123456789abcdef0123456789abcdef01234567',
            '--pr-url', 'https://github.com/acme/repo/pull/42', '--note', 'review me']);
        assert.equal(result.status, 0, result.stderr);
        const reported = JSON.parse(result.stdout);
        assert.equal(reported.status, 'REPORTED');
        assert.equal(server.state.lastReport.branch, 'feature/demo');
        assert.equal(server.state.lastReport.commitSha, '0123456789abcdef0123456789abcdef01234567');
        assert.equal(server.state.lastReport.pullRequestUrl, 'https://github.com/acme/repo/pull/42');
        assert.equal(reported.branch, 'feature/demo');
    } finally {
        await server.close();
        rmrf(dir);
    }
});

test('validate, export/import, history and rollback commands', async () => {
    const server = await startMockServer();
    const dir = tempDir();
    try {
        const configPath = path.join(dir, '.scriptsync.json');
        writeJson(configPath, adminConfig(server, dir));
        const env = { JENKINS_API_TOKEN: 'secret-api' };
        const run = (args) => runCli(['--config', configPath].concat(args), { cwd: dir, env });

        fs.writeFileSync(path.join(dir, 'good.groovy'), "pipeline {\n  agent any\n}\n");
        fs.writeFileSync(path.join(dir, 'bad.groovy'), "echo 'not a pipeline'\n");
        let result = await run(['validate', '--file', 'good.groovy', '--job', 'team/deploy']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).valid, true);
        const validateRequest = server.state.requests.filter((r) => r.route === '/validate').pop();
        assert.equal(validateRequest.body.jobFullName, 'team/deploy');

        result = await run(['validate', '--file', 'bad.groovy']);
        assert.equal(result.status, 1);
        assert.equal(JSON.parse(result.stdout).valid, false);

        result = await run(['export', '--out', 'export.json', '--limit', '1']);
        assert.equal(result.status, 0, result.stderr);
        const exported = JSON.parse(fs.readFileSync(path.join(dir, 'export.json'), 'utf8'));
        assert.equal(exported.jobs.length, 3);
        assert.equal(exported.jobs[0].jobFullName, 'other/job');
        assert.equal(exported.unsupported.length, 1);
        assert.equal(server.state.requests.filter((r) => r.route === '/export').length, 3);

        result = await run(['import', '--file', 'export.json', '--create-missing', '--dry-run']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(server.state.lastImport.createMissing, true);
        assert.equal(server.state.lastImport.dryRun, true);
        assert.equal(JSON.parse(result.stdout).results.length, 3);

        fs.writeFileSync(path.join(dir, 'conflict.json'), JSON.stringify({
            jobs: [{ jobFullName: 'conflict-job', script: 'pipeline {}' }]
        }));
        result = await run(['import', '--file', 'conflict.json']);
        assert.equal(result.status, 2);
        assert.equal(JSON.parse(result.stdout).status, 'CONFLICT');

        result = await run(['history', '--job', 'team/deploy']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).versions.length, 2);
        result = await run(['history', '--job', 'unknown-job']);
        assert.equal(result.status, 1);

        result = await run(['rollback', '--version-id', 'v1', '--job', 'team/deploy']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).status, 'APPLIED');
        result = await run(['rollback', '--version-id', 'missing-version']);
        assert.equal(result.status, 1);
    } finally {
        await server.close();
        rmrf(dir);
    }
});

test('merge preview/resolve and drift/snapshot/ack commands map exit codes', async () => {
    const server = await startMockServer();
    const dir = tempDir();
    try {
        const configPath = path.join(dir, '.scriptsync.json');
        writeJson(configPath, adminConfig(server, dir));
        const env = { JENKINS_API_TOKEN: 'secret-api' };
        const run = (args) => runCli(['--config', configPath].concat(args), { cwd: dir, env });

        server.state.mergePreviews['c1'] = {
            status: 'OK', id: 'c1', conflictCount: 1,
            conflicts: [{ index: 0, base: 'a', local: 'b', remote: 'c' }],
            merged: 'local-default'
        };
        server.state.mergePreviews['c2'] = {
            status: 'OK', id: 'c2', conflictCount: 0, merged: 'auto-merged'
        };
        let result = await run(['merge', '--id', 'c1']);
        assert.equal(result.status, 2);
        assert.equal(JSON.parse(result.stdout).conflictCount, 1);
        result = await run(['merge', '--id', 'c1', '--resolve', 'remote']);
        assert.equal(result.status, 0, result.stderr);
        assert.deepEqual(server.state.lastMerge.resolutions, ['remote']);
        result = await run(['merge', '--id', 'c1', '--apply']);
        assert.equal(result.status, 2);
        result = await run(['merge', '--id', 'c2', '--apply']);
        assert.equal(result.status, 0, result.stderr);
        assert.deepEqual(server.state.lastMerge.resolutions, []);

        // Unacknowledged drift in status -> exit 2; ack -> exit 0.
        result = await run(['drift']);
        assert.equal(result.status, 2);
        assert.equal(JSON.parse(result.stdout).unacknowledged, 1);
        result = await run(['drift', '--ack', 'a1']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).status, 'ACKNOWLEDGED');
        assert.equal(server.state.alerts[0].acknowledged, true);
        result = await run(['drift']);
        assert.equal(result.status, 0);

        // drift --check exits 2 only when drift was found; snapshot records versions.
        server.state.driftCount = 1;
        result = await run(['drift', '--check']);
        assert.equal(result.status, 2);
        assert.equal(JSON.parse(result.stdout).driftCount, 1);
        server.state.driftCount = 0;
        result = await run(['drift', '--check']);
        assert.equal(result.status, 0);
        result = await run(['snapshot']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).snapshotCount, 2);
        result = await run(['drift', '--interval', '30']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).driftCheckIntervalMinutes, 30);
    } finally {
        await server.close();
        rmrf(dir);
    }
});

test('watch requires a baseline, keeps cycle errors and isolates preview files', async () => {
    const server = await startMockServer();
    const dir = tempDir();
    try {
        const configPath = path.join(dir, '.scriptsync.json');
        writeJson(configPath, adminConfig(server, dir));
        const run = (args) => runCli(['--config', configPath].concat(args), {
            cwd: dir, env: { JENKINS_API_TOKEN: 'secret-api' }
        });
        const file = path.join(dir, 'scripts', 'deploy.groovy');
        fs.mkdirSync(path.dirname(file), { recursive: true });
        fs.writeFileSync(file, 'unsynced');
        const cycles = ['watch', '--cycles', '2', '--interval-ms', '1'];
        assert.equal((await run(['watch', '--once', '--dry-run'])).status, 2);
        assert.equal((await run(cycles)).status, 2);
        assert.equal(server.state.lastPush, null);
        assert.equal(fs.readFileSync(file, 'utf8'), 'unsynced');
        assert.equal((await run(['pull', '--force'])).status, 0);
        const state = path.join(dir, '.state', 'state.json');
        const original = fs.readFileSync(state, 'utf8');
        server.state.jobs['team/deploy'] = 'new remote';
        assert.equal((await run(['pull', '--out', 'preview.groovy'])).status, 0);
        assert.equal(fs.readFileSync(state, 'utf8'), original);
        assert.equal(fs.readFileSync(path.join(dir, 'preview.groovy'), 'utf8'), 'new remote');
        assert.equal((await run(cycles)).status, 0);
        assert.equal(fs.readFileSync(file, 'utf8'), 'new remote');
        assert.match(server.state.requests.at(-1).query, /ifHash=/);
        let n = 0;
        server.state.beforePull = () => { server.state.jobs['team/deploy'] = ++n === 1 ? null : 'new remote'; };
        assert.equal((await run(cycles)).status, 1);
        server.state.beforePull = () => { fs.writeFileSync(file, 'edited while waiting'); };
        assert.equal((await run(['pull'])).status, 2);
        assert.equal(fs.readFileSync(file, 'utf8'), 'edited while waiting');
    } finally {
        await server.close();
        rmrf(dir);
    }
});

test('watch --once pulls, pushes local edits, reports conflicts, and honours locks', async () => {
    const server = await startMockServer();
    const dir = tempDir();
    try {
        const configPath = path.join(dir, '.scriptsync.json');
        writeJson(configPath, adminConfig(server, dir, { lockStaleMs: 60000 }));
        const env = { JENKINS_API_TOKEN: 'secret-api' };
        const run = (args) => runCli(['--config', configPath].concat(args), { cwd: dir, env });
        const localFile = path.join(dir, 'scripts', 'deploy.groovy');

        let result = await run(['watch', '--once']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).actions[0].action, 'pulled');
        assert.equal(fs.readFileSync(localFile, 'utf8'), server.state.jobs['team/deploy']);

        // Local edit pushes with server baseHash.
        fs.writeFileSync(localFile, server.state.jobs['team/deploy'].replace("echo 'v1'", "echo 'local'"));
        result = await run(['watch', '--once']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).actions[0].action, 'pushed');
        assert.match(server.state.jobs['team/deploy'], /echo 'local'/);
        assert.equal(server.state.lastPush.baseHash, sha256(server.state.jobs['team/deploy'].replace("echo 'local'", "echo 'v1'")));

        // Remote edit with untouched local fast-forwards local file.
        server.state.jobs['team/deploy'] = server.state.jobs['team/deploy'].replace("echo 'local'", "echo 'remote'");
        result = await run(['watch', '--once']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).actions[0].action, 'pulled');
        assert.match(fs.readFileSync(localFile, 'utf8'), /echo 'remote'/);

        // Both sides changed -> report local change for review.
        fs.writeFileSync(localFile, fs.readFileSync(localFile, 'utf8').replace("echo 'remote'", "echo 'local2'"));
        server.state.jobs['team/deploy'] = server.state.jobs['team/deploy'].replace("echo 'remote'", "echo 'remote2'");
        result = await run(['watch', '--once']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).actions[0].action, 'reported');
        assert.equal(server.state.lastReport.jobFullName, 'team/deploy');
        assert.match(server.state.lastReport.script, /echo 'local2'/);

        // Active lock skips the cycle; stale lock is replaced.
        const lockPath = path.join(dir, '.state', 'locks', 'watcher.lock');
        fs.mkdirSync(lockPath, { recursive: true });
        fs.writeFileSync(path.join(lockPath, 'owner.json'), JSON.stringify({
            pid: process.pid, host: os.hostname(), startedAt: Date.now()
        }));
        const before = server.state.requests.length;
        result = await run(['watch', '--once']);
        assert.equal(result.status, 0, result.stderr);
        assert.equal(JSON.parse(result.stdout).status, 'LOCKED');
        assert.equal(server.state.requests.length, before);
        fs.writeFileSync(path.join(lockPath, 'owner.json'), JSON.stringify({
            pid: 999999, host: os.hostname(), startedAt: Date.now() - 120000
        }));
        const old = new Date(Date.now() - 120000);
        fs.utimesSync(lockPath, old, old);
        result = await run(['watch', '--once']);
        assert.equal(result.status, 0, result.stderr);
        assert.notEqual(JSON.parse(result.stdout).status, 'LOCKED');
        assert.equal(fs.existsSync(lockPath), false);
    } finally {
        await server.close();
        rmrf(dir);
    }
});

test('git-review branches, commits and reports branch/commit/PR metadata', async (t) => {
    const gitCheck = spawnSync('git', ['--version'], { encoding: 'utf8' });
    if (gitCheck.error || gitCheck.status !== 0) {
        t.skip('git is not available');
        return;
    }
    const server = await startMockServer();
    const dir = tempDir();
    try {
        const git = (args) => {
            const result = spawnSync('git', args, { cwd: dir, encoding: 'utf8' });
            assert.equal(result.status, 0, result.stderr || result.stdout);
            return (result.stdout || '').trim();
        };
        git(['init', '-q']);
        git(['config', 'user.email', 'test@example.com']);
        git(['config', 'user.name', 'Test User']);
        const localFile = path.join(dir, 'scripts', 'deploy.groovy');
        fs.mkdirSync(path.dirname(localFile), { recursive: true });
        fs.writeFileSync(localFile, "pipeline {\n  agent any\n  stages { stage('a') { steps { echo 'v1' } } }\n}\n");
        git(['add', '.']);
        git(['commit', '-q', '-m', 'initial']);
        fs.writeFileSync(localFile, fs.readFileSync(localFile, 'utf8').replace("echo 'v1'", "echo 'review'"));
        const configPath = path.join(dir, '.scriptsync.json');
        writeJson(configPath, adminConfig(server, dir));

        const result = await runCli(['git-review', '--config', configPath, '--job', 'team/deploy',
            '--branch', 'feature/review', '--message', 'update deploy script', '--no-push',
            '--pr-url', 'https://github.com/acme/repo/pull/7'],
        { cwd: dir, env: { JENKINS_API_TOKEN: 'secret-api' } });
        assert.equal(result.status, 0, result.stderr);
        const output = JSON.parse(result.stdout);
        assert.equal(output.status, 'REPORTED');
        assert.equal(output.branch, 'feature/review');
        assert.equal(output.pushed, false);
        assert.equal(output.commitSha, git(['rev-parse', 'HEAD']));
        assert.equal(git(['rev-parse', '--abbrev-ref', 'HEAD']), 'feature/review');
        assert.match(git(['log', '-1', '--pretty=%s']), /update deploy script/);
        assert.equal(server.state.lastReport.branch, 'feature/review');
        assert.equal(server.state.lastReport.commitSha, output.commitSha);
        assert.equal(server.state.lastReport.pullRequestUrl, 'https://github.com/acme/repo/pull/7');
        assert.match(server.state.lastReport.script, /echo 'review'/);
    } finally {
        await server.close();
        rmrf(dir);
    }
});
