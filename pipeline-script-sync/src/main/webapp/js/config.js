(function () {
    'use strict';
    var panel = document.getElementById('pipeline-config');
    function field(id) { return document.getElementById('config-' + id); }
    var job = field('job'), editor = field('text'), history = field('history');
    var status = field('status'), diff = field('diff'), apply = field('apply');
    var preview = null, dirty = false;

    function reset() {
        preview = null;
        apply.disabled = true;
        diff.textContent = '';
        status.textContent = '';
        field('download').disabled = !editor.value;
    }
    function clearHistory() {
        history.options.length = 0;
        history.add(new Option('Select a backup', ''));
        field('undo').disabled = true;
    }
    function busy(value) {
        ['job', 'text', 'load', 'file', 'preview', 'history'].forEach(function (id) { field(id).disabled = value; });
        field('undo').disabled = value || !history.value;
        apply.disabled = value || !preview;
    }
    function request(body) {
        var target = job.value.trim();
        if (!target) { status.textContent = 'Enter a job name first.'; return; }
        reset();
        busy(true);
        status.textContent = 'Checking ' + target + '…';
        var xhr = new XMLHttpRequest();
        xhr.open(body ? 'POST' : 'GET', panel.getAttribute('data-api') +
            (body ? '/configImport' : '/configExport?job=' + encodeURIComponent(target)));
        if (body) {
            xhr.setRequestHeader('Content-Type', 'application/json');
            var crumb = field('crumb');
            if (crumb.name && crumb.value) xhr.setRequestHeader(crumb.name, crumb.value);
        }
        xhr.onloadend = function () {
            busy(false);
            var data;
            try { data = JSON.parse(xhr.responseText); }
            catch (e) { status.textContent = 'Request failed (HTTP ' + xhr.status + '). Reload and try again.'; return; }
            var plugins = data.dependencies ? data.dependencies.plugins.map(function (p) {
                return p.id + '  ' + p.source + ' → ' + (p.installed || 'missing') + '  ' + p.state;
            }).join('\n') : '';
            diff.textContent = plugins + (data.diff ? '\n\n' + data.diff : '');
            if (xhr.status !== 200) {
                status.textContent = (data.message || data.status) + (data.backupId ? ' Backup: ' + data.backupId : '');
                if (data.errors) diff.textContent += '\n' + JSON.stringify(data.errors, null, 2);
                return;
            }
            if (!body) {
                editor.value = data.yaml;
                dirty = false;
                clearHistory();
                data.backups.forEach(function (b) { history.add(new Option(new Date(b.timestamp).toLocaleString(), b.id)); });
                field('download').disabled = false;
                status.textContent = 'Loaded ' + target + '. Check for sensitive values before sharing.';
            } else if (!body.apply) {
                status.textContent = data.changed ? 'Review ' + data.action + ' for ' + target + ' before applying.' : 'No changes.';
                if (data.changed) {
                    preview = body;
                    preview.previewHash = data.previewHash;
                    apply.disabled = false;
                }
            } else {
                clearHistory();
                dirty = false;
                status.textContent = data.status + ' · ' + target + '. Load the job again to refresh YAML and backups.';
                if (body.rollbackId) { editor.value = ''; field('download').disabled = true; }
            }
        };
        xhr.send(body ? JSON.stringify(body) : null);
    }
    job.oninput = function () { reset(); clearHistory(); };
    editor.oninput = function () { dirty = true; reset(); };
    history.onchange = function () { reset(); field('undo').disabled = !history.value; };
    field('load').onclick = function () {
        if (!dirty || window.confirm('Discard local YAML edits?')) request(null);
    };
    field('download').onclick = function () {
        var a = document.createElement('a');
        a.href = URL.createObjectURL(new Blob([editor.value], { type: 'text/yaml;charset=utf-8' }));
        a.download = 'pipeline.yaml';
        a.click();
        setTimeout(function () { URL.revokeObjectURL(a.href); }, 1000);
    };
    field('file').onchange = function () {
        var file = this.files[0];
        this.value = '';
        if (!file || (dirty && !window.confirm('Replace current YAML edits?'))) return;
        reset();
        if (file.size > 2097152) { status.textContent = 'File exceeds 2 MiB.'; return; }
        var reader = new FileReader();
        busy(true);
        reader.onload = function () { editor.value = reader.result; dirty = true; clearHistory(); reset(); };
        reader.onerror = function () { status.textContent = 'Cannot read file.'; };
        reader.onloadend = function () { busy(false); };
        reader.readAsText(file);
    };
    field('preview').onclick = function () { request({jobFullName: job.value.trim(), yaml: editor.value}); };
    field('undo').onclick = function () { request({jobFullName: job.value.trim(), rollbackId: history.value}); };
    apply.onclick = function () {
        if (preview && window.confirm('Apply this full configuration to ' + preview.jobFullName + '?')) {
            preview.apply = true;
            request(preview);
        }
    };
}());
