#!/usr/bin/env node
'use strict';

/*
 * Pipeline Script Sync cross-platform CLI (zero dependencies, Node.js >= 18).
 *
 * Exit codes:
 *   0  success
 *   1  request / usage / validation error
 *   2  drift, merge conflict, push conflict or local/remote diff found
 */

const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const http = require('http');
const https = require('https');
const { spawnSync } = require('child_process');

const EXIT_OK = 0;
const EXIT_ERROR = 1;
const EXIT_FOUND = 2;

const COMMANDS = [
    'init', 'enroll', 'jobs', 'pull', 'push', 'diff', 'report', 'status', 'watch',
    'config-export', 'config-import', 'config-history', 'config-rollback', 'config-backup', 'config-restore',
    'git-review', 'validate', 'export', 'import', 'history', 'rollback',
    'merge', 'drift', 'snapshot', 'help'
];

function parseArgs(argv) {
    const opts = { _: [] };
    const args = Array.isArray(argv) ? argv.slice() : [];
    for (let i = 0; i < args.length; i++) {
        const arg = args[i];
        if (arg === '--') {
            opts._.push(...args.slice(i + 1));
            break;
        }
        if (arg === '-h' || arg === '--help') {
            opts.help = true;
            continue;
        }
        if (arg.startsWith('--')) {
            let name = arg.slice(2);
            let value;
            if (name.includes('=')) {
                const idx = name.indexOf('=');
                value = name.slice(idx + 1);
                name = name.slice(0, idx);
            } else if (i + 1 < args.length && !args[i + 1].startsWith('-')) {
                value = args[++i];
            } else {
                value = true;
            }
            const key = camelCase(name);
            if (key === '_' || key === '') {
                throw new Error('invalid option: ' + arg);
            }
            opts[key] = value;
            continue;
        }
        if (arg.startsWith('-') && arg.length > 1) {
            const key = camelCase(arg.slice(1));
            if (i + 1 < args.length && !args[i + 1].startsWith('-')) {
                opts[key] = args[++i];
            } else {
                opts[key] = true;
            }
            continue;
        }
        opts._.push(arg);
    }
    return opts;
}

function camelCase(name) {
    return String(name).replace(/-([a-zA-Z0-9])/g, (_, ch) => ch.toUpperCase());
}

function resolveConfigPath(opts, cwd, env) {
    const raw = opts.config || env.SCRIPTSYNC_CONFIG || '.scriptsync.json';
    return path.resolve(cwd, String(raw));
}

function defaultConfig(configPath) {
    return {
        jenkinsUrl: '',
        userId: '',
        apiTokenEnv: 'JENKINS_API_TOKEN',
        tokenEnv: '',
        tokenFile: '.scriptsync/token',
        stateDir: '.scriptsync',
        jobs: {},
        pollIntervalMs: 5000,
        lockStaleMs: 300000
    };
}

function loadConfig(configPath, options) {
    const required = !options || options.required !== false;
    if (!fs.existsSync(configPath)) {
        if (!required) {
            return defaultConfig(configPath);
        }
        throw new Error('config not found: ' + configPath + ' (run "scriptsync init")');
    }
    let parsed;
    try {
        parsed = JSON.parse(fs.readFileSync(configPath, 'utf8'));
    } catch (e) {
        throw new Error('invalid config JSON in ' + configPath + ': ' + e.message);
    }
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
        throw new Error('config must be a JSON object: ' + configPath);
    }
    const config = Object.assign(defaultConfig(configPath), parsed);
    if (!config.jobs || typeof config.jobs !== 'object' || Array.isArray(config.jobs)) {
        config.jobs = {};
    }
    if (!config.stateDir) {
        config.stateDir = '.scriptsync';
    }
    if (!config.lockStaleMs || Number(config.lockStaleMs) <= 0) {
        config.lockStaleMs = 300000;
    }
    if (!config.pollIntervalMs || Number(config.pollIntervalMs) <= 0) {
        config.pollIntervalMs = 5000;
    }
    if (config.jenkinsUrl) {
        config.jenkinsUrl = String(config.jenkinsUrl).replace(/\/+$/, '');
    }
    return config;
}

function writeConfigFile(configPath, config) {
    if (!config || typeof config !== 'object') {
        throw new Error('config must be a JSON object');
    }
    // Defensive: never persist raw token values inside the config file.
    const copy = Object.assign({}, config);
    delete copy.token;
    delete copy.deviceToken;
    delete copy.rawToken;
    atomicWrite(configPath, JSON.stringify(copy, null, 2) + '\n', 0o600);
}

function configDir(configPath) {
    return path.dirname(path.resolve(configPath));
}

function resolveFromConfig(config, configPath, value) {
    if (!value) {
        return null;
    }
    if (path.isAbsolute(String(value))) {
        return String(value);
    }
    return path.resolve(configDir(configPath), String(value));
}

function statePath(config, configPath) {
    if (config.stateFile) {
        return resolveFromConfig(config, configPath, config.stateFile);
    }
    return path.resolve(configDir(configPath), String(config.stateDir || '.scriptsync'), 'state.json');
}

function lockDirPath(config, configPath, name) {
    const stateDir = path.resolve(configDir(configPath), String(config.stateDir || '.scriptsync'));
    const lockName = name || config.lockName || 'watcher';
    const safeName = String(lockName).replace(/[^A-Za-z0-9._-]+/g, '_') || 'watcher';
    return path.join(stateDir, 'locks', safeName + '.lock');
}

function readState(config, configPath) {
    const file = statePath(config, configPath);
    if (!fs.existsSync(file)) {
        return { jobs: {} };
    }
    try {
        const parsed = JSON.parse(fs.readFileSync(file, 'utf8'));
        if (parsed && typeof parsed === 'object' && parsed.jobs && typeof parsed.jobs === 'object') {
            return parsed;
        }
    } catch (e) {
        // Corrupt state is treated like missing state; the next sync recreates it.
    }
    return { jobs: {} };
}

function writeState(config, configPath, state) {
    const file = statePath(config, configPath);
    atomicWrite(file, JSON.stringify(state, null, 2) + '\n');
}

function atomicWrite(filePath, content, mode) {
    const full = path.resolve(filePath);
    fs.mkdirSync(path.dirname(full), { recursive: true });
    const tmp = full + '.tmp-' + process.pid + '-' + crypto.randomBytes(6).toString('hex');
    const data = content === undefined || content === null ? '' : String(content);
    const options = { encoding: 'utf8' };
    if (mode !== undefined) {
        options.mode = mode;
    }
    fs.writeFileSync(tmp, data, options);
    try {
        if (mode !== undefined && process.platform !== 'win32') {
            try { fs.chmodSync(tmp, mode); } catch (ignored) { /* best effort */ }
        }
        fs.renameSync(tmp, full);
    } catch (e) {
        // Windows cannot always rename over an existing file.
        try {
            fs.rmSync(full, { force: true });
            fs.renameSync(tmp, full);
        } catch (e2) {
            try { fs.rmSync(tmp, { force: true }); } catch (ignored) { /* ignore */ }
            throw e2;
        }
    }
}

function readTextFile(filePath, label) {
    try {
        return fs.readFileSync(path.resolve(filePath), 'utf8');
    } catch (e) {
        throw new Error('cannot read ' + (label || 'file') + ' ' + filePath + ': ' + e.message);
    }
}

function sha256Hex(text) {
    return crypto.createHash('sha256').update(String(text == null ? '' : text), 'utf8').digest('hex');
}

function readDeviceToken(config, configPath, env) {
    const environment = env || process.env;
    if (config.tokenEnv && environment[config.tokenEnv]) {
        const value = String(environment[config.tokenEnv]).trim();
        if (value) {
            return value;
        }
    }
    if (config.tokenFile) {
        const file = resolveFromConfig(config, configPath, config.tokenFile);
        if (file && fs.existsSync(file)) {
            const value = fs.readFileSync(file, 'utf8').trim();
            if (value) {
                return value;
            }
        }
    }
    if (config.token && !config.tokenEnv && !config.tokenFile) {
        return String(config.token).trim();
    }
    return null;
}

