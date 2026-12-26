/* eslint-disable @salesforce/aura/ecma-intrinsics, es-x/no-arrow-functions, es-x/no-object-fromentries, es-x/no-string-prototype-repeat, lodash/prefer-lodash-method -- Node 24 ESM, native platform APIs. */
import assert from 'node:assert/strict';
import test from 'node:test';
import {JSDOM} from 'jsdom';
import {validate, validateRelease, selectRevision, download} from './data.mjs';
import {desktop, overview, renderer} from './build.mjs';

// Independent schema fixture. No test observations are ever copied into the built site.
function fixture(pairCount = 19, schemaVersion = 1) {
    const adapters = ['Jdbc', 'Kronos', 'Jpa', 'Jimmer', 'Ktorm', 'Mybatis'];
    if (schemaVersion === 2) adapters.push('Exposed');
    const rows = 'entity1 entity100 map1 map100 scalar1 scalar100 page1 seek1 join1 load1 page4 seek4 join4 load4 insert1 insert100 batch1 update1 delete1 lookupHit lookupMiss in10 in100 firstFiltered filteredPage countChildren grouped'.split(' ');
    const matrix = {}, paired = {};
    rows.forEach((name, i) => {
        const write = i >= 14 && i < 19;
        const n = write ? i < 16 ? 5 : 10 : 3;
        matrix[name] = Object.fromEntries(adapters.map((a, index) => [a, Array.from({length:n}, (_,j) => j+1+index)]));
        if (i >= pairCount) return;
        const group = () => Array.from({length:5}, () => Array(write ? 60 : i < 6 || i >= 19 ? 5 : 9).fill(1));
        paired[name] = {baseline:group(), candidate:group()};
    });
    const versions = Object.fromEntries('kronos kotlin hibernate mybatisPlus jimmer ktorm jmh druid mysql-jdbc-driver postgresql-jdbc-driver'.split(' ').map(k => [k,'1']));
    if (schemaVersion === 2) versions.exposed = '1.2.3';
    return {schemaVersion, unit:'us/op', publishedAt:'2026-12-01T00:00:00Z', run:'1', benchmark:'a'.repeat(40),
        baseline:'b'.repeat(40), candidate:'c'.repeat(40),
        versions,
        databases:{mysql:{server:'8.0.46',matrix,paired},postgres:{server:'17.2',matrix:structuredClone(matrix),paired:structuredClone(paired)}}};
}

test('accept only matching complete 19- or 27-workload pairs across both engines', () => {
    validate(fixture(19));
    validate(fixture(27));
    for (let count = 20; count < 27; count++) {
        assert.throws(() => validate(fixture(count)));
    }
    for (const engine of ['mysql', 'postgres']) {
        const mixed = fixture(27);
        mixed.databases[engine].paired = fixture(19).databases[engine].paired;
        assert.throws(() => validate(mixed));

        const substituted = fixture(19);
        const pairs = substituted.databases[engine].paired;
        pairs.grouped = pairs.entity1;
        delete pairs.entity1;
        assert.throws(() => validate(substituted));

        const incomplete = fixture(27);
        incomplete.databases[engine].paired.countChildren.baseline.pop();
        assert.throws(() => validate(incomplete));
        const wrongIterations = fixture(27);
        wrongIterations.databases[engine].paired.grouped.candidate[0] = Array(9).fill(1);
        assert.throws(() => validate(wrongIterations));
    }
});

test('reject partial, unsafe, and incomparable input before build', async () => {
    validate(fixture());
    for (const alter of [
        d => delete d.databases.postgres,
        d => d.databases.mysql.matrix.batch1.Jpa.pop(),
        d => d.databases.mysql.matrix.entity1.Jdbc[0] = NaN,
        d => d.databases.mysql.paired.seek4.candidate.pop(),
        d => d.versions.kotlin = '</script>',
        d => d.unit = 'ms/op',
        d => d.jvmArgs = ['untrusted'],
    ]) {
        const d = fixture();
        alter(d);
        assert.throws(() => validate(d));
    }
    await assert.rejects(download('benchmarkresult'));
});

