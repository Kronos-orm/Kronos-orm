/* eslint-disable es-x/no-arrow-functions, lodash/prefer-lodash-method -- Node 24 ESM, native platform APIs. */
/**
 * Self-contained so the Angular route, static docs and offline file share exact math
 * and interactions. Only the validated numeric report crosses the build boundary.
 */
export function mount(shadow, report, css, language) {
    const host = shadow.host;
    const offline = host.hasAttribute('standalone');
    const zh = language === 'zh-CN';
    const translate = (english, chinese) => zh ? chinese : english;
    const repo = 'https://github.com/Kronos-orm/orm-benchmark-project';
    const names = {Jdbc:'JDBC', Kronos:'Kronos', Jpa:'JPA', Jimmer:'Jimmer', Ktorm:'Ktorm', Mybatis:'MyBatis'};
    if (report.versions.exposed) names.Exposed = 'Exposed';
    const adapters = Object.keys(names);
    const orms = adapters.filter(a => a !== 'Jdbc');
    const engines = {mysql:'MySQL', postgres:'PostgreSQL'};
    const groups = [
        [translate('Single-table reads', '单表查询'), ['entity1','entity100','map1','map100','scalar1','scalar100']],
        [translate('Lookup & filtering', '查找与筛选'), ['lookupHit','lookupMiss','in10','in100','firstFiltered','filteredPage']],
        [translate('Pagination & relations', '分页与关联'), ['page1','seek1','join1','load1']],
        [translate('Concurrent reads', '并发读取'), ['page4','seek4','join4','load4']],
        [translate('Aggregates', '聚合查询'), ['countChildren','grouped']],
        [translate('Transactional writes', '事务写入'), ['insert1','insert100','batch1','update1','delete1']]
    ];
    const labels = {
        entity:translate('Entity','实体'), map:'Map', scalar:translate('Single column','单列'), insert:translate('Row-wise insert','逐条插入'),
        page:translate('Offset pagination','偏移分页'), seek:translate('Keyset pagination','游标分页'), join:'JOIN',
        load:translate('Relation loading','关联加载'), batch:translate('Batch insert','批量插入'), update:translate('Range update','范围更新'),
        delete:translate('Range delete','范围删除'), lookupHit:translate('Key hit','主键命中'), lookupMiss:translate('Key miss','主键未命中'),
        in10:'IN · 10', in100:'IN · 100', firstFiltered:translate('First match','筛选首行'), filteredPage:translate('Filtered page','筛选分页'),
        countChildren:'COUNT', grouped:'GROUP BY · COUNT'
    };
    const operation = id => labels[id] ? id : id.replace(/\d+$/, '');
    function title(id) {
        const op = operation(id);
        if (['entity','map','scalar','insert','batch','update','delete'].includes(op)) {
            const n = ['batch','update','delete'].includes(op) ? 100 : Number(id.slice(op.length));
            return labels[op] + ' · ' + n + translate(n === 1 ? ' row' : ' rows',' 行');
        }
        return labels[op];
    }

    // Each link targets the exact adapter revision that produced the measurements.
    function source(orm, id) {
        const base = ['entity','map','scalar','insert'].includes(operation(id));
        let file;
        if (orm === 'Jdbc') {
            file = 'src/main/java/com/kotlinorm/' + (base ? 'benchmark/JdbcExecutor.java' : 'ext/JdbcExtended.java');
        } else {
            const folder = orm.toLowerCase();
            const root = folder + '-benchmark/src/main/kotlin/com/';
            const executor = orm === 'Ktorm' ? 'KtromExecutor' : orm === 'Jimmer' ? 'JimmerBenchmark' : orm + 'Executor';
            file = root + (base ? (orm === 'Ktorm' ? 'kolinorm/' : 'kotlinorm/') + folder + 'Benchmark/' + executor
                : 'kotlinorm/ext/' + orm + 'Extended') + '.kt';
        }
        return repo + '/blob/' + report.benchmark + '/' + file;
    }

    const avg = values => values.reduce((a,b) => a+b,0) / values.length;
    const geometric = values => Math.exp(avg(values.map(Math.log)));
    const number = (value, digits = 2) => value.toLocaleString('en-US', {minimumFractionDigits:digits,maximumFractionDigits:digits});
    const ratio = value => number(value) + '×';
    const link = (href, text) => `<a href="${href}" target="_blank" rel="noopener noreferrer">${text} ↗</a>`;
    const mark = orm => {
        const label = shadow.ownerDocument.createElement('span');
        label.className = 'mark';
        const version = report.versions[orm.toLowerCase()];
        if (version) label.title = names[orm] + ' ' + version;
        const icon = shadow.ownerDocument.createElement('i');
        icon.classList.add('dot', orm);
        label.append(icon, names[orm]);
        return label.outerHTML;
    };

    let engine = 'mysql', selected = -1, relative = false;
    let expanded = null;
    const values = () => report.databases[engine];
    const available = groups.map(([label,ids],index) => ({label,ids,index}));
    const ids = available.flatMap(g => g.ids);


    /** Split ties evenly. JDBC is a reference and is never a candidate for an ORM win. */
    function leaders(rows) {
        const tally = Object.fromEntries(orms.map(a => [a, 0]));
        for (const row of Object.values(rows)) {
            const best = Math.min(...orms.map(a => row[a]));
            const tied = orms.filter(a => row[a] === best);
            for (const orm of tied) tally[orm] += 1 / tied.length;
        }
        const ordered = [...orms].sort((a,b) => tally[b]-tally[a]);
        return `<div class="leaders">
            <h3>${translate('Workloads with lowest latency','耗时最低的场景数')}</h3>
            <div class="segments">${ordered.map(a => `<span class="${a}" style="flex:${tally[a]}"></span>`).join('')}</div>
            <div class="legend">${ordered.map(a => `<span>${mark(a)} <b>${number(tally[a],Number.isInteger(tally[a]) ? 0 : 1)}</b></span>`).join('')}</div>
        </div>`;
    }

    /** Use a common linear scale and a fixed 1× tick, preserving ratios below one. */
    function figures(rows) {
        const series = available.map(g => ({...g, ratios:adapters.map(a => [
            a, geometric(g.ids.map(id => rows[id][a]/rows[id].Jdbc))
        ]).sort((a,b) => a[1]-b[1])}));
        const max = Math.ceil(Math.max(...series.flatMap(g => g.ratios.map(a => a[1]))) * 2) / 2;
        return series.map(g => `<section class="figure">
            <h3>${g.label}</h3>
            <div class="plot" style="--tick:${100/max}%">
              ${g.ratios.map(([a,r]) => `<div class="series ${a}">
                  <span>${names[a]}</span><div class="track"><i style="width:${100*r/max}%"></i></div>
                  <strong>${ratio(r)}</strong></div>`).join('')}
            </div>
        </section>`).join('');
    }

    /**
     * Share one base-two axis across all measured adapters. Start at the power of two
     * below the shortest bar so even the fastest implementation remains visible.
     * The marker at 1× identifies JDBC regardless of the sorted position.
     */
    function detail(id) {
        const row = values().means[id];
        const sorted = [...adapters].sort((a,b) => row[a] - row[b]);
        const exponent = a => Math.log2(row[a] / row.Jdbc);
        const low = Math.min(-1, Math.floor(exponent(sorted[0]) - .12));
        const high = Math.max(1, Math.ceil(exponent(sorted.at(-1))));
        const position = power => 100 * (power - low) / (high - low);
        const ticks = Array.from({length:high-low+1}, (_,i) =>
            `<span style="left:${position(low+i)}%">${2**(low+i)}×</span>`).join('');
        return `<div class="detail" style="--tick:${position(0)}%">
            <div class="comparison axis"><span>${translate('Log scale','对数刻度')}</span><div>${ticks}</div><span>µs/op</span><span>× JDBC</span></div>
            ${sorted.map(a => `<div class="comparison ${a}">${link(source(a,id),names[a])}
                <div class="track"><i style="width:${position(exponent(a))}%"></i></div>
                <span>${number(row[a])}</span><strong>${ratio(row[a]/row.Jdbc)}</strong></div>`).join('')}
        </div>`;
    }

    /**
     * Compare each ORM's mean latency with the row median, excluding JDBC.
     * Keep measurement noise within ±3% neutral, and cap the gradient at half or
     * double the median so one outlier cannot wash out differences in other rows.
     */
    function comparison(value, median) {
        const factor = value / median;
        const direction = factor < .97 ? 'faster' : factor > 1.03 ? 'slower' : '';
        const delta = (factor - 1) * 100;
        const hint = translate('ORM median','ORM 中位耗时') + ' ' + number(median) + ' µs · ' +
            (delta > 0 ? '+' : '') + number(delta, 1) + '%';
        if (!direction) return {hint, attributes:''};
        const edge = Math.abs(Math.log2(factor < 1 ? .97 : 1.03));
        const amount = Math.min(1, (Math.abs(Math.log2(factor)) - edge) / (1 - edge));
        return {hint, attributes:`data-speed="${direction}" style="--tint:${7 + 31 * amount}%"`};
    }

    function table(rows) {
        const header = adapters.map(orm => `<th scope="col">${mark(orm)}</th>`).join('');
        const columns = adapters.length + 1;
        return `<div class="matrix" tabindex="0"><table>
            <thead><tr><th>${translate('Workload','场景')}</th>${header}</tr></thead>
            ${available.filter(g => selected < 0 || selected === g.index).map(g => `<tbody>
                <tr class="division"><th colspan="${columns}" scope="rowgroup">${g.label}</th></tr>
                ${g.ids.map(id => {
                    const row = rows[id], open = expanded === id;
                    const times = orms.map(a => row[a]).sort((a,b) => a-b);
                    // Exclude JDBC, then average the central pair for an even number of ORMs.
                    const middle = Math.floor(times.length / 2);
                    const median = times.length % 2 ? times[middle] : (times[middle - 1] + times[middle]) / 2;
                    const fastest = times[0];
                    return `<tr class="case" data-row="${id}"><th scope="row"><button data-action="row" data-key="${id}"
                        aria-expanded="${open}"><span aria-hidden="true">${open ? '−':'+'}</span> ${title(id)}</button></th>
                        ${adapters.map(a => {
                            const r = row[a]/row.Jdbc;
                            const cell = relative ? ratio(r) : number(row[a]);
                            const {attributes, hint} = a === 'Jdbc'
                                ? {attributes:'', hint:translate('Reference','基准')}
                                : comparison(row[a], median);
                            return `<td data-adapter="${names[a]}" ${attributes} title="${names[a]} · ${number(row[a])} µs · ${ratio(r)} JDBC · ${hint}">
                                ${a !== 'Jdbc' && row[a] === fastest ? '<b>'+cell+'</b>' : cell}</td>`;
                        }).join('')}</tr>`;
                }).join('')}
            </tbody>`).join('')}</table></div>`;
    }

    function options(action, choices, current) {
        return choices.map(([key,label]) => `<button data-action="${action}" data-key="${key}" aria-pressed="${key === current}">${label}</button>`).join('');
    }

    function addDetails(matrix) {
        if (!expanded) return;
        const row = matrix.querySelector('.case[data-row="' + expanded + '"]');
        if (!row) return;
        const cell = row.parentElement.insertRow(row.sectionRowIndex + 1).insertCell();
        cell.colSpan = adapters.length + 1;
        cell.className = 'more';
        cell.innerHTML = detail(expanded);
    }

    function render() {
        const db = values();
        const rows = db.means;
        const versions = report.versions;
        const intro = offline ? `<div class="mast"><strong>Kronos <em>ORM</em></strong></div>
            <h1>${translate('ORM performance','ORM 性能对比')}</h1>` : '';

        shadow.innerHTML = `<style>${css}</style><div class="paper">
            ${intro}
            <div class="head">
                <div><h2>${engines[engine]} ${db.server}</h2>
                    <p>Kronos ${versions.kronos}</p></div>
                <div class="tabs">${options('database',Object.entries(engines),engine)}</div>
            </div>
            ${leaders(rows)}
            <section class="section">
                <div class="label">01 &nbsp; / &nbsp; ${translate('RELATIVE LATENCY','相对耗时')}</div>
                <h2>${translate('Latency by workload family','各类场景的相对耗时')}</h2>
                <p>${translate('Geometric mean of per-workload ratios. The vertical line marks JDBC at 1×. Shorter bars are faster.',
                    '各场景相对 JDBC 耗时的几何平均值。竖线表示 JDBC 的 1× 基准，条形越短越快。')}</p>
                <div class="figures">${figures(rows)}</div>
            </section>
            <section class="section">
                <div class="label">02 &nbsp; / &nbsp; ${translate('RESULTS','测量结果')}</div>
                <div class="head"><h2>${translate('Workload results','分场景结果')}</h2>
                    <div class="tabs">${options('unit',[[false,'µs/op'],[true,'× JDBC']],relative)}</div>
                </div>
                <p>${translate('Mean latency. Bold marks the lowest ORM time. Expand any row for details.',
                    '按平均耗时对比，粗体标出最快的 ORM。展开场景查看详情。')}</p>
                <div class="filters">${options('filter',[[-1,translate('All','全部')],...available.map(g => [g.index,g.label])],selected)}</div>
                <div class="key">
                    <span>${translate('Colors compare each ORM with the ORM median in its row. Ratios use JDBC at 1×.',
                        '颜色以每行各 ORM 的中位耗时为基准。倍率以 JDBC 为 1×。')}</span>
                    <div class="scale"><span>↓ ${translate('Faster','更快')}</span><i></i>
                        <span>${translate('Neutral','持平')} ±3%</span><i></i><span>↑ ${translate('Slower','更慢')}</span></div>
                </div>
                ${table(rows)}
            </section>
        </div>`;
        const matrix = shadow.querySelector('.matrix');
        matrix.dataset.adapters = String(adapters.length);
        addDetails(matrix);
        shadow.querySelector('.paper').onclick = handleClick;
    }

    function handleClick(event) {
        const button = event.target.closest('button[data-action]') ?? event.target.closest('.case')?.querySelector('button');
        if (!button) return;
        const {action,key} = button.dataset;
        if (action === 'database') { engine = key; expanded = null; }
        if (action === 'unit') relative = key === 'true';
        if (action === 'filter') { selected = Number(key); expanded = null; }
        if (action === 'row') expanded = expanded === key ? null : key;
        const scroll = shadow.querySelector('.matrix').scrollLeft;
        const top = button.getBoundingClientRect().top;
        render();
        const replacement = shadow.querySelector(`[data-action="${action}"][data-key="${key}"]`);
        replacement.focus({preventScroll:true});
        shadow.querySelector('.matrix').scrollLeft = scroll;
        // Keep the selected row anchored when the preceding expanded row collapses.
        if (action === 'row') window.scrollBy(0, replacement.getBoundingClientRect().top-top);
    }
    render();
}
