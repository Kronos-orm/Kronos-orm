import assert from 'node:assert/strict';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {setTimeout as delay} from 'node:timers/promises';

const repo = 'Kronos-orm/orm-benchmark-project';
// This public seven-adapter measurement has no paired regression run.
const release = {
    revision: '2e6ba75796f8e7a29996cad379283696eaa5cf21',
    publishedAt: '2026-12-26T11:42:11+00:00',
    path: 'reports/query-050/benchmark.json'
};
const sha = /^[0-9a-f]{40}$/;
const originalAdapters = ['Jdbc', 'Kronos', 'Jpa', 'Jimmer', 'Ktorm', 'Mybatis'];
const flat = ['entity1', 'entity100', 'map1', 'map100', 'scalar1', 'scalar100'];
const relational = [1, 4].flatMap(n => ['page', 'seek', 'join', 'load'].map(op => op + n));
const writes = ['insert1', 'insert100', 'batch1', 'update1', 'delete1'];
const extra = ['lookupHit', 'lookupMiss', 'in10', 'in100', 'firstFiltered', 'filteredPage', 'countChildren', 'grouped'];
const originalPairs = [...flat, ...relational, ...writes];
const workloads = [...originalPairs, ...extra];
const originalVersions = ['kronos', 'kotlin', 'hibernate', 'mybatisPlus', 'jimmer', 'ktorm', 'jmh', 'druid',
    'mysql-jdbc-driver', 'postgresql-jdbc-driver'];

function keys(object, expected) {
    assert(object && typeof object === 'object' && !Array.isArray(object));
    assert.deepEqual(Object.keys(object).sort(), [...expected].sort(), 'Unexpected or missing fields in benchmark');
}

function samples(values, size) {
    assert(Array.isArray(values) && values.length === size, 'Incomplete JMH observations');
    assert(values.every(n => Number.isFinite(n) && n > 0 && n < 1e12), 'Invalid latency');
}

function validateWorkloads(matrix, adapters) {
    keys(matrix, workloads);
    for (const [id, row] of Object.entries(matrix)) {
        keys(row, adapters);
        const count = writes.includes(id) ? (id.startsWith('insert') ? 5 : 10) : 3;
        for (const values of Object.values(row)) samples(values, count);
    }
}

function validatePairs(pairs, expected) {
    keys(pairs, expected);
    for (const [id, row] of Object.entries(pairs)) {
        keys(row, ['baseline', 'candidate']);
        const iterations = writes.includes(id) ? 60 : relational.includes(id) ? 9 : 5;
        for (const group of Object.values(row)) {
            assert(Array.isArray(group) && group.length === 5, 'Expected five paired JVM forks');
            for (const fork of group) samples(fork, iterations);
        }
    }
}

function validateMetadata(report) {
    // Version 2 is an all-or-nothing change across every workload and both databases.
    // Historical reports keep their exact schema and never acquire synthetic observations.
    assert([1, 2].includes(report.schemaVersion), 'Unsupported benchmark schema version');
    const adapters = report.schemaVersion === 2 ? [...originalAdapters, 'Exposed'] : originalAdapters;
    const versions = report.schemaVersion === 2 ? [...originalVersions, 'exposed'] : originalVersions;
    assert.equal(report.unit, 'us/op');
    assert.match(report.publishedAt, /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(Z|\+00:00)$/);
    assert(Number.isFinite(Date.parse(report.publishedAt)));
    for (const key of ['benchmark', 'candidate']) assert.match(report[key], sha);
    if (report.schemaVersion === 2 && Object.hasOwn(report.versions, 'mybatisDynamicSql')) {
        versions.push('mybatisDynamicSql');
    }
    keys(report.versions, versions);
    for (const v of Object.values(report.versions)) assert.match(v, /^[\dA-Za-z.-]{1,48}$/);
    keys(report.databases, ['mysql', 'postgres']);
    return adapters;
}