function readApiToken(config, configPath, env) {
    const environment = env || process.env;
    if (config.apiTokenEnv && environment[config.apiTokenEnv]) {
        const value = String(environment[config.apiTokenEnv]).trim();
        if (value) {
            return value;
        }
    }
    if (config.apiTokenFile) {
        const file = resolveFromConfig(config, configPath, config.apiTokenFile);
        if (file && fs.existsSync(file)) {
            const value = fs.readFileSync(file, 'utf8').trim();
            if (value) {
                return value;
            }
        }
    }
    if (config.apiToken) {
        return String(config.apiToken).trim();
    }
    return null;
}

function authHeaders(config, configPath, env) {
    const headers = {};
    const deviceToken = readDeviceToken(config, configPath, env);
    if (deviceToken) {
        headers['X-Script-Sync-Token'] = deviceToken;
    }
    const apiToken = readApiToken(config, configPath, env);
    if (config.userId && apiToken) {
        const raw = String(config.userId) + ':' + apiToken;
        headers.Authorization = 'Basic ' + Buffer.from(raw, 'utf8').toString('base64');
    }
    return headers;
}

function apiUrl(config, apiPath) {
    if (!config.jenkinsUrl) {
        throw new Error('jenkinsUrl is required in config');
    }
    const base = String(config.jenkinsUrl).replace(/\/+$/, '');
    const suffix = apiPath.startsWith('/') ? apiPath : '/' + apiPath;
    return base + '/script-sync-api' + suffix;
}

function requestApi(config, configPath, env, method, apiPath, body, extra) {
    return new Promise((resolve, reject) => {
        let url;
        try {
            url = new URL(apiUrl(config, apiPath));
        } catch (e) {
            reject(new Error('invalid Jenkins URL: ' + e.message));
            return;
        }
        const payload = body === undefined || body === null
            ? null : Buffer.from(JSON.stringify(body), 'utf8');
        const headers = Object.assign({
            Accept: 'application/json',
            'User-Agent': 'scriptsync-cli/3.0.0'
        }, authHeaders(config, configPath, env));
        if (payload) {
            headers['Content-Type'] = 'application/json';
            headers['Content-Length'] = String(payload.length);
        }
        if (extra && extra.headers) {
            Object.assign(headers, extra.headers);
        }
        const lib = url.protocol === 'https:' ? https : http;
        const timeout = (extra && extra.timeoutMs) || config.requestTimeoutMs || 60000;
        const req = lib.request({
            protocol: url.protocol,
            hostname: url.hostname,
            port: url.port || undefined,
            path: url.pathname + url.search,
            method,
            headers,
            timeout
        }, (res) => {
            const chunks = [];
            res.on('data', (chunk) => chunks.push(chunk));
            res.on('end', () => {
                const text = Buffer.concat(chunks).toString('utf8');
                let data = null;
                if (text.trim()) {
                    try {
                        data = JSON.parse(text);
                    } catch (e) {
                        data = { raw: text };
                    }
                }
                resolve({ status: res.statusCode || 0, headers: res.headers, data: data || {}, text });
            });
        });
        req.on('timeout', () => {
            req.destroy(new Error('request timed out after ' + timeout + ' ms'));
        });
        req.on('error', (err) => reject(new Error('request to ' + url.origin + url.pathname + ' failed: ' + err.message)));
        if (payload) {
            req.write(payload);
        }
        req.end();
    });
}

function isApiOk(response, data) {
    if (!response || response.status < 200 || response.status >= 300) {
        return false;
    }
    const status = data && typeof data === 'object' ? data.status : undefined;
    return !status || status === 'OK' || status === 'REPORTED' || status === 'APPLIED'
        || status === 'UNCHANGED' || status === 'DRY_RUN' || status === 'SKIPPED'
        || status === 'ACKNOWLEDGED' || status === 'REVOKED';
}

function apiError(response, data) {
    const message = data && data.message ? data.message : (response && response.text) || 'request failed';
    const status = data && data.status ? data.status : ('HTTP_' + (response ? response.status : 0));
    return new Error(status + ': ' + message);
}

function exitForResult(data, response) {
    const status = data && data.status;
    if (status === 'CONFLICT') {
        return EXIT_FOUND;
    }
    if (status === 'VALIDATION_FAILED' || status === 'BAD_REQUEST' || status === 'ERROR'
            || status === 'NOT_FOUND' || status === 'JOB_NOT_FOUND'
            || status === 'FORBIDDEN' || status === 'UNAUTHORIZED') {
        return EXIT_ERROR;
    }
    if (response && response.status >= 400) {
        return EXIT_ERROR;
    }
    return EXIT_OK;
}

function mappingEntries(config, configPath, opts) {
    const entries = [];
    const jobs = config.jobs || {};
    const configBase = configDir(configPath);
    for (const localPath of Object.keys(jobs)) {
        const jobFullName = jobs[localPath];
        if (typeof jobFullName !== 'string' || !jobFullName.trim()) {
            continue;
        }
        entries.push({
            localPath: path.isAbsolute(localPath) ? localPath : path.resolve(configBase, localPath),
            relativePath: localPath,
            jobFullName: jobFullName.trim()
        });
    }
    if (opts && opts.job) {
        const wanted = String(opts.job);
        const filtered = entries.filter((e) => e.jobFullName === wanted || e.relativePath === wanted
            || e.localPath === path.resolve(wanted));
        if (filtered.length) {
            return filtered.map((e) => {
                if (opts.file) {
                    return Object.assign({}, e, { localPath: path.resolve(String(opts.file)) });
                }
                if (opts.out && filtered.length === 1) {
                    return Object.assign({}, e, { outPath: path.resolve(String(opts.out)) });
                }
                return e;
            });
        }
        if (opts.file || opts.out || opts.allowUnmapped) {
            const entry = {
                localPath: path.resolve(String(opts.file || opts.out || wanted)),
                relativePath: String(opts.file || opts.out || wanted),
                jobFullName: wanted
            };
            if (opts.out) {
                entry.outPath = path.resolve(String(opts.out));
            }
            return [entry];
        }
        throw new Error('job not found in config jobs mapping: ' + wanted);
    }
    if (opts && opts.file && entries.length === 1) {
        entries[0] = Object.assign({}, entries[0], { localPath: path.resolve(String(opts.file)) });
    }
    return entries;
}

function selectSingleEntry(config, configPath, opts) {
    const entries = mappingEntries(config, configPath, opts);
    if (entries.length === 0) {
        throw new Error('no job mapping configured; add "jobs" to config or pass --job/--file');
    }
    if (entries.length > 1 && !opts.job) {
        throw new Error('multiple jobs configured; pass --job <jobFullName>');
    }
    return entries[0];
}

function printJson(io, data) {
    io.out(JSON.stringify(data, null, 2) + '\n');
}

function printLine(io, line) {
    io.out(line + '\n');
}

function createIo() {
    return {
        out: (text) => process.stdout.write(text),
        err: (text) => process.stderr.write(text)
    };
}

/* ----------------------------- diff helpers ----------------------------- */

function splitDiffLines(text) {
    const value = text == null ? '' : String(text);
    if (value === '') {
        return [];
    }
    const lines = value.split('\n');
    if (lines.length > 0 && lines[lines.length - 1] === '') {
        lines.pop();
    }
    return lines;
}

function computeLineOps(a, b) {
    // Trim common prefix/suffix to keep the LCS table small.
    let prefix = 0;
    while (prefix < a.length && prefix < b.length && a[prefix] === b[prefix]) {
        prefix++;
    }
    let suffix = 0;
    while (suffix < a.length - prefix && suffix < b.length - prefix
            && a[a.length - 1 - suffix] === b[b.length - 1 - suffix]) {
        suffix++;
    }
    const aMid = a.slice(prefix, a.length - suffix);
    const bMid = b.slice(prefix, b.length - suffix);
    const ops = [];
    for (let i = 0; i < prefix; i++) {
        ops.push({ type: 'equal', line: a[i] });
    }
    const n = aMid.length;
    const m = bMid.length;
    if (n === 0) {
        for (const line of bMid) {
            ops.push({ type: 'insert', line });
        }
    } else if (m === 0) {
        for (const line of aMid) {
            ops.push({ type: 'delete', line });
        }
    } else if (n * m > 4000000) {
        for (const line of aMid) {
            ops.push({ type: 'delete', line });
        }
        for (const line of bMid) {
            ops.push({ type: 'insert', line });
        }
    } else {
        const dp = new Array(n + 1);
        for (let i = 0; i <= n; i++) {
            dp[i] = new Int32Array(m + 1);
        }
        for (let i = n - 1; i >= 0; i--) {
            for (let j = m - 1; j >= 0; j--) {
                dp[i][j] = aMid[i] === bMid[j]
                    ? dp[i + 1][j + 1] + 1
                    : Math.max(dp[i + 1][j], dp[i][j + 1]);
            }
        }
        let i = 0;
        let j = 0;
        while (i < n && j < m) {
            if (aMid[i] === bMid[j]) {
                ops.push({ type: 'equal', line: aMid[i] });
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                ops.push({ type: 'delete', line: aMid[i] });
                i++;
            } else {
                ops.push({ type: 'insert', line: bMid[j] });
                j++;
            }
        }
        while (i < n) {
            ops.push({ type: 'delete', line: aMid[i++] });
        }
        while (j < m) {
            ops.push({ type: 'insert', line: bMid[j++] });
        }
    }
    for (let i = a.length - suffix; i < a.length; i++) {
        ops.push({ type: 'equal', line: a[i] });
    }
    return ops;
}

