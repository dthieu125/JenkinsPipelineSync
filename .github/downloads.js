'use strict';

const fs = require('node:fs');

function updateDownloads(readme, release, repo) {
    if (release.draft || release.prerelease) return readme;
    const version = /^v(\d+\.\d+\.\d+)$/.exec(release.tag_name)?.[1];
    if (!version) throw new Error('Expected a stable tag like v2.3.0');
    const base = 'https://github.com/' + repo + '/releases';
    const name = 'pipeline-script-sync-' + version + '.hpi';
    const url = base + '/download/v' + version + '/' + name;
    const asset = release.assets.find(a => a.browser_download_url === url && a.state === 'uploaded' && a.size > 0);
    if (!asset) throw new Error('Upload ' + name + ' to the latest release, then rerun this workflow.');

    const section = readme.match(/^## Download\r?\n[\s\S]*?(?=^## )/m)?.[0];
    const current = section?.match(/^\*\*\[⬇ Download Pipeline Script Sync ([\d.]+) \(\.hpi\)\]\((https:\/\/[^)]+)\).*$/m);
    const previous = section?.match(/^\*\*Previous versions\*\* · (.+)$/m);
    if (!current || !previous) throw new Error('README download links not found');

    const links = previous[1].split(' · ').filter(link => !link.startsWith('[' + version + ' ('));
    if (current[1] !== version) links.unshift('[' + current[1] + ' (.hpi)](' + current[2] + ')');
    const latest = '**[⬇ Download Pipeline Script Sync ' + version + ' (.hpi)](' + url + ')**'
        + ' · [Release notes & SHA-256](' + base + '/tag/v' + version + ') · [All releases](' + base + ')';
    return readme.replace(section, section.replace(current[0], latest)
        .replace(previous[0], '**Previous versions** · ' + links.join(' · ')));
}

if (require.main === module) {
    const before = fs.readFileSync('README.md', 'utf8');
    const after = updateDownloads(before, JSON.parse(fs.readFileSync(0, 'utf8')), process.env.GITHUB_REPOSITORY);
    if (after !== before) fs.writeFileSync('README.md', after);
}

module.exports = updateDownloads;