function validateMatrix(report, hasPairs) {
    const adapters = validateMetadata(report);
    // Both databases must use the same set of 19 (historical) or 27 pairs.
    const paired = hasPairs && Object.keys(report.databases.mysql.paired).length === originalPairs.length
        ? originalPairs : workloads;
    for (const [name, db] of Object.entries(report.databases)) {
        keys(db, hasPairs ? ['server', 'matrix', 'paired'] : ['server', 'matrix']);
        assert.match(db.server, name === 'mysql' ? /^8\.\d+(\.\d+)?$/ : /^17\.\d+(\.\d+)?$/);
        validateWorkloads(db.matrix, adapters);
        if (hasPairs) validatePairs(db.paired, paired);
    }
    return report;
}

/** Restrict data embedded in the public site to the complete, audited dual schema. */
export function validate(report) {
    keys(report, ['schemaVersion', 'unit', 'publishedAt', 'run', 'benchmark', 'candidate', 'baseline', 'versions', 'databases']);
    assert.match(report.run, /^[1-9]\d{0,19}$/);
    assert.match(report.baseline, sha);
    assert.notEqual(report.baseline, report.candidate);
    return validateMatrix(report, true);
}

export function validateRelease(report) {
    keys(report, ['schemaVersion', 'unit', 'publishedAt', 'run', 'runtimeSha256', 'benchmark', 'candidate',
        'versions', 'databases', 'readWarmups', 'readIterations']);
    assert.equal(report.readWarmups, 8);
    assert.equal(report.readIterations, 3);
    assert.equal(report.versions.mybatisDynamicSql, '2.0.0');
    assert.equal(report.schemaVersion, 2);
    assert.equal(report.versions.kronos, '0.5.0');
    assert.equal(report.publishedAt, release.publishedAt);
    assert.equal(report.run, 'local-20261226114211');
    assert.match(report.runtimeSha256, /^[0-9a-f]{64}$/);
    return validateMatrix(report, false);
}

/** Resolve once. Only retry transient failures of that request, never switch to an older result. */
async function load(url) {
    for (let attempt = 0; attempt < 3; attempt++) {
        const response = await fetch(url, {signal: AbortSignal.timeout(15000), redirect: 'error',
            headers: {'User-Agent': 'Kronos-ORM-docs'}}).catch(error => {
            if (attempt === 2) throw error;
        });
        if (response?.ok) {
            const text = await response.text();
            assert(text.length <= 900000, 'Oversized benchmark document');
            return JSON.parse(text);
        }
        if (response && response.status < 500 && response.status !== 429 || attempt === 2) {
            throw new Error(`Benchmark fetch failed at ${url} (HTTP ${response?.status})`);
        }
        await delay(1500);
    }
}

// Compare measurement dates, not commit dates. Re-publishing an old run
// must not displace the release data. A broken branch still fails the build.
export function selectRevision(revision, publishedAt) {
    assert.match(revision, sha);
    assert(Number.isFinite(Date.parse(publishedAt)));
    return Date.parse(publishedAt) >= Date.parse(release.publishedAt) ? revision : release.revision;
}

// Query the public Git ref directly. Shared runners may have exhausted the
// unauthenticated REST quota, and this checkout needs no cross-repository token.
async function rollingRevision() {
    const ref = 'refs/heads/benchmarkresult';
    const args = ['ls-remote', '--exit-code', '--refs', `https://github.com/${repo}.git`, ref];
    const run = promisify(execFile);
    for (let attempt = 0; ; attempt++) {
        try {
            const {stdout} = await run('git', args, {
                timeout: 15000, env: {...process.env, GIT_TERMINAL_PROMPT: '0'}
            });
            const [revision, name] = stdout.trim().split('\t');
            assert.equal(name, ref);
            assert.match(revision, sha);
            return revision;
        } catch (error) {
            if (attempt >= 2 || (error.code !== 128 && !error.killed)) throw error;
            await delay(1500);
        }
    }
}

export async function resolveRevision() {
    const revision = await rollingRevision();
    const rolling = await download(revision);
    return selectRevision(revision, rolling.publishedAt);
}

export async function download(revision) {
    assert.match(revision, sha);
    const base = `https://raw.githubusercontent.com/${repo}/${revision}`;
    if (revision === release.revision) return validateRelease(await load(`${base}/${release.path}`));
    return validate(await load(`${base}/benchmark.json`));
}