function unifiedDiff(oldText, newText, oldLabel, newLabel, contextSize) {
    const context = contextSize === undefined ? 3 : contextSize;
    const a = splitDiffLines(oldText);
    const b = splitDiffLines(newText);
    const ops = computeLineOps(a, b);
    if (!ops.some((op) => op.type !== 'equal')) {
        return '';
    }
    // Build annotated operations with old/new line numbers.
    let oldLine = 1;
    let newLine = 1;
    const annotated = ops.map((op) => {
        const item = Object.assign({ oldLine, newLine }, op);
        if (op.type === 'equal') {
            oldLine++;
            newLine++;
        } else if (op.type === 'delete') {
            oldLine++;
        } else {
            newLine++;
        }
        return item;
    });
    const changed = [];
    annotated.forEach((item, index) => {
        if (item.type !== 'equal') {
            changed.push(index);
        }
    });
    const ranges = [];
    for (const index of changed) {
        const start = Math.max(0, index - context);
        const end = Math.min(annotated.length - 1, index + context);
        if (ranges.length && start <= ranges[ranges.length - 1].end + 1) {
            ranges[ranges.length - 1].end = Math.max(ranges[ranges.length - 1].end, end);
        } else {
            ranges.push({ start, end });
        }
    }
    const out = [];
    out.push('--- a/' + (oldLabel || 'local'));
    out.push('+++ b/' + (newLabel || 'remote'));
    for (const range of ranges) {
        const slice = annotated.slice(range.start, range.end + 1);
        const oldCount = slice.filter((x) => x.type !== 'insert').length;
        const newCount = slice.filter((x) => x.type !== 'delete').length;
        const oldStart = slice.find((x) => x.type !== 'insert');
        const newStart = slice.find((x) => x.type !== 'delete');
        const oStart = oldStart ? oldStart.oldLine : 0;
        const nStart = newStart ? newStart.newLine : 0;
        out.push('@@ -' + oStart + ',' + oldCount + ' +' + nStart + ',' + newCount + ' @@');
        for (const item of slice) {
            const prefix = item.type === 'equal' ? ' ' : (item.type === 'delete' ? '-' : '+');
            out.push(prefix + item.line);
        }
    }
    return out.join('\n') + '\n';
}

/* ------------------------------ lock helpers ---------------------------- */

function acquireLock(lockPath, staleMs, meta) {
    const stale = staleMs === undefined ? 300000 : Number(staleMs);
    fs.mkdirSync(path.dirname(lockPath), { recursive: true });
    const tryCreate = () => {
        try {
            fs.mkdirSync(lockPath);
            const owner = Object.assign({
                pid: process.pid,
                host: os.hostname(),
                startedAt: Date.now()
            }, meta || {});
            fs.writeFileSync(path.join(lockPath, 'owner.json'), JSON.stringify(owner), 'utf8');
            return true;
        } catch (e) {
            if (e.code !== 'EEXIST') {
                throw e;
            }
            return false;
        }
    };
    if (!tryCreate()) {
        let age = 0;
        try {
            const stat = fs.statSync(lockPath);
            age = Date.now() - stat.mtimeMs;
            const ownerFile = path.join(lockPath, 'owner.json');
            if (fs.existsSync(ownerFile)) {
                try {
                    const owner = JSON.parse(fs.readFileSync(ownerFile, 'utf8'));
                    if (owner && owner.startedAt) {
                        age = Date.now() - Number(owner.startedAt);
                    }
                    if (owner && owner.pid && owner.host === os.hostname()) {
                        try {
                            process.kill(Number(owner.pid), 0);
                        } catch (killError) {
                            if (killError.code === 'ESRCH') {
                                age = Math.max(age, stale + 1);
                            }
                        }
                    }
                } catch (ignored) { /* corrupt owner file: rely on mtime */ }
            }
        } catch (ignored) { /* lock disappeared */ }
        if (age > stale) {
            try { fs.rmSync(lockPath, { recursive: true, force: true }); } catch (ignored) { /* ignore */ }
            if (!tryCreate()) {
                return null;
            }
        } else {
            return null;
        }
    }
    return {
        path: lockPath,
        release: () => {
            try { fs.rmSync(lockPath, { recursive: true, force: true }); } catch (ignored) { /* ignore */ }
        }
    };
}

/* ------------------------------ commands -------------------------------- */

function makeClient(config, configPath, env) {
    return {
        get: (apiPath, extra) => requestApi(config, configPath, env, 'GET', apiPath, null, extra),
        post: (apiPath, body, extra) => requestApi(config, configPath, env, 'POST', apiPath, body || {}, extra)
    };
}

function query(params) {
    const search = new URLSearchParams();
    for (const key of Object.keys(params)) {
        if (params[key] !== undefined && params[key] !== null) {
            search.set(key, String(params[key]));
        }
    }
    const text = search.toString();
    return text ? '?' + text : '';
}

async function cmdInit(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    if (fs.existsSync(configPath) && !opts.force) {
        throw new Error('config already exists: ' + configPath + ' (pass --force to overwrite)');
    }
    const config = defaultConfig(configPath);
    config.jenkinsUrl = String(opts.url || opts.jenkinsUrl || '').replace(/\/+$/, '');
    config.userId = String(opts.user || opts.userId || '');
    config.apiTokenEnv = String(opts.apiTokenEnv || 'JENKINS_API_TOKEN');
    config.tokenEnv = opts.tokenEnv ? String(opts.tokenEnv) : '';
    config.tokenFile = String(opts.tokenFile || '.scriptsync/token');
    config.stateDir = String(opts.stateDir || '.scriptsync');
    if (opts.pollIntervalMs) {
        config.pollIntervalMs = Number(opts.pollIntervalMs);
    }
    if (opts.lockStaleMs) {
        config.lockStaleMs = Number(opts.lockStaleMs);
    }
    if (opts.jobsFile) {
        const jobs = JSON.parse(readTextFile(opts.jobsFile, 'jobs file'));
        if (!jobs || typeof jobs !== 'object' || Array.isArray(jobs)) {
            throw new Error('jobs file must contain a JSON object mapping local paths to job names');
        }
        config.jobs = jobs;
    }
    writeConfigFile(configPath, config);
    const result = { status: 'OK', config: configPath };
    if (opts.code) {
        const enrolled = await enrollWithConfig(config, configPath, ctx, opts);
        result.enrollment = enrolled;
    }
    printJson(ctx.io, result);
    return EXIT_OK;
}

async function enrollWithConfig(config, configPath, ctx, opts) {
    const code = opts.code === true ? '' : String(opts.code || '');
    const deviceName = String(opts.deviceName || opts.name || os.hostname());
    if (!code) {
        throw new Error('--code is required to enroll a device');
    }
    const client = makeClient(config, configPath, ctx.env);
    const response = await client.post('/enroll', { code, deviceName });
    const data = response.data || {};
    if (response.status !== 200 || data.status !== 'ENROLLED' || !data.token) {
        throw apiError(response, data);
    }
    const tokenFileValue = config.tokenFile || '.scriptsync/token';
    let tokenFile = resolveFromConfig(config, configPath, tokenFileValue);
    if (!path.isAbsolute(tokenFileValue)) {
        const rel = path.relative(configDir(configPath), tokenFile);
        if (rel && !rel.startsWith('..')) {
            tokenFile = path.join(configDir(configPath), tokenFileValue);
        }
    }
    atomicWrite(tokenFile, data.token + '\n', 0o600);
    config.tokenFile = path.isAbsolute(tokenFileValue)
        ? tokenFileValue : (path.relative(configDir(configPath), tokenFile) || tokenFile);
    writeConfigFile(configPath, config);
    return {
        status: 'ENROLLED',
        deviceId: data.deviceId || null,
        deviceName: data.deviceName || deviceName,
        scopes: data.scopes || '',
        tokenFile: tokenFile,
        config: configPath
    };
}

