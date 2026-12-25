import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {appendFileSync, readFileSync} from 'node:fs';
import {pathToFileURL} from 'node:url';

const codacyFiles = ['.codacy.yml', '.codacy.yaml'];
const metadata = new Set([
    ...codacyFiles, '.gitignore', 'LICENSE', 'CODE_OF_CONDUCT.md', 'CONTRIBUTING.md', 'CHANGELOG.md',
    '.github/PULL_REQUEST_TEMPLATE.md', '.github/dependabot.yml', '.github/CODEOWNERS',
    '.github/workflows/greetings.yml', '.github/workflows/stale.yml'
]);

// A module README participates in Dokka. Only the repository-level guides
// and the explicit community files below can skip the website build.
function isMetadata(path) {
    return metadata.has(path) || /^README(?:[-_][\w-]+)?\.md$/i.test(path) ||
        path.startsWith('.agents/skills/') || path.startsWith('.github/ISSUE_TEMPLATE/') ||
        /^assets\/[^/]+\.(?:svg|png|jpe?g|webp|gif)$/i.test(path);
}

function isVerification(path) {
    return path.startsWith('.github/workflows/') || path.startsWith('.github/actions/') ||
        path.startsWith('.github/scripts/') || path === 'detekt.yml' || path.startsWith('kronos-testing/') ||
        /^(?:kronos-[^/]+|plugins\/kronos-native)\/(?:src\/test|test|test@jvm|test@native|testData)\//.test(path);
}

function pathScope(path) {
    if (isMetadata(path)) return 'metadata';
    if (path === 'kronos-docs/deploy-docs.sh' || path === '.github/workflows/deploy-cn-docs.yml') return 'deployment';
    if (path.startsWith('kronos-docs/')) return 'website';
    if (isVerification(path)) return 'verification';
    return 'product';
}

// Combine independent effects. A website edit mixed with a test change needs
// both builds and a site deployment, but cannot create a Maven release.
export function scopeFor(paths) {
    const scopes = new Set(paths.map(pathScope));
    const publish = !paths.length || scopes.has('product');
    const kotlin = publish || scopes.has('verification') || scopes.has('deployment');
    const deploy = publish || scopes.has('website') || scopes.has('deployment');
    const docs = kotlin || deploy;
    const codacy = paths.some(path => codacyFiles.includes(path));
    return {kotlin, docs, publish, deploy, codacy};
}

export function comparison(eventName, event) {
    if (eventName === 'pull_request') {
        return [event.pull_request.base.sha, event.pull_request.head.sha, '--merge-base'];
    }
    if (eventName === 'merge_group') return [event.merge_group.base_sha, event.merge_group.head_sha];
    if (eventName === 'push' && event.ref === 'refs/heads/main' &&
        /^[0-9a-f]{40}$/i.test(event.before ?? '') && !/^0+$/.test(event.before) &&
        /^[0-9a-f]{40}$/i.test(event.after ?? '')) {
        return [event.before, event.after];
    }
    // Release pushes, manual runs and unknown ranges always run the complete suite.
    return null;
}

export function verifyResults(needs) {
    assert.equal(needs.changes?.result, 'success', 'Change detection must succeed');
    const {kotlin, docs} = needs.changes.outputs;
    assert(['true', 'false'].includes(kotlin) && ['true', 'false'].includes(docs), 'Missing CI scope');
    assert(kotlin !== 'true' || docs === 'true', 'Full CI requires documentation checks');
    assert(needs.docs, 'Missing documentation job');
    if (docs === 'true') assert.equal(needs.docs.result, 'success', 'Documentation checks must succeed');
    const allowed = kotlin === 'false' ? ['success', 'skipped'] : ['success'];
    for (const [name, job] of Object.entries(needs)) {
        assert(allowed.includes(job.result), `${name}: ${job.result}`);
    }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    if (process.argv[2] === 'gate') {
        const needs = JSON.parse(process.env.NEEDS_JSON);
        console.log(Object.fromEntries(Object.entries(needs).map(([key, job]) => [key, job.result])));
        verifyResults(needs);
    } else {
        const event = JSON.parse(readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8'));
        const refs = comparison(process.env.GITHUB_EVENT_NAME, event);
        const paths = refs ? execFileSync('git', ['diff', '--name-only', '--no-renames', '-z', ...refs],
            {encoding: 'utf8', maxBuffer: 16 * 1024 * 1024}).split('\0').filter(Boolean) : [];
        const scope = scopeFor(paths);
        for (const [name, enabled] of Object.entries(scope)) {
            appendFileSync(process.env.GITHUB_OUTPUT, `${name}=${enabled}\n`);
        }
        console.log('CI scope:', scope);
    }
}