test('schema 2 requires a version and complete Exposed samples, schema 1 rejects both', () => {
    for (const count of [19, 27]) validate(fixture(count, 2));
    for (const version of [0, 3, '2', null]) {
        assert.throws(() => validate({...fixture(27, 2), schemaVersion: version}));
    }
    const v1 = fixture();
    assert.throws(() => validate({...v1, schemaVersion: 2}));
    assert.throws(() => validate({...v1, versions: {...v1.versions, exposed: '1.2.3'}}));
    v1.databases.mysql.matrix.grouped.Exposed = [1, 2, 3];
    assert.throws(() => validate(v1));
    for (const alter of [
        d => delete d.versions.exposed,
        d => d.versions.exposed = 'bad<script>',
        d => delete d.databases.mysql.matrix.seek4.Exposed,
        d => d.databases.postgres.matrix.entity1.Exposed[1] = 0,
        d => d.databases.mysql.matrix.insert100.Exposed.pop(),
        d => d.databases.postgres.matrix.update1.Exposed.push(2),
        d => d.databases.mysql.matrix.entity1.Unexpected = [1, 2, 3],
        d => delete d.databases.postgres.matrix.grouped.Ktorm,
        d => d.databases.mysql.paired = fixture(19, 2).databases.mysql.paired,
    ]) {
        const data = fixture(27, 2);
        alter(data);
        assert.throws(() => validate(data));
    }
});

for (const [version, count] of [[1, 324], [2, 378]]) {
    test(`version ${version} overview and report share all ${count} unrounded means`, () => {
        const input = fixture(27, version);
        input.versions.kronos = '0.5.0';
        input.databases.mysql.matrix.grouped.Kronos = [1, 1, 2];
        input.databases.postgres.matrix.grouped.Kronos = [2, 2, 1];
        const original = structuredClone(input);
        const data = validate(input);
        const summary = overview(data);
        assert.deepEqual(Object.keys(summary).sort(), ['databases', 'versions']);
        assert.deepEqual(summary.versions, {kronos: '0.5.0'});
        assert.deepEqual(Object.keys(summary.databases).sort(), ['mysql', 'postgres']);
        assert.equal(summary.databases.mysql.means.grouped.Kronos, 4 / 3);
        assert.equal(summary.databases.postgres.means.grouped.Kronos, 5 / 3);
        let seen = 0;
        for (const [engine, {server, matrix}] of Object.entries(data.databases)) {
            const db = summary.databases[engine];
            assert.deepEqual(Object.keys(db).sort(), ['means', 'server']);
            assert.equal(db.server, server);
            assert.deepEqual(Object.keys(db.means).sort(), Object.keys(matrix).sort());
            for (const [id, row] of Object.entries(matrix)) {
                assert.deepEqual(Object.keys(db.means[id]).sort(), Object.keys(row).sort());
                for (const [adapter, samples] of Object.entries(row)) {
                    seen++;
                    const expected = samples.reduce((a, b) => a + b, 0) / samples.length;
                    assert.equal(db.means[id][adapter], expected, `${engine} ${id} ${adapter}`);
                }
            }
        }
        assert.equal(seen, count);
        const versions = version === 2 ? {...summary.versions, exposed: '1.2.3'} : summary.versions;
        const literal = JSON.stringify({benchmark: data.benchmark, versions, databases: summary.databases});
        assert.ok(renderer(data).includes(`const report = ${literal};`));
        assert.deepEqual(data, original);
    });
}