async function cmdEnroll(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    let config = loadConfig(configPath, { required: false });
    if (!fs.existsSync(configPath)) {
        if (!opts.url && !opts.jenkinsUrl) {
            throw new Error('config not found: ' + configPath + ' (run "scriptsync init --url <jenkins-url> --code <code>" first)');
        }
        config.jenkinsUrl = String(opts.url || opts.jenkinsUrl || '').replace(/\/+$/, '');
        config.userId = String(opts.user || opts.userId || '');
        config.apiTokenEnv = String(opts.apiTokenEnv || 'JENKINS_API_TOKEN');
        config.tokenFile = String(opts.tokenFile || '.scriptsync/token');
        config.stateDir = String(opts.stateDir || '.scriptsync');
        writeConfigFile(configPath, config);
    }
    if (opts.url) {
        config.jenkinsUrl = String(opts.url).replace(/\/+$/, '');
    }
    if (opts.tokenFile) {
        config.tokenFile = String(opts.tokenFile);
    }
    const enrolled = await enrollWithConfig(config, configPath, ctx, opts);
    printJson(ctx.io, enrolled);
    return EXIT_OK;
}

async function cmdJobs(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    const response = await client.get('/jobs');
    if (!isApiOk(response, response.data)) {
        throw apiError(response, response.data);
    }
    printJson(ctx.io, response.data);
    return EXIT_OK;
}

async function cmdStatus(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    const entries = mappingEntries(config, configPath, Object.assign({ allowUnmapped: !!opts.job }, opts));
    if (!entries.length) {
        throw new Error('no jobs configured');
    }
    const results = [];
    let exitCode = EXIT_OK;
    for (const entry of entries) {
        const response = await client.get('/status' + query({ job: entry.jobFullName }));
        if (!isApiOk(response, response.data)) {
            results.push({ jobFullName: entry.jobFullName, error: response.data || { raw: response.text } });
            exitCode = exitCode === EXIT_OK ? exitForResult(response.data, response) : exitCode;
        } else {
            results.push(response.data);
        }
    }
    printJson(ctx.io, { status: exitCode === EXIT_OK ? 'OK' : 'ERROR', jobs: results });
    return exitCode;
}

async function cmdPull(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    const entries = mappingEntries(config, configPath, opts);
    if (!entries.length) {
        throw new Error('no jobs configured');
    }
    if (opts.out && entries.length !== 1) {
        throw new Error('--out requires a single job');
    }
    if (opts.out && !entries[0].outPath) {
        entries[0].outPath = path.resolve(ctx.cwd, String(opts.out));
    }
    const state = readState(config, configPath);
    const pulled = [];
    let exitCode = EXIT_OK;
    for (const entry of entries) {
        const response = await client.get('/pull' + query({ job: entry.jobFullName }));
        if (!isApiOk(response, response.data) || typeof response.data?.script !== 'string') {
            ctx.io.err('pull failed for ' + entry.jobFullName + ': ' + (
                response.data && response.data.message ? response.data.message : response.status) + '\n');
            exitCode = EXIT_ERROR;
            continue;
        }
        const data = response.data;
        if (opts.stdout) {
            ctx.io.out(data.script);
            pulled.push({ jobFullName: entry.jobFullName, scriptHash: data.scriptHash || sha256Hex(data.script) });
            continue;
        }
        const target = entry.outPath || entry.localPath;
        const hash = data.scriptHash || sha256Hex(data.script);
        const current = fs.existsSync(target) ? sha256Hex(fs.readFileSync(target, 'utf8')) : null;
        const baseline = !opts.out && state.jobs[entry.jobFullName]?.scriptHash;
        if (current && current !== hash && current !== baseline && opts.force !== true) {
            ctx.io.err('Skipped ' + entry.jobFullName + ': local changes in ' + target
                + '. Review diff before using pull --force.\n');
            if (exitCode === EXIT_OK) exitCode = EXIT_FOUND;
            continue;
        }
        if (current !== hash) atomicWrite(target, data.script);
        if (!opts.out && !opts.noState) {
            state.jobs[entry.jobFullName] = {
                localPath: entry.relativePath, scriptHash: hash, syncedAt: new Date().toISOString()
            };
        }
        pulled.push({ jobFullName: entry.jobFullName, localPath: target, scriptHash: hash });
    }
    if (pulled.length && !opts.stdout && !opts.out && !opts.noState) {
        writeState(config, configPath, state);
    }
    if (!opts.stdout) {
        const status = exitCode === EXIT_FOUND ? 'CONFLICT' : (exitCode === EXIT_OK ? 'OK' : 'ERROR');
        printJson(ctx.io, { status, pulled });
    }
    return exitCode;
}

async function cmdPush(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    const entries = mappingEntries(config, configPath, opts);
    if (!entries.length) {
        throw new Error('no jobs configured');
    }
    const state = readState(config, configPath);
    const results = [];
    let exitCode = EXIT_OK;
    for (const entry of entries) {
        const script = readTextFile(entry.localPath, 'local file');
        let baseHash;
        if (opts.baseHash) {
            baseHash = String(opts.baseHash);
        } else if (!opts.noBaseHash) {
            const remembered = state.jobs[entry.jobFullName];
            if (remembered && remembered.scriptHash) {
                baseHash = remembered.scriptHash;
            } else {
                // Fresh workspace: learn the current server hash before pushing so
                // optimistic concurrency still protects the direct push.
                const status = await client.get('/status' + query({ job: entry.jobFullName }));
                if (status.status === 200 && status.data && status.data.scriptHash) {
                    baseHash = status.data.scriptHash;
                }
            }
        }
        const body = { jobFullName: entry.jobFullName, script };
        if (baseHash) {
            body.baseHash = baseHash;
        }
        const response = await client.post('/push' + query({
            skipValidation: opts.skipValidation ? 'true' : undefined
        }), body);
        const data = response.data || {};
        results.push(Object.assign({ jobFullName: entry.jobFullName }, data));
        if (data.status === 'APPLIED' || data.status === 'UNCHANGED') {
            state.jobs[entry.jobFullName] = {
                localPath: entry.relativePath,
                scriptHash: data.scriptHash || sha256Hex(script),
                syncedAt: new Date().toISOString()
            };
        } else if (data.status === 'CONFLICT') {
            exitCode = exitCode === EXIT_ERROR ? exitCode : EXIT_FOUND;
        } else {
            exitCode = exitCode === EXIT_FOUND ? exitCode : EXIT_ERROR;
        }
    }
    if (!opts.noState) {
        writeState(config, configPath, state);
    }
    printJson(ctx.io, { status: exitCode === EXIT_OK ? 'OK' : (exitCode === EXIT_FOUND ? 'CONFLICT' : 'ERROR'), results });
    return exitCode;
}

async function cmdReport(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    let entry;
    if (opts.job && opts.file) {
        entry = {
            jobFullName: String(opts.job),
            localPath: path.resolve(ctx.cwd, String(opts.file)),
            relativePath: String(opts.file)
        };
    } else {
        entry = selectSingleEntry(config, configPath, opts);
        if (opts.file) {
            entry = Object.assign({}, entry, { localPath: path.resolve(ctx.cwd, String(opts.file)) });
        }
    }
    const script = readTextFile(entry.localPath, 'local file');
    const body = {
        jobFullName: entry.jobFullName,
        script,
        localPath: opts.localPath ? String(opts.localPath) : (entry.relativePath || entry.localPath)
    };
    if (opts.note) {
        body.note = String(opts.note);
    }
    if (opts.branch) {
        body.branch = String(opts.branch);
    }
    if (opts.commitSha) {
        body.commitSha = String(opts.commitSha);
    }
    if (opts.prUrl || opts.pullRequestUrl) {
        body.pullRequestUrl = String(opts.prUrl || opts.pullRequestUrl);
    }
    const response = await client.post('/report', body);
    if (!isApiOk(response, response.data)) {
        printJson(ctx.io, response.data);
        return exitForResult(response.data, response);
    }
    printJson(ctx.io, response.data);
    return EXIT_OK;
}

