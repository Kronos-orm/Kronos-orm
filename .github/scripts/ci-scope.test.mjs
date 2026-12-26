import assert from 'node:assert/strict';
import test from 'node:test';
import {comparison, scopeFor, verifyResults} from './ci-scope.mjs';

const metadata = {kotlin: false, docs: false, publish: false, deploy: false, codacy: false};
const website = {...metadata, docs: true, deploy: true};
const verification = {...metadata, kotlin: true, docs: true};
const product = {...verification, publish: true, deploy: true};

test('root Codacy files require validation but no builds or deployment', () => {
    for (const path of ['.codacy.yml', '.codacy.yaml']) {
        assert.deepEqual(scopeFor([path]), {...metadata, codacy: true});
        assert.deepEqual(scopeFor([path, 'README.MD']), {...metadata, codacy: true});
        assert.deepEqual(scopeFor([path, 'kronos-docs/package.json']), {...website, codacy: true});
        assert.deepEqual(scopeFor([path, 'kronos-core/src/KPojo.kt']), {...product, codacy: true});
    }
});

test('repository metadata skips builds and website changes keep the documentation suite', () => {
    const paths = ['README.MD', 'README-zh_CN.MD', 'CONTRIBUTING.md', 'CHANGELOG.md', '.gitignore',
        'CODE_OF_CONDUCT.md', 'LICENSE', 'assets/logo_dark.png', 'assets/github-star-zoom.svg',
        '.github/ISSUE_TEMPLATE/config.yml', '.github/PULL_REQUEST_TEMPLATE.md', '.github/dependabot.yml',
        '.github/workflows/stale.yml', '.github/workflows/greetings.yml', '.agents/skills/kronos-orm-guide/SKILL.md'];
    assert.deepEqual(scopeFor(paths), metadata);
    for (const path of ['kronos-docs/src/app/app.component.html', 'kronos-docs/package.json',
        'kronos-docs/src/app/docs/zh-CN/3.query/index.md', 'kronos-docs/scripts/benchmark/data.mjs']) {
        assert.deepEqual(scopeFor([path, ...paths]), website);
    }
});

test('tests and CI run the complete gate without publishing release artifacts', () => {
    for (const path of ['kronos-core/test/Unit.kt', 'kronos-core/test@native/Unit.kt', 'kronos-syntax/test@jvm/Unit.kt',
        'kronos-compiler-plugin/testData/basic.kt', 'kronos-codegen/src/test/Fixture.kt', 'plugins/kronos-native/test/Unit.kt',
        'kronos-testing/src/test/Integration.kt', 'detekt.yml', '.github/actions/setup-toolchain/action.yml',
        '.github/workflows/kronos-kmp-testing.yml', '.github/workflows/publish.yml', '.github/scripts/ci-scope.mjs']) {
        assert.deepEqual(scopeFor([path]), verification, path);
        assert.deepEqual(scopeFor([path, 'kronos-docs/README.md']), {...verification, deploy: true}, path);
    }
    for (const path of ['kronos-docs/deploy-docs.sh', '.github/workflows/deploy-cn-docs.yml']) {
        assert.deepEqual(scopeFor([path]), {...verification, deploy: true});
    }
});

test('product changes, unknown paths and empty ranges always require full verification', () => {
    for (const path of ['kronos-core/src/KPojo.kt', 'kronos-core/README.md', 'module.yaml', 'libs.versions.toml',
        'scripts/run', 'unknown-file', 'assets/script.js', 'kronos-core/src/com/test/Model.kt',
        'kronos-core/src/com/kotlinorm/orm/join/Patch.kt', 'scripts/quality.main.kts', 'nested/.codacy.yml']) {
        assert.deepEqual(scopeFor(['kronos-docs/README.md', 'README.md', path]), product, path);
    }
    assert.deepEqual(scopeFor([]), product);
});

test('PRs use the merge base, merge queues and main pushes use their full range', () => {
    assert.deepEqual(comparison('pull_request', {pull_request: {base: {sha: 'base'}, head: {sha: 'head'}}}),
        ['base', 'head', '--merge-base']);
    assert.deepEqual(comparison('merge_group', {merge_group: {base_sha: 'base', head_sha: 'head'}}), ['base', 'head']);
    const before = 'a'.repeat(40), after = 'b'.repeat(40);
    assert.deepEqual(comparison('push', {ref: 'refs/heads/main', before, after}), [before, after]);
    assert.equal(comparison('push', {ref: 'refs/heads/release/0.4.0', before, after}), null);
    assert.equal(comparison('push', {ref: 'refs/heads/main', before: '0'.repeat(40), after}), null);
    assert.equal(comparison('push', {ref: 'refs/heads/main', before: 'unknown', after}), null);
    for (const event of ['push', 'workflow_dispatch', 'workflow_call']) assert.equal(comparison(event, {}), null);
});

const results = (kotlin, docs = 'true') => ({changes: {result: 'success', outputs: {kotlin, docs}}, docs: {result: 'success'},
    jvm: {result: 'success'}, 'unit-receipts': {result: 'success'}, 'kronos-core-coverage': {result: 'success'}});

