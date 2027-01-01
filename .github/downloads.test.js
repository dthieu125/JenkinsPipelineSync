'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const fs = require('node:fs');
const update = require('./downloads');

const repo = 'dthieu125/JenkinsPipelineSync';
const readme = fs.readFileSync('README.md', 'utf8');
const url = 'https://github.com/' + repo + '/releases/download/v999.0.0/pipeline-script-sync-999.0.0.hpi';
const release = { tag_name: 'v999.0.0', assets: [{ browser_download_url: url, size: 123, state: 'uploaded' }] };

test('promotes the new HPI once and keeps all older links', () => {
    const after = update(readme, release, repo);
    const oldLinks = readme.split('## Overview')[0].match(/https:\/\/[^)]+\.hpi/g);
    const previous = after.split('**Previous versions**')[1].split('## Overview')[0];
    assert.ok(after.includes(url));
    assert.ok(after.includes('/releases/tag/v999.0.0'));
    for (const link of oldLinks) assert.ok(previous.includes(link));
    assert.equal(update(after, release, repo), after);
    assert.equal(after.split('## Overview')[1], readme.split('## Overview')[1]);
});

test('ignores drafts and prereleases, rejects missing assets or unexpected tags', () => {
    for (const flag of ['draft', 'prerelease']) {
        assert.equal(update(readme, { ...release, [flag]: true }, repo), readme);
    }
    assert.throws(() => update(readme, { ...release, assets: [] }, repo), /Upload/);
    assert.throws(() => update(readme, { ...release, tag_name: 'other' }, repo), /stable tag/);
});