async function cmdDiff(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    const entries = mappingEntries(config, configPath, opts);
    if (!entries.length) {
        throw new Error('no jobs configured');
    }
    let differences = 0;
    let errors = 0;
    const jsonResults = [];
    for (const entry of entries) {
        const response = await client.get('/pull' + query({ job: entry.jobFullName }));
        if (!isApiOk(response, response.data) || typeof response.data.script !== 'string') {
            errors++;
            ctx.io.err('diff failed for ' + entry.jobFullName + ': ' + (
                response.data && response.data.message ? response.data.message : response.status) + '\n');
            continue;
        }
        const remote = response.data.script;
        const local = fs.existsSync(entry.localPath) ? fs.readFileSync(entry.localPath, 'utf8') : '';
        if (local !== remote) {
            differences++;
            const diffText = unifiedDiff(local, remote, entry.relativePath || entry.localPath, entry.jobFullName);
            if (opts.json) {
                jsonResults.push({ jobFullName: entry.jobFullName, localPath: entry.localPath, diff: diffText });
            } else {
                ctx.io.out(diffText);
            }
        } else if (opts.verbose) {
            printLine(ctx.io, entry.jobFullName + ': no differences');
        }
    }
    if (opts.json) {
        printJson(ctx.io, { status: differences ? 'DIFF' : 'OK', differences, results: jsonResults });
    }
    if (errors > 0) {
        return EXIT_ERROR;
    }
    return differences > 0 ? EXIT_FOUND : EXIT_OK;
}

async function runWatchCycle(config, configPath, ctx, opts, client) {
    const lockPath = lockDirPath(config, configPath, opts.lockName);
    const absoluteLock = lockPath;
    const lock = acquireLock(absoluteLock, config.lockStaleMs, { config: configPath });
    if (!lock) {
        return { status: 'LOCKED', actions: [] };
    }
    try {
        const entries = mappingEntries(config, configPath, opts);
        const state = readState(config, configPath);
        const actions = [];
        let exitCode = EXIT_OK;
        for (const entry of entries) {
            const remembered = state.jobs[entry.jobFullName]?.scriptHash;
            const ifHash = fs.existsSync(entry.localPath) ? remembered : undefined;
            const response = await client.get('/pull' + query({ job: entry.jobFullName, ifHash }));
            const same = ifHash && response.data?.unchanged === true && response.data.scriptHash === ifHash;
            if (!isApiOk(response, response.data) || (!same && typeof response.data?.script !== 'string')) {
                actions.push({
                    jobFullName: entry.jobFullName,
                    action: 'error',
                    message: response.data && response.data.message ? response.data.message : ('HTTP ' + response.status)
                });
                exitCode = EXIT_ERROR;
                continue;
            }
            const remote = response.data.script;
            const remoteHash = response.data.scriptHash || sha256Hex(remote);
            const localExists = fs.existsSync(entry.localPath);
            const local = localExists ? fs.readFileSync(entry.localPath, 'utf8') : null;
            if (!localExists && same) {
                actions.push({ jobFullName: entry.jobFullName, action: 'error', message: 'File removed during pull. Retry.' });
                exitCode = EXIT_ERROR;
                continue;
            }
            if (!localExists) {
                if (!opts.dryRun) {
                    atomicWrite(entry.localPath, remote);
                    state.jobs[entry.jobFullName] = {
                        localPath: entry.relativePath, scriptHash: remoteHash, syncedAt: new Date().toISOString()
                    };
                }
                actions.push({ jobFullName: entry.jobFullName, action: 'pulled', reason: 'local-missing' });
                continue;
            }
            const localHash = sha256Hex(local);
            if (localHash === remoteHash) {
                state.jobs[entry.jobFullName] = {
                    localPath: entry.relativePath, scriptHash: remoteHash, syncedAt: new Date().toISOString()
                };
                actions.push({ jobFullName: entry.jobFullName, action: 'noop' });
                continue;
            }
            if (!remembered) {
                actions.push({ jobFullName: entry.jobFullName, localPath: entry.localPath,
                    action: 'conflict', reason: 'no-baseline',
                    message: 'Review diff, then choose pull --force, push or report.' });
                if (exitCode === EXIT_OK) exitCode = EXIT_FOUND;
                continue;
            }
            if (localHash === remembered) {
                // Local untouched since last sync; remote moved -> fast-forward pull.
                if (!opts.dryRun) {
                    atomicWrite(entry.localPath, remote);
                    state.jobs[entry.jobFullName] = {
                        localPath: entry.relativePath, scriptHash: remoteHash, syncedAt: new Date().toISOString()
                    };
                }
                actions.push({ jobFullName: entry.jobFullName, action: 'pulled', reason: 'remote-changed' });
                continue;
            }
            if (remembered === remoteHash) {
                if (opts.dryRun) {
                    actions.push({ jobFullName: entry.jobFullName, action: 'would-push', baseHash: remoteHash });
                    continue;
                }
                const pushResponse = await client.post('/push' + query({
                    skipValidation: opts.skipValidation ? 'true' : undefined
                }), { jobFullName: entry.jobFullName, script: local, baseHash: remoteHash });
                const pushData = pushResponse.data || {};
                if (pushData.status === 'APPLIED' || pushData.status === 'UNCHANGED') {
                    state.jobs[entry.jobFullName] = {
                        localPath: entry.relativePath,
                        scriptHash: pushData.scriptHash || localHash,
                        syncedAt: new Date().toISOString()
                    };
                    actions.push({ jobFullName: entry.jobFullName, action: 'pushed', result: pushData });
                } else if (pushData.status === 'CONFLICT') {
                    actions.push({ jobFullName: entry.jobFullName, action: 'conflict', result: pushData });
                    exitCode = exitCode === EXIT_ERROR ? exitCode : EXIT_FOUND;
                } else {
                    actions.push({ jobFullName: entry.jobFullName, action: 'error', result: pushData });
                    exitCode = EXIT_ERROR;
                }
                continue;
            }
            // Both local and remote changed since last sync: report local change for review.
            if (opts.dryRun) {
                actions.push({ jobFullName: entry.jobFullName, action: 'would-report' });
                continue;
            }
            const reportResponse = await client.post('/report', {
                jobFullName: entry.jobFullName,
                script: local,
                localPath: entry.relativePath || entry.localPath,
                note: 'watch: local and remote both changed'
            });
            const reportData = reportResponse.data || {};
            if (reportData.status === 'REPORTED') {
                actions.push({ jobFullName: entry.jobFullName, action: 'reported', changeId: reportData.id });
            } else {
                actions.push({ jobFullName: entry.jobFullName, action: 'error', result: reportData });
                exitCode = EXIT_ERROR;
            }
        }
        if (!opts.dryRun) {
            writeState(config, configPath, state);
        }
        return { status: exitCode === EXIT_OK ? 'OK' : (exitCode === EXIT_FOUND ? 'CONFLICT' : 'ERROR'), exitCode, actions };
    } finally {
        lock.release();
    }
}

async function cmdWatch(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    if (opts.once) {
        const result = await runWatchCycle(config, configPath, ctx, opts, client);
        printJson(ctx.io, result);
        return result.exitCode || EXIT_OK;
    }
    const cycles = opts.cycles ? Math.max(1, Number(opts.cycles)) : Infinity;
    const interval = opts.intervalMs ? Number(opts.intervalMs) : Number(config.pollIntervalMs);
    let count = 0;
    let exitCode = EXIT_OK;
    let stopping = false;
    const stop = () => { stopping = true; };
    process.once('SIGINT', stop);
    process.once('SIGTERM', stop);
    while (!stopping && count < cycles) {
        const result = await runWatchCycle(config, configPath, ctx, opts, client);
        printJson(ctx.io, Object.assign({ cycle: count + 1, at: new Date().toISOString() }, result));
        if (result.exitCode === EXIT_ERROR || exitCode === EXIT_OK) {
            exitCode = result.exitCode || EXIT_OK;
        }
        count++;
        if (stopping || count >= cycles) {
            break;
        }
        await new Promise((resolve) => setTimeout(resolve, interval));
    }
    return exitCode;
}