test('metadata accepts named skipped jobs, never a failed, cancelled or missing check', () => {
    const needs = results('false', 'false');
    needs.docs.result = 'skipped';
    needs.jvm.result = 'skipped';
    assert.doesNotThrow(() => verifyResults(needs));
    for (const result of ['failure', 'cancelled']) {
        assert.throws(() => verifyResults({...needs, docs: {result}}));
        assert.throws(() => verifyResults({...needs, jvm: {result}}));
    }
    assert.throws(() => verifyResults({...needs, docs: undefined}));
    assert.throws(() => verifyResults(results('true', 'false')));
    assert.throws(() => verifyResults(results('false', '')));
});

test('documentation gate accepts skipped Kotlin lanes but rejects failures and cancellations', () => {
    const needs = results('false');
    needs.jvm.result = 'skipped';
    assert.doesNotThrow(() => verifyResults(needs));
    for (const name of Object.keys(needs)) {
        for (const result of ['failure', 'cancelled']) {
            const failed = structuredClone(needs);
            failed[name].result = result;
            assert.throws(() => verifyResults(failed), undefined, `${name}: ${result}`);
        }
    }
    needs.docs.result = 'skipped';
    assert.throws(() => verifyResults(needs));
});

test('full gate requires every lane and change detection cannot be bypassed', () => {
    assert.doesNotThrow(() => verifyResults(results('true')));
    for (const name of Object.keys(results('true'))) {
        const needs = results('true');
        needs[name].result = 'skipped';
        assert.throws(() => verifyResults(needs), undefined, name);
    }
    const needs = results('');
    assert.throws(() => verifyResults(needs));
    assert.throws(() => verifyResults({docs: {result: 'success'}}));
});

test('real Git ranges include every path and both sides of a rename', async () => {
    const {execFileSync} = await import('node:child_process');
    const {mkdtempSync, mkdirSync, writeFileSync, readFileSync, rmSync} = await import('node:fs');
    const {tmpdir} = await import('node:os');
    const {join} = await import('node:path');
    const {fileURLToPath} = await import('node:url');
    const directory = mkdtempSync(join(tmpdir(), 'kronos-ci-scope-'));
    const git = (...args) => execFileSync('git', args, {cwd: directory, encoding: 'utf8'}).trim();
    const commit = () => {
        git('add', '.');
        git('-c', 'user.name=CI Scope Test', '-c', 'user.email=test@example.com', 'commit', '-qm', 'fixture');
        return git('rev-parse', 'HEAD');
    };
    const script = fileURLToPath(new URL('./ci-scope.mjs', import.meta.url));
    const classify = (eventName, event) => {
        const eventPath = join(directory, '.git', 'event.json');
        const output = join(directory, '.git', 'output');
        writeFileSync(eventPath, JSON.stringify(event));
        writeFileSync(output, '');
        execFileSync(process.execPath, [script], {cwd: directory, env: {...process.env,
            GITHUB_EVENT_NAME: eventName, GITHUB_EVENT_PATH: eventPath, GITHUB_OUTPUT: output}});
        const lines = readFileSync(output, 'utf8').trim().split('\n');
        return Object.fromEntries(lines.map(line => {
            const [key, value] = line.split('=');
            assert(['true', 'false'].includes(value));
            return [key, value === 'true'];
        }));
    };
    try {
        git('init', '-q');
        mkdirSync(join(directory, 'kronos-core'));
        mkdirSync(join(directory, 'kronos-docs'));
        writeFileSync(join(directory, 'kronos-core/Model.kt'), 'class Model');
        const base = commit();
        // Avoid GitHub API file limits and preserve filenames containing spaces/newlines.
        for (let index = 0; index < 350; index++) writeFileSync(join(directory, `kronos-docs/page ${index}.md`), '# Guide');
        writeFileSync(join(directory, 'kronos-docs/line\nbreak.md'), '# Guide');
        const docsHead = commit();
        const pr = head => ({pull_request: {base: {sha: base}, head: {sha: head}}});
        assert.deepEqual(classify('pull_request', pr(docsHead)), website);
        assert.deepEqual(classify('merge_group', {merge_group: {base_sha: base, head_sha: docsHead}}), website);
        assert.deepEqual(classify('push', {ref: 'refs/heads/main', before: base, after: docsHead}), website);
        assert.deepEqual(classify('push', {ref: 'refs/heads/release/0.4.0', before: base, after: docsHead}), product);
        writeFileSync(join(directory, '.codacy.yml'), 'exclude_paths: ["kronos-docs/**"]');
        const configHead = commit();
        const configOnly = {...metadata, codacy: true};
        assert.deepEqual(classify('push', {ref: 'refs/heads/main', before: docsHead, after: configHead}), configOnly);
        assert.deepEqual(classify('pull_request', pr(configHead)), {...website, codacy: true});
        git('mv', 'kronos-core/Model.kt', 'kronos-docs/Model.kt');
        const renamedHead = commit();
        assert.deepEqual(classify('pull_request', pr(renamedHead)), {...product, codacy: true});
        assert.deepEqual(classify('push', {ref: 'refs/heads/main', before: configHead, after: renamedHead}), product);
        assert.deepEqual(classify('workflow_dispatch', {}), product);
    } finally {
        rmSync(directory, {recursive: true, force: true});
    }
});
