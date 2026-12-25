import assert from 'node:assert/strict';
import {setTimeout as delay} from 'node:timers/promises';

const repo = 'Kronos-orm/orm-benchmark-project';
const sha = /^[0-9a-f]{40}$/;
const adapters = ['Jdbc', 'Kronos', 'Jpa', 'Jimmer', 'Ktorm', 'Mybatis'];
const flat = ['entity1', 'entity100', 'map1', 'map100', 'scalar1', 'scalar100'];
const relational = [1, 4].flatMap(n => ['page', 'seek', 'join', 'load'].map(op => op + n));
const writes = ['insert1', 'insert100', 'batch1', 'update1', 'delete1'];
const extra = ['lookupHit', 'lookupMiss', 'in10', 'in100', 'firstFiltered', 'filteredPage', 'countChildren', 'grouped'];
const originalPairs = [...flat, ...relational, ...writes];
const workloads = [...originalPairs, ...extra];
const versions = ['kronos', 'kotlin', 'hibernate', 'mybatisPlus', 'jimmer', 'ktorm', 'jmh', 'druid',
    'mysql-jdbc-driver', 'postgresql-jdbc-driver'];

function keys(object, expected) {
    assert(object && typeof object === 'object' && !Array.isArray(object));
    assert.deepEqual(Object.keys(object).sort(), [...expected].sort(), 'Unexpected or missing fields in benchmark');
}

function samples(values, size) {
    assert(Array.isArray(values) && values.length === size, 'Incomplete JMH observations');
    assert(values.every(n => Number.isFinite(n) && n > 0 && n < 1e12), 'Invalid latency');
}

/** Restrict data embedded in the public site to the complete, audited dual schema. */
export function validate(report) {
    keys(report, ['schemaVersion', 'unit', 'publishedAt', 'run', 'benchmark', 'candidate', 'baseline', 'versions', 'databases']);
    assert.equal(report.schemaVersion, 1);
    assert.equal(report.unit, 'us/op');
    assert.match(report.run, /^[1-9]\d{0,19}$/);
    assert.match(report.publishedAt, /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(Z|\+00:00)$/);
    assert(Number.isFinite(Date.parse(report.publishedAt)));
    for (const key of ['benchmark', 'baseline', 'candidate']) assert.match(report[key], sha);
    assert.notEqual(report.baseline, report.candidate);
    keys(report.versions, versions);
    for (const v of Object.values(report.versions)) assert.match(v, /^[\dA-Za-z.-]{1,48}$/);
    keys(report.databases, ['mysql', 'postgres']);
    // The original report paired 19 workloads. The expanded report pairs all
    // 27. Both database shards must use the same complete set in a single run.
    const paired = Object.keys(report.databases.mysql.paired).length === originalPairs.length
        ? originalPairs : workloads;
    for (const [name, db] of Object.entries(report.databases)) {
        keys(db, ['server', 'matrix', 'paired']);
        assert.match(db.server, name === 'mysql' ? /^8\.\d+(\.\d+)?$/ : /^17\.\d+(\.\d+)?$/);
        keys(db.matrix, workloads);
        for (const [id, row] of Object.entries(db.matrix)) {
            keys(row, adapters);
            const count = writes.includes(id) ? id.startsWith('insert') ? 5 : 10 : 3;
            for (const values of Object.values(row)) samples(values, count);
        }
        keys(db.paired, paired);
        for (const [id, row] of Object.entries(db.paired)) {
            keys(row, ['baseline', 'candidate']);
            for (const group of Object.values(row)) {
                assert(Array.isArray(group) && group.length === 5, 'Expected five paired JVM forks');
                // The benchmark uses nine iterations for ExtendedBenchmark
                // reads and five for both flat and supplemental reads.
                const iterations = writes.includes(id) ? 60 : relational.includes(id) ? 9 : 5;
                for (const fork of group) samples(fork, iterations);
            }
        }
    }
    return report;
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

export async function resolveRevision() {
    const ref = await load(`https://api.github.com/repos/${repo}/git/ref/heads/benchmarkresult`);
    assert.equal(ref.ref, 'refs/heads/benchmarkresult');
    assert.match(ref.object.sha, sha);
    return ref.object.sha;
}

export async function download(revision) {
    assert.match(revision, sha);
    return validate(await load(`https://raw.githubusercontent.com/${repo}/${revision}/benchmark.json`));
}