function gitRun(cwd, args) {
    const result = spawnSync('git', args, { cwd, encoding: 'utf8' });
    if (result.error) {
        throw new Error('git ' + args[0] + ' failed: ' + result.error.message);
    }
    return result;
}

function gitMust(cwd, args, allowStatuses) {
    const result = gitRun(cwd, args);
    const allowed = allowStatuses || [0];
    if (!allowed.includes(result.status)) {
        throw new Error('git ' + args.join(' ') + ' failed (' + result.status + '): '
            + ((result.stderr || result.stdout || '').trim()));
    }
    return (result.stdout || '').trim();
}

async function cmdGitReview(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const entry = selectSingleEntry(config, configPath, opts);
    const cwd = path.resolve(ctx.cwd, String(opts.gitDir || opts.cwd || ctx.cwd));
    const script = readTextFile(entry.localPath, 'local file');
    const branch = String(opts.branch || ('script-sync/' + entry.jobFullName.replace(/[^A-Za-z0-9._-]+/g, '-')
        + '-' + new Date().toISOString().replace(/[-:.TZ]/g, '').slice(0, 14)));
    const repoRoot = gitMust(cwd, ['rev-parse', '--show-toplevel']);
    const relFile = path.relative(repoRoot, entry.localPath);
    if (!relFile || relFile.startsWith('..') || path.isAbsolute(relFile)) {
        throw new Error('mapped file is outside the git repository: ' + entry.localPath);
    }
    const currentBranch = gitMust(repoRoot, ['rev-parse', '--abbrev-ref', 'HEAD']);
    if (currentBranch !== branch) {
        const exists = gitRun(repoRoot, ['show-ref', '--verify', '--quiet', 'refs/heads/' + branch]);
        if (exists.status === 0) {
            gitMust(repoRoot, ['checkout', branch]);
        } else {
            gitMust(repoRoot, ['checkout', '-b', branch]);
        }
    }
    gitMust(repoRoot, ['add', '--', relFile]);
    const staged = gitRun(repoRoot, ['diff', '--cached', '--quiet', '--', relFile]);
    if (staged.status === 0 && !opts.allowEmpty) {
        throw new Error('no changes to commit for ' + relFile);
    }
    const message = String(opts.message || ('Script Sync: update ' + entry.jobFullName));
    gitMust(repoRoot, ['commit', '-m', message]);
    const commitSha = gitMust(repoRoot, ['rev-parse', 'HEAD']);
    let pushed = false;
    if (!opts.noPush) {
        const remote = String(opts.remote || 'origin');
        gitMust(repoRoot, ['push', '-u', remote, branch]);
        pushed = true;
    }
    const client = makeClient(config, configPath, ctx.env);
    const body = {
        jobFullName: entry.jobFullName,
        script,
        localPath: entry.relativePath || entry.localPath,
        branch,
        commitSha
    };
    if (opts.prUrl || opts.pullRequestUrl) {
        body.pullRequestUrl = String(opts.prUrl || opts.pullRequestUrl);
    }
    if (opts.note) {
        body.note = String(opts.note);
    }
    const response = await client.post('/report', body);
    if (!isApiOk(response, response.data)) {
        throw apiError(response, response.data);
    }
    printJson(ctx.io, Object.assign({
        status: 'REPORTED',
        branch,
        commitSha,
        pushed,
        report: response.data
    }));
    return EXIT_OK;
}

async function cmdValidate(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    let script;
    if (opts.script !== undefined && opts.script !== true) {
        script = String(opts.script);
    } else if (opts.file) {
        script = readTextFile(path.resolve(ctx.cwd, String(opts.file)), 'script file');
    } else if (opts.stdin) {
        script = fs.readFileSync(0, 'utf8');
    } else {
        const entry = selectSingleEntry(config, configPath, opts);
        script = readTextFile(entry.localPath, 'local file');
    }
    const body = { script };
    if (opts.job) {
        body.jobFullName = String(opts.job);
    }
    const response = await client.post('/validate', body);
    if (!isApiOk(response, response.data)) {
        printJson(ctx.io, response.data);
        return exitForResult(response.data, response);
    }
    printJson(ctx.io, response.data);
    return response.data.valid ? EXIT_OK : EXIT_ERROR;
}

async function cmdExport(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    const limit = opts.limit ? Number(opts.limit) : 100;
    if (!Number.isInteger(limit) || limit < 1 || limit > 100) {
        throw new Error('--limit must be between 1 and 100');
    }
    const jobs = [];
    const unsupported = [];
    const seenUnsupported = new Set();
    let cursor = null;
    let totalInline = 0;
    let guard = 0;
    while (guard++ < 10000) {
        const response = await client.get('/export' + query({ cursor, limit }));
        if (!isApiOk(response, response.data)) {
            printJson(ctx.io, response.data);
            return exitForResult(response.data, response);
        }
        const data = response.data;
        if (Array.isArray(data.jobs)) {
            jobs.push(...data.jobs);
        }
        if (Array.isArray(data.unsupported)) {
            for (const item of data.unsupported) {
                const key = item && item.jobFullName;
                if (!seenUnsupported.has(key)) {
                    seenUnsupported.add(key);
                    unsupported.push(item);
                }
            }
        }
        if (typeof data.totalInline === 'number') {
            totalInline = data.totalInline;
        }
        cursor = data.nextCursor;
        if (!cursor) {
            break;
        }
    }
    const result = { jobs, totalInline, unsupported };
    if (opts.out) {
        atomicWrite(path.resolve(ctx.cwd, String(opts.out)), JSON.stringify(result, null, 2) + '\n');
        printJson(ctx.io, { status: 'OK', out: path.resolve(ctx.cwd, String(opts.out)), jobs: jobs.length });
    } else {
        printJson(ctx.io, result);
    }
    return EXIT_OK;
}

async function cmdImport(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    const input = opts.file
        ? readTextFile(path.resolve(ctx.cwd, String(opts.file)), 'import file')
        : fs.readFileSync(0, 'utf8');
    let parsed;
    try {
        parsed = JSON.parse(input);
    } catch (e) {
        throw new Error('invalid import JSON: ' + e.message);
    }
    let jobs;
    if (Array.isArray(parsed)) {
        jobs = parsed;
    } else if (parsed && Array.isArray(parsed.jobs)) {
        jobs = parsed.jobs;
    } else if (parsed && typeof parsed === 'object') {
        jobs = [parsed];
    } else {
        throw new Error('import JSON must be an object, array, or {jobs:[...]} export');
    }
    const results = [];
    let exitCode = EXIT_OK;
    for (const item of jobs) {
        if (!item || typeof item !== 'object' || typeof item.jobFullName !== 'string'
                || typeof item.script !== 'string') {
            results.push({ jobFullName: item && item.jobFullName, status: 'BAD_REQUEST',
                message: 'each import entry needs jobFullName and script' });
            exitCode = exitCode === EXIT_FOUND ? exitCode : EXIT_ERROR;
            continue;
        }
        const response = await client.post('/import' + query({
            skipValidation: opts.skipValidation ? 'true' : undefined
        }), {
            jobFullName: item.jobFullName,
            script: item.script,
            createMissing: !!opts.createMissing,
            dryRun: !!opts.dryRun
        });
        const data = response.data || {};
        results.push(Object.assign({ jobFullName: item.jobFullName }, data));
        const code = exitForResult(data, response);
        if (code === EXIT_FOUND) {
            exitCode = exitCode === EXIT_ERROR ? EXIT_ERROR : EXIT_FOUND;
        } else if (code !== EXIT_OK) {
            exitCode = exitCode === EXIT_FOUND ? EXIT_FOUND : EXIT_ERROR;
        }
    }
    printJson(ctx.io, { status: exitCode === EXIT_OK ? 'OK' : (exitCode === EXIT_FOUND ? 'CONFLICT' : 'ERROR'), results });
    return exitCode;
}

async function cmdHistory(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    let job = opts.job;
    if (!job) {
        const entries = mappingEntries(config, configPath, opts);
        if (entries.length === 1) {
            job = entries[0].jobFullName;
        }
    }
    if (!job) {
        throw new Error('--job is required');
    }
    const response = await client.get('/history' + query({ job }));
    if (!isApiOk(response, response.data)) {
        printJson(ctx.io, response.data);
        return exitForResult(response.data, response);
    }
    printJson(ctx.io, response.data);
    return EXIT_OK;
}

