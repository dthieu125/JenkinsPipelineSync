'use strict';

const vscode = require('vscode');
const path = require('path');
const fs = require('fs');
const os = require('os');
const { spawn } = require('child_process');

let output;
let previewDir;

function workspaceFolder() {
    const folders = vscode.workspace.workspaceFolders;
    if (!folders || !folders.length) {
        throw new Error('Open a workspace folder containing your Script Sync config first.');
    }
    return folders[0].uri.fsPath;
}

function configSetting() {
    return vscode.workspace.getConfiguration('scriptSync');
}

function configPath() {
    const configured = configSetting().get('configPath', '.scriptsync.json');
    return path.isAbsolute(configured) ? configured : path.resolve(workspaceFolder(), configured);
}

function readConfig() {
    const file = configPath();
    if (!fs.existsSync(file)) {
        throw new Error('Script Sync config not found: ' + file);
    }
    try {
        return JSON.parse(fs.readFileSync(file, 'utf8'));
    } catch (e) {
        throw new Error('Invalid Script Sync config JSON: ' + e.message);
    }
}

function configuredJobs() {
    const config = readConfig();
    const jobs = config.jobs || {};
    const cwd = path.dirname(configPath());
    return Object.keys(jobs).map((localPath) => ({
        localPath: path.isAbsolute(localPath) ? localPath : path.resolve(cwd, localPath),
        relativePath: localPath,
        jobFullName: String(jobs[localPath])
    }));
}

function resolveCliInvocation() {
    const settings = configSetting();
    const cliPath = String(settings.get('cliPath', 'node') || 'node');
    const cliScript = String(settings.get('cliScript', 'cli/scriptsync.js') || 'cli/scriptsync.js');
    const cwd = workspaceFolder();
    const base = path.basename(cliPath).toLowerCase();
    if (base === 'node' || base === 'node.exe') {
        const script = path.isAbsolute(cliScript) ? cliScript : path.resolve(cwd, cliScript);
        if (!fs.existsSync(script)) {
            throw new Error('Script Sync CLI not found: ' + script + ' (set scriptSync.cliScript)');
        }
        return { command: cliPath, baseArgs: [script] };
    }
    const resolved = cliPath.includes(path.sep) || cliPath.includes('/')
        ? (path.isAbsolute(cliPath) ? cliPath : path.resolve(cwd, cliPath))
        : cliPath;
    if ((resolved.toLowerCase().endsWith('.js') || resolved.toLowerCase().endsWith('.mjs'))
            && fs.existsSync(resolved)) {
        return { command: process.execPath, baseArgs: [resolved] };
    }
    return { command: resolved, baseArgs: [] };
}

function runCli(args) {
    return new Promise((resolve, reject) => {
        let invocation;
        try {
            invocation = resolveCliInvocation();
        } catch (e) {
            reject(e);
            return;
        }
        const cwd = workspaceFolder();
        const fullArgs = invocation.baseArgs.concat(args, ['--config', configPath()]);
        output.appendLine('> scriptsync ' + fullArgs.slice(invocation.baseArgs.length).join(' '));
        const options = { cwd, env: process.env };
        if (process.platform === 'win32' && /\.(cmd|bat)$/i.test(invocation.command)) {
            options.shell = true;
        }
        const child = spawn(invocation.command, fullArgs, options);
        const stdout = [];
        const stderr = [];
        child.stdout.on('data', (chunk) => stdout.push(chunk));
        child.stderr.on('data', (chunk) => stderr.push(chunk));
        child.on('error', (err) => reject(new Error('Failed to start Script Sync CLI: ' + err.message)));
        child.on('close', (code) => {
            const out = Buffer.concat(stdout).toString('utf8');
            const err = Buffer.concat(stderr).toString('utf8');
            if (out.trim()) {
                output.appendLine(out.trimEnd());
            }
            if (err.trim()) {
                output.appendLine(err.trimEnd());
            }
            resolve({ code: code == null ? 1 : code, stdout: out, stderr: err });
        });
    });
}

async function pickJob() {
    const configured = configSetting().get('job', '');
    if (configured && configured.trim()) {
        return configured.trim();
    }
    const jobs = configuredJobs();
    if (!jobs.length) {
        throw new Error('No jobs configured in "jobs" in ' + configPath() + '.');
    }
    const activeFile = vscode.window.activeTextEditor
        ? vscode.window.activeTextEditor.document.uri.fsPath : null;
    const active = activeFile ? jobs.findIndex(entry => path.relative(entry.localPath, activeFile) === '') : -1;
    if (active > 0) jobs.unshift(jobs.splice(active, 1)[0]);
    if (jobs.length === 1) {
        return jobs[0].jobFullName;
    }
    const items = jobs.map((entry) => ({
        label: entry.jobFullName,
        description: entry.relativePath,
        jobFullName: entry.jobFullName,
        localPath: entry.localPath
    }));
    const picked = await vscode.window.showQuickPick(items, {
        placeHolder: 'Select a Jenkins job'
    });
    return picked ? picked.jobFullName : null;
}

async function withJob(fn) {
    await withErrors(async () => {
        const job = await pickJob();
        if (job) await fn(job);
    });
}

async function offerPreview(job, message) {
    const choice = await vscode.window.showWarningMessage('Script Sync: ' + message, 'Diff Preview');
    if (choice) await previewJob(job);
}