test('offline report toggles databases and units, ranks only ORMs and renders sorted log-scale bars', () => {
    const data = fixture();
    const {window} = new JSDOM(desktop(data,'en'), {runScripts:'dangerously'});
    window.scrollBy = () => {};
    const host = window.document.querySelector('kronos-statistics');
    const find = selector => host.shadowRoot.querySelector(selector);
    const all = selector => host.shadowRoot.querySelectorAll(selector);
    assert.equal(all('.case').length, 27);
    assert.equal(find('.legend .Jdbc'), null);
    assert.equal(find('.Exposed'), null);
    assert.equal(find('.division th').colSpan, 7);
    assert.equal(all('.legend b').length, 5);
    assert.equal(find('.legend b').textContent,'27');
    assert.equal(find('.case td').style.background,'');
    find('[data-key=postgres]').click();
    assert.match(find('.head h2').textContent,/PostgreSQL 17.2/);
    find('[data-key=true]').click();
    assert.equal(find('.case td b').textContent,'1.50×');
    find('[data-key=entity1]').click();
    assert.equal(find('.comparison.Jdbc span').textContent,'2.00');
    assert.equal(all('.comparison .track i').length, 6);
    assert.equal(find('.comparison.Kronos strong').textContent, '1.50×');
    assert.equal(find('.comparison.Jdbc i').style.width, find('.detail').style.getPropertyValue('--tick'));
    assert.deepEqual([...all('.axis div span')].map(e => e.textContent), ['0.5×','1×','2×','4×']);
    assert.equal(find('.head p').textContent, 'Kronos 1');
    assert.equal(find('.detail').textContent.includes('IQR'),false);
    find('[data-action=filter][data-key="5"]').click();
    assert.equal(all('.case').length,5);
    find('[data-key=batch1]').click();
    assert.equal(all('.comparison .track i').length,6);
    assert.equal(find('footer, a[download], .leaders p, .mast span'),null);
    assert.equal(all('.detail a').length,6);
    assert.match(find('.key').textContent,/median/);
    host.lang = 'zh-CN';
    assert.equal(find('h1').textContent,'ORM 性能对比');
    assert.equal(find('footer, a[download], .leaders p, .mast span'),null);
    assert.match(find('.key').textContent,/中位耗时/);
    window.close();
});

test('colors use the five ORM means while numeric ratios remain relative to JDBC', () => {
    const data = fixture();
    const row = data.databases.mysql.matrix.entity1;
    for (const [adapter, value] of Object.entries({Jdbc:10, Kronos:100, Jpa:97, Jimmer:103, Ktorm:90, Mybatis:120})) {
        row[adapter] = Array(3).fill(value);
    }
    const {window} = new JSDOM(desktop(data,'en'), {runScripts:'dangerously'});
    const root = window.document.querySelector('kronos-statistics').shadowRoot;
    const cells = () => [...root.querySelectorAll('[data-row="entity1"] td')];
    const directions = () => cells().map(td => td.dataset.speed ?? '');
    assert.deepEqual(directions(), ['', '', '', '', 'faster', 'slower']);
    assert.match(cells()[4].title, /ORM median 100.00/);
    assert.equal(cells()[0].style.length, 0);
    root.querySelector('[data-key=true]').click();
    assert.deepEqual(directions(), ['', '', '', '', 'faster', 'slower']);
    assert.equal(cells()[4].textContent.trim(), '9.00×');
    assert.equal(cells()[0].textContent.trim(), '1.00×');
    window.close();
});