async function cmdRollback(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    const versionId = opts.versionId || opts.version || opts._[0];
    if (!versionId) {
        throw new Error('--version-id is required');
    }
    const body = { versionId: String(versionId) };
    if (opts.job) {
        body.jobFullName = String(opts.job);
    }
    const response = await client.post('/rollback' + query({
        skipValidation: opts.skipValidation ? 'true' : undefined
    }), body);
    printJson(ctx.io, response.data);
    if (!isApiOk(response, response.data)) {
        return exitForResult(response.data, response);
    }
    return response.data.status === 'CONFLICT' ? EXIT_FOUND : EXIT_OK;
}

async function cmdMerge(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    const id = opts.id || opts._[0];
    if (!id) {
        throw new Error('--id is required');
    }
    let resolutions = null;
    const resolveApplying = opts.resolve !== undefined || opts.apply !== undefined || opts.resolutions !== undefined;
    if (opts.resolve !== undefined && opts.resolve !== true) {
        resolutions = String(opts.resolve).split(',').map((s) => s.trim()).filter(Boolean);
    } else if (opts.resolutions !== undefined && opts.resolutions !== true) {
        resolutions = Array.isArray(opts.resolutions)
            ? opts.resolutions : String(opts.resolutions).split(',').map((s) => s.trim()).filter(Boolean);
    } else if (resolveApplying) {
        const preview = await client.get('/merge' + query({ id }));
        if (!isApiOk(preview, preview.data)) {
            printJson(ctx.io, preview.data);
            return exitForResult(preview.data, preview);
        }
        if (preview.data.conflictCount > 0) {
            printJson(ctx.io, preview.data);
            return EXIT_FOUND;
        }
        resolutions = [];
    }
    if (!resolveApplying) {
        const preview = await client.get('/merge' + query({ id }));
        if (!isApiOk(preview, preview.data)) {
            printJson(ctx.io, preview.data);
            return exitForResult(preview.data, preview);
        }
        printJson(ctx.io, preview.data);
        return preview.data.conflictCount > 0 ? EXIT_FOUND : EXIT_OK;
    }
    const body = { id: String(id), resolutions };
    const response = await client.post('/merge' + query({
        skipValidation: opts.skipValidation ? 'true' : undefined
    }), body);
    printJson(ctx.io, response.data);
    if (!isApiOk(response, response.data)) {
        return exitForResult(response.data, response);
    }
    return response.data.status === 'CONFLICT' ? EXIT_FOUND : EXIT_OK;
}

async function cmdDrift(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    if (opts.ack !== undefined) {
        let alertIds = [];
        if (opts.ack === true) {
            const status = await client.get('/drift');
            if (!isApiOk(status, status.data)) {
                printJson(ctx.io, status.data);
                return exitForResult(status.data, status);
            }
            alertIds = (status.data.alerts || []).filter((a) => !a.acknowledged).map((a) => a.id);
            if (!alertIds.length) {
                printJson(ctx.io, { status: 'ACKNOWLEDGED', acknowledged: [] });
                return EXIT_OK;
            }
        } else {
            alertIds = String(opts.ack).split(',').map((s) => s.trim()).filter(Boolean);
        }
        const results = [];
        let exitCode = EXIT_OK;
        for (const alertId of alertIds) {
            const response = await client.post('/drift', { action: 'ack', alertId });
            results.push(response.data);
            if (!isApiOk(response, response.data)) {
                exitCode = exitForResult(response.data, response);
            }
        }
        printJson(ctx.io, { status: exitCode === EXIT_OK ? 'ACKNOWLEDGED' : 'ERROR', results });
        return exitCode;
    }
    if (opts.check || opts.snapshot) {
        const action = opts.snapshot ? 'snapshot' : 'check';
        const response = await client.post('/drift', { action });
        printJson(ctx.io, response.data);
        if (!isApiOk(response, response.data)) {
            return exitForResult(response.data, response);
        }
        if (action === 'check' && Number(response.data.driftCount || 0) > 0) {
            return EXIT_FOUND;
        }
        return EXIT_OK;
    }
    if (opts.interval !== undefined) {
        const response = await client.post('/drift', {
            action: 'settings', intervalMinutes: opts.interval
        });
        printJson(ctx.io, response.data);
        if (!isApiOk(response, response.data)) {
            return exitForResult(response.data, response);
        }
        return EXIT_OK;
    }
    const response = await client.get('/drift');
    printJson(ctx.io, response.data);
    if (!isApiOk(response, response.data)) {
        return exitForResult(response.data, response);
    }
    return Number(response.data.unacknowledged || 0) > 0 ? EXIT_FOUND : EXIT_OK;
}

async function cmdSnapshot(opts, ctx) {
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const config = loadConfig(configPath);
    const client = makeClient(config, configPath, ctx.env);
    const response = await client.post('/drift', { action: 'snapshot' });
    printJson(ctx.io, response.data);
    if (!isApiOk(response, response.data)) {
        return exitForResult(response.data, response);
    }
    return EXIT_OK;
}

async function backupConfigurations(client, opts, ctx) {
    if (typeof opts.out !== 'string') throw new Error('Use --out <new directory>');
    const dir = path.resolve(ctx.cwd, opts.out);
    const response = await client.get('/jobs');
    if (!isApiOk(response, response.data)) throw apiError(response, response.data);
    const jobs = response.data.jobs.map(item => item.name)
        .filter(name => !opts.folder || name.startsWith(opts.folder + '/')).sort();
    if (!jobs.length) throw new Error('No pipelines found');
    fs.mkdirSync(dir, { mode: 0o700 });
    const entries = [];
    const failed = [];
    for (const job of jobs) {
        const result = await client.get('/configExport' + query({ job }));
        if (!isApiOk(result, result.data) || typeof result.data?.yaml !== 'string') {
            failed.push({ job, error: result.data?.message || result.status });
            continue;
        }
        const file = 'job-' + job.replace(/[^a-zA-Z0-9_-]/g, '_').slice(0, 64) + '-' + sha256Hex(job).slice(0, 16) + '.yaml';
        fs.writeFileSync(path.join(dir, file), result.data.yaml, { flag: 'wx', mode: 0o600 });
        entries.push({ job, file });
    }
    const manifest = { entries, failed };
    atomicWrite(path.join(dir, 'manifest.json'), JSON.stringify(manifest, null, 2) + '\n', 0o600);
    printJson(ctx.io, manifest);
    return failed.length ? EXIT_ERROR : EXIT_OK;
}

async function restoreConfigurations(client, opts, ctx) {
    if (typeof opts.dir !== 'string') throw new Error('Use --dir <backup directory>');
    const dir = path.resolve(ctx.cwd, opts.dir);
    const { entries, failed } = JSON.parse(readTextFile(path.join(dir, 'manifest.json')));
    if (!Array.isArray(entries) || !entries.length || !Array.isArray(failed) || failed.length) {
        throw new Error('Empty or incomplete backup');
    }
    const plans = [];
    const jobs = new Set();
    for (const { job, file } of entries) {
        if (typeof job !== 'string' || !job || jobs.has(job) || typeof file !== 'string'
                || !/^job-[a-zA-Z0-9_-]+[.]yaml$/.test(file) || !fs.lstatSync(path.join(dir, file)).isFile()) {
            throw new Error('Invalid backup entry');
        }
        jobs.add(job);
        const body = { jobFullName: job, yaml: readTextFile(path.join(dir, file)) };
        const result = await client.post('/configImport', body);
        if (result.data?.status !== 'DRY_RUN' || !result.data.previewHash) {
            printJson(ctx.io, { job, error: result.data });
            return EXIT_ERROR;
        }
        plans.push({ body, preview: result.data });
    }
    const hash = sha256Hex(JSON.stringify(plans.map(p => [p.body.jobFullName, p.preview.previewHash])));
    if (opts.apply === undefined) {
        printJson(ctx.io, { status: 'DRY_RUN', previewHash: hash, jobs: plans.map(p => p.preview) });
        return EXIT_OK;
    }
    if (opts.apply !== hash) throw new Error('Backup or destination changed. Preview again.');
    const completed = [];
    for (const { body, preview } of plans) {
        let result;
        try {
            result = await client.post('/configImport', { ...body, apply: true, previewHash: preview.previewHash });
        } catch (error) {
            printJson(ctx.io, { completed, unknown: body.jobFullName, error: error.message });
            return EXIT_ERROR;
        }
        if (!['APPLIED', 'UNCHANGED'].includes(result.data?.status)) {
            printJson(ctx.io, { completed, failed: body.jobFullName, error: result.data });
            return EXIT_ERROR;
        }
        completed.push(body.jobFullName);
    }
    printJson(ctx.io, { completed });
    return EXIT_OK;
}