async function withErrors(fn) {
    try {
        await fn();
    } catch (e) {
        const message = e && e.message ? e.message : String(e);
        output.appendLine('ERROR: ' + message);
        vscode.window.showErrorMessage('Script Sync: ' + message);
    }
}

async function commandPull() {
    await withJob(async (job) => {
        const dirty = configuredJobs().some(entry => entry.jobFullName === job &&
            vscode.workspace.textDocuments.some(doc => doc.isDirty && doc.uri.scheme === 'file' &&
                path.relative(entry.localPath, doc.uri.fsPath) === ''));
        if (dirty) {
            throw new Error('Save your edits before pulling ' + job);
        }
        const result = await runCli(['pull', '--job', job]);
        if (result.code === 2) {
            return offerPreview(job, 'Local changes kept for ' + job + '. Review before overwriting.');
        }
        if (result.code !== 0) {
            throw new Error('pull failed with exit code ' + result.code);
        }
        vscode.window.showInformationMessage('Script Sync: pulled ' + job);
    });
}

async function commandPush() {
    await withJob(async (job) => {
        const result = await runCli(['push', '--job', job]);
        if (result.code === 2) {
            return offerPreview(job, 'Push conflict for ' + job + '. Review before merging.');
        }
        if (result.code !== 0) {
            let data;
            try { data = JSON.parse(result.stdout); } catch { /* CLI stderr is shown in Output. */ }
            const issue = data?.results?.find(item => item.errors?.length)?.errors[0];
            if (issue) {
                const location = issue.line ? ':' + issue.line + (issue.column ? ':' + issue.column : '') : '';
                throw new Error(job + location + ' — ' + issue.message);
            }
            throw new Error('Push failed for ' + job + '. See Script Sync Output.');
        }
        vscode.window.showInformationMessage('Script Sync: pushed ' + job);
    });
}

async function commandDiff() {
    await withJob(async (job) => {
        const result = await runCli(['diff', '--job', job]);
        if (result.code === 2) {
            output.show(true);
            vscode.window.showInformationMessage('Script Sync: differences found for ' + job);
        } else if (result.code !== 0) {
            throw new Error('diff failed with exit code ' + result.code);
        } else {
            vscode.window.showInformationMessage('Script Sync: no differences for ' + job);
        }
    });
}

async function commandDiffPreview() {
    await withJob(previewJob);
}

async function previewJob(job) {
    const jobs = configuredJobs();
    const entry = jobs.find((item) => item.jobFullName === job);
    if (!entry) {
        throw new Error('Job "' + job + '" is not mapped to a local file in ' + configPath());
    }
    if (!fs.existsSync(entry.localPath)) {
        throw new Error('Local file does not exist yet: ' + entry.localPath + ' (run Pull first)');
    }
    const safe = job.replace(/[^A-Za-z0-9._-]+/g, '_');
    if (!previewDir) previewDir = fs.mkdtempSync(path.join(os.tmpdir(), 'scriptsync-'));
    const remoteFile = path.join(previewDir, safe + '-' + Date.now() + '.groovy');
    const result = await runCli(['pull', '--job', job, '--out', remoteFile, '--no-state']);
    if (result.code !== 0) {
        throw new Error('could not load remote script (exit ' + result.code + ')');
    }
    const left = vscode.Uri.file(entry.localPath);
    const right = vscode.Uri.file(remoteFile);
    await vscode.commands.executeCommand('vscode.diff', left, right,
        job + ' (Local ↔ Jenkins)', { preview: true });
}

async function commandReport() {
    await withJob(async (job) => {
        const note = await vscode.window.showInputBox({
            prompt: 'Optional note for the reported change',
            placeHolder: 'Describe the local change (optional)'
        });
        if (note === undefined) return;
        const args = ['report', '--job', job];
        if (note && note.trim()) {
            args.push('--note', note.trim());
        }
        const result = await runCli(args);
        if (result.code !== 0) {
            throw new Error('report failed with exit code ' + result.code);
        }
        vscode.window.showInformationMessage('Script Sync: reported ' + job);
    });
}

async function commandStatus() {
    await withErrors(async () => {
        const result = await runCli(['status']);
        if (result.code !== 0) {
            throw new Error('status failed with exit code ' + result.code);
        }
        output.show(true);
        vscode.window.showInformationMessage('Script Sync: status refreshed (see Output panel)');
    });
}

function activate(context) {
    output = vscode.window.createOutputChannel('Script Sync');
    context.subscriptions.push(output);
    const register = (id, handler) => {
        context.subscriptions.push(vscode.commands.registerCommand(id, handler));
    };
    register('scriptSync.pull', commandPull);
    register('scriptSync.push', commandPush);
    register('scriptSync.diff', commandDiff);
    register('scriptSync.diffPreview', commandDiffPreview);
    register('scriptSync.report', commandReport);
    register('scriptSync.status', commandStatus);
}

function deactivate() {
    if (previewDir) fs.rmSync(previewDir, { recursive: true, force: true });
}

module.exports = {
    activate,
    deactivate,
    // Exported for static checks; not part of the public VS Code API surface.
    _internals: { readConfig, configuredJobs, resolveCliInvocation }
};