test('Exposed participates in ORM wins, even medians and every comparison while JDBC remains the reference', () => {
    const data = fixture(27, 2);
    const {matrix} = data.databases.mysql;
    // JDBC is fastest overall. Two ORMs tie at 20. Median of 20, 20, 80, 120, 130, 140 is 100.
    for (const [adapter, value] of Object.entries({Jdbc:10, Kronos:20, Jpa:80, Jimmer:120, Ktorm:130, Mybatis:140, Exposed:20})) {
        matrix.entity1[adapter] = Array(3).fill(value);
    }
    matrix.grouped.Exposed = [1, 1, 1];
    const {window} = new JSDOM(desktop(validate(data), 'en'), {runScripts:'dangerously'});
    window.scrollBy = () => {};
    const host = window.document.querySelector('kronos-statistics');
    const root = host.shadowRoot;
    const find = selector => root.querySelector(selector);
    const all = selector => root.querySelectorAll(selector);
    const wins = name => find(`.legend .${name}`).parentElement.nextElementSibling.textContent;
    assert.equal(find('.head p').textContent, 'Kronos 1');
    assert.equal(all('.legend b').length, 6);
    assert.equal(find('.legend .Jdbc'), null);
    assert.equal(wins('Exposed'), '1.5');
    assert.equal(wins('Kronos'), '25.5');
    assert.equal(all('.figure .Exposed').length, 6);
    assert.equal(all('thead th').length, 8);
    assert.equal(find('thead .Exposed').parentElement.title, 'Exposed 1.2.3');
    assert.equal(find('.division th').colSpan, 8);
    assert.equal(all('.case td[data-adapter=Exposed]').length, 27);
    const first = find('[data-row=entity1]');
    assert.equal(first.querySelectorAll('td b').length, 2);
    assert.equal(first.querySelector('[data-adapter=Exposed]').dataset.speed, 'faster');
    assert.match(first.querySelector('[data-adapter=JPA]').title, /ORM median 100\.00/);
    assert.equal(first.querySelector('[data-adapter=JDBC]').dataset.speed, undefined);
    find('[data-key=entity1]').click();
    assert.equal(find('.more').colSpan, 8);
    assert.equal(all('.detail a').length, 7);
    assert.equal(find('.comparison.Exposed strong').textContent, '2.00×');
    assert.ok(find('.comparison.Exposed a').href.endsWith(
        `/blob/${data.benchmark}/exposed-benchmark/src/main/kotlin/com/kotlinorm/exposedBenchmark/ExposedExecutor.kt`));
    find('[data-key=grouped]').click();
    assert.ok(find('.comparison.Exposed a').href.endsWith(
        `/blob/${data.benchmark}/exposed-benchmark/src/main/kotlin/com/kotlinorm/ext/ExposedExtended.kt`));
    find('[data-key=postgres]').click();
    assert.equal(wins('Exposed'), '0');
    assert.equal(wins('Kronos'), '27');
    find('[data-key=true]').click();
    assert.equal(find('[data-row=entity1] td[data-adapter=Exposed]').textContent.trim(), '4.00×');
    host.lang = 'zh-CN';
    assert.equal(all('.legend b').length, 6);
    assert.doesNotMatch(find('.key').textContent, /五种/);
    window.close();
});

test('only the complete pinned matrix can replace an older paired run', () => {
    const data = fixture(27, 2);
    delete data.baseline;
    for (const db of Object.values(data.databases)) delete db.paired;
    data.versions.kronos = '0.5.0';
    data.publishedAt = '2026-12-26T11:42:11+00:00';
    data.run = 'local-20261226114211';
    data.readWarmups = 8;
    data.readIterations = 3;
    data.versions.mybatisDynamicSql = '2.0.0';
    data.runtimeSha256 = 'f'.repeat(64);
    validateRelease(data);
    assert.throws(() => validate(data));
    assert.throws(() => validateRelease({...data, run: 'local-20261225042930'}));
    assert.throws(() => validateRelease({...data, readWarmups: 2}));
    assert.throws(() => validateRelease({...data, readIterations: 1}));
    assert.throws(() => validateRelease({...data, runtimeSha256: 'bad'}));
    assert.throws(() => validateRelease({...data, baseline: 'b'.repeat(40)}));
    data.databases.postgres.matrix.grouped.Exposed.pop();
    assert.throws(() => validateRelease(data));
});

test('new rolling measurements supersede the release by publication time', () => {
    const tip = 'a'.repeat(40);
    assert.notEqual(selectRevision(tip, '2026-12-26T11:42:10Z'), tip);
    assert.equal(selectRevision(tip, '2026-12-26T11:42:11Z'), tip);
    assert.equal(selectRevision(tip, '2026-12-27T00:00:00Z'), tip);
    assert.throws(() => selectRevision(tip, 'invalid'));
});
