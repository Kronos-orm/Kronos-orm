import assert from 'node:assert/strict';
import test from 'node:test';
import {JSDOM} from 'jsdom';
import {validate, download} from './data.mjs';
import {desktop} from './build.mjs';

// Independent schema fixture. No test observations are ever copied into the built site.
function fixture(pairCount = 19) {
    const adapters = ['Jdbc', 'Kronos', 'Jpa', 'Jimmer', 'Ktorm', 'Mybatis'];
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
    return {schemaVersion:1, unit:'us/op', publishedAt:'2026-12-01T00:00:00Z', run:'1', benchmark:'a'.repeat(40),
        baseline:'b'.repeat(40), candidate:'c'.repeat(40),
        versions:Object.fromEntries('kronos kotlin hibernate mybatisPlus jimmer ktorm jmh druid mysql-jdbc-driver postgresql-jdbc-driver'.split(' ').map(k => [k,'1'])),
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

test('offline report toggles databases and units, ranks only ORMs and renders sorted log-scale bars', () => {
    const data = fixture();
    const {window} = new JSDOM(desktop(data,'en'), {runScripts:'dangerously'});
    window.scrollBy = () => {};
    const host = window.document.querySelector('kronos-statistics');
    const find = selector => host.shadowRoot.querySelector(selector);
    const all = selector => host.shadowRoot.querySelectorAll(selector);
    assert.equal(all('.case').length, 27);
    assert.equal(find('.legend .Jdbc'), null);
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