async function cmdConfiguration(command, opts, ctx) {
    if (opts.dryRun && opts.apply !== undefined) throw new Error('Cannot combine --dry-run with --apply');
    if (opts.job !== undefined && typeof opts.job !== 'string') throw new Error('Missing --job value');
    const configPath = resolveConfigPath(opts, ctx.cwd, ctx.env);
    const client = makeClient(loadConfig(configPath), configPath, ctx.env);
    if (command === 'config-backup') return backupConfigurations(client, opts, ctx);
    if (command === 'config-restore') return restoreConfigurations(client, opts, ctx);
    if (command === 'config-history') {
        if (typeof opts.job !== 'string') throw new Error('Use --job <name>');
        const result = await client.get('/configExport' + query({ job: opts.job }));
        if (!isApiOk(result, result.data)) throw apiError(result, result.data);
        printJson(ctx.io, { job: opts.job, backups: result.data.backups });
        return EXIT_OK;
    }
    if (command === 'config-export') {
        if (typeof opts.job !== 'string' || typeof opts.out !== 'string') {
            throw new Error('config-export requires --job and --out');
        }
        const file = path.resolve(ctx.cwd, opts.out);
        const response = await client.get('/configExport' + query({ job: opts.job }));
        const data = response.data;
        if (!isApiOk(response, data) || typeof data?.yaml !== 'string') throw apiError(response, data);
        if (fs.existsSync(file) && opts.force !== true) throw new Error('File exists. Use --force after reviewing it.');
        atomicWrite(file, data.yaml, 0o600);
        printJson(ctx.io, { job: data.jobFullName, file, dependencies: data.dependencies });
        return EXIT_OK;
    }
    const body = {};
    if (command === 'config-rollback') {
        if (typeof opts.job !== 'string' || typeof opts.id !== 'string') throw new Error('Use --job and --id');
        body.rollbackId = opts.id;
    } else {
        if (typeof opts.file !== 'string') throw new Error('config-import requires --file');
        body.yaml = readTextFile(path.resolve(ctx.cwd, opts.file));
    }
    if (opts.job) body.jobFullName = opts.job;
    if (opts.apply !== undefined) {
        if (!/^[a-f0-9]{64}$/.test(opts.apply)) throw new Error('Run preview first, then pass --apply <previewHash>');
        body.apply = true;
        body.previewHash = opts.apply;
    }
    const result = await client.post('/configImport', body);
    printJson(ctx.io, result.data);
    return isApiOk(result, result.data) ? EXIT_OK : exitForResult(result.data, result) || EXIT_ERROR;
}

function usage() {
    return [
        'Usage: scriptsync <command> [options]',
        '',
        'Config: --config <path> (default .scriptsync.json or SCRIPTSYNC_CONFIG)',
        'Commands:',
        '  config-backup   Export a set of jobs (--out <new directory> [--folder <folder>])',
        '  config-restore  Preview a backup (--dir <directory> [--apply <previewHash>])',
        '  config-history  List job backups (--job <name>)',
        '  config-rollback Preview a previous job configuration (--job <name> --id <id> [--apply <previewHash>])',
        '  config-export   Export full job YAML (--job <name> --out pipeline.yaml [--force])',
        '  config-import   Preview YAML (--file pipeline.yaml [--job <target>]); --apply <previewHash> to write',
        '  init            Write config JSON (--url, --user, --api-token-env, --jobs-file; --force)',
        '  enroll          Exchange --code <code> --device-name <name> for a token saved in tokenFile (0600)',
        '  jobs            List jobs visible to the current credentials',
        '  status          Show job status (--job)',
        '  pull            Pull mapped jobs to local files (--job, --out, --stdout, --force)',
        '  push            Push local files (--job, --file, --base-hash, --no-base-hash, --skip-validation)',
        '  diff            Diff local files vs Jenkins; exits 2 when differences exist (--check)',
        '  report          Report a local change (--job, --file, --note, --branch, --commit-sha, --pr-url)',
        '  watch           Watch/poll mapped jobs with a workspace lock (--once, --cycles, --dry-run)',
        '  git-review      Branch, commit, optional push and report Git/PR metadata',
        '  validate        Validate a script without touching jobs (--file/--job, optional --job)',
        '  export          Paged export of inline jobs (--out, --limit)',
        '  import          Import exported jobs (--file, --create-missing, --dry-run, --skip-validation)',
        '  history         Job version history (--job)',
        '  rollback        Roll back to a history version (--version-id, --job)',
        '  merge           Preview merge (--id); apply with --resolve "local,remote" or --apply',
        '  drift           Drift status; exits 2 when unacknowledged drift exists',
        '  drift --check   Run a drift check; exits 2 when drift is detected',
        '  drift --ack <id>  Acknowledge a drift alert (omit id to ack all)',
        '  snapshot        Record snapshots of all inline jobs',
        '',
        'Exit codes: 0 success, 1 request/usage error, 2 drift/conflict/diff found.',
        ''
    ].join('\n');
}

async function run(argv, options) {
    const ctx = Object.assign({
        cwd: process.cwd(),
        env: process.env,
        io: createIo()
    }, options || {});
    let args = Array.isArray(argv) ? argv.slice() : [];
    let command = args[0];
    if (!COMMANDS.includes(command)) {
        // Allow global options before the command, e.g. `scriptsync --config x pull`.
        const cmdIndex = args.findIndex((arg) => COMMANDS.includes(arg));
        if (cmdIndex > 0) {
            command = args[cmdIndex];
            args = args.slice(0, cmdIndex).concat(args.slice(cmdIndex + 1));
        } else {
            throw new Error('unknown command: ' + (command || '') + ' (run "scriptsync help")');
        }
    } else {
        args = args.slice(1);
    }
    const opts = parseArgs(args);
    if (command === 'help' || opts.help) {
        ctx.io.out(usage());
        return EXIT_OK;
    }
    switch (command) {
        case 'config-backup':
        case 'config-restore':
        case 'config-history':
        case 'config-rollback':
        case 'config-export':
        case 'config-import': return cmdConfiguration(command, opts, ctx);
        case 'init': return cmdInit(opts, ctx);
        case 'enroll': return cmdEnroll(opts, ctx);
        case 'jobs': return cmdJobs(opts, ctx);
        case 'status': return cmdStatus(opts, ctx);
        case 'pull': return cmdPull(opts, ctx);
        case 'push': return cmdPush(opts, ctx);
        case 'diff': return cmdDiff(opts, ctx);
        case 'report': return cmdReport(opts, ctx);
        case 'watch': return cmdWatch(opts, ctx);
        case 'git-review': return cmdGitReview(opts, ctx);
        case 'validate': return cmdValidate(opts, ctx);
        case 'export': return cmdExport(opts, ctx);
        case 'import': return cmdImport(opts, ctx);
        case 'history': return cmdHistory(opts, ctx);
        case 'rollback': return cmdRollback(opts, ctx);
        case 'merge': return cmdMerge(opts, ctx);
        case 'drift': return cmdDrift(opts, ctx);
        case 'snapshot': return cmdSnapshot(opts, ctx);
        default: return EXIT_ERROR;
    }
}

async function main(argv) {
    const io = createIo();
    try {
        const code = await run(argv, { io });
        process.exitCode = code;
    } catch (e) {
        io.err('scriptsync: ' + (e && e.message ? e.message : String(e)) + '\n');
        process.exitCode = EXIT_ERROR;
    }
}

module.exports = {
    EXIT_OK,
    EXIT_ERROR,
    EXIT_FOUND,
    parseArgs,
    loadConfig,
    writeConfigFile,
    defaultConfig,
    resolveConfigPath,
    atomicWrite,
    readState,
    writeState,
    readDeviceToken,
    readApiToken,
    authHeaders,
    sha256Hex,
    unifiedDiff,
    computeLineOps,
    acquireLock,
    lockDirPath,
    run,
    usage
};

if (require.main === module) {
    main(process.argv.slice(2));
}
