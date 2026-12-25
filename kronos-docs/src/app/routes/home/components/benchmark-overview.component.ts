import {ChangeDetectionStrategy, Component, computed, input, signal} from '@angular/core';
import {httpResource} from '@angular/common/http';
import {RouterLink} from '@angular/router';

const workloads = [
    ['insert1', '插入 · 1 行', 'Insert · 1 row'],
    ['insert100', '逐条插入 · 100 行', 'Row-wise insert · 100 rows'],
    ['batch1', '批量插入 · 100 行', 'Batch insert · 100 rows'],
    ['update1', '范围更新 · 100 行', 'Range update · 100 rows'],
    ['delete1', '范围删除 · 100 行', 'Range delete · 100 rows'],
    ['entity1', '实体 · 1 行', 'Entity · 1 row'],
    ['entity100', '实体 · 100 行', 'Entity · 100 rows'],
    ['map1', 'Map · 1 行', 'Map · 1 row'],
    ['map100', 'Map · 100 行', 'Map · 100 rows'],
    ['scalar1', '单列 · 1 行', 'Single column · 1 row'],
    ['scalar100', '单列 · 100 行', 'Single column · 100 rows'],
    ['lookupHit', '主键命中', 'Primary key hit'],
    ['lookupMiss', '主键未命中', 'Primary key miss'],
    ['in10', 'IN · 10', 'IN · 10'],
    ['in100', 'IN · 100', 'IN · 100'],
    ['firstFiltered', '筛选首行', 'First match'],
    ['filteredPage', '条件分页', 'Filtered page'],
    ['page1', '偏移分页 · 1 线程', 'Offset pagination · 1 thread'],
    ['page4', '偏移分页 · 4 线程', 'Offset pagination · 4 threads'],
    ['seek1', '游标分页 · 1 线程', 'Keyset pagination · 1 thread'],
    ['seek4', '游标分页 · 4 线程', 'Keyset pagination · 4 threads'],
    ['join1', 'JOIN · 1 线程', 'JOIN · 1 thread'],
    ['join4', 'JOIN · 4 线程', 'JOIN · 4 threads'],
    ['load1', '关联加载 · 1 线程', 'Relations · 1 thread'],
    ['load4', '关联加载 · 4 线程', 'Relations · 4 threads'],
    ['countChildren', 'COUNT', 'COUNT'],
    ['grouped', 'GROUP BY · COUNT', 'GROUP BY · COUNT']
] as const;

type Row = Record<string, number>;
type Matrix = {means: Record<string, Row>};
type Overview = {databases: {mysql: Matrix; postgres: Matrix}};

/** The two halves of the chart use a shared linear scale, including the zero point. */
export function compareLatency(mysql: Row, postgres: Row) {
    const engines = [mysql, postgres];
    const names = ['Kronos', 'Ktorm', 'Jimmer', 'Exposed'].filter(
        name => engines.every(row => Number.isFinite(row[name]) && row[name] > 0)
    );
    const max = Math.max(...engines.flatMap(db => names.map(name => db[name])));
    return names.map(name => ({
        name,
        values: engines.map(db => ({
            time: db[name].toFixed(2),
            width: 100 * db[name] / max,
            fastest: names.every(other => db[name] <= db[other])
        }))
    }));
}

@Component({
    selector: 'kronos-benchmark-overview',
    imports: [RouterLink],
    changeDetection: ChangeDetectionStrategy.OnPush,
    templateUrl: './benchmark-overview.component.html',
    styleUrl: './benchmark-overview.component.css'
})
export class BenchmarkOverviewComponent {
    readonly isZh = input.required<boolean>();
    readonly workloads = workloads;
    readonly index = signal(0);
    readonly data = httpResource<Overview>(() => 'assets/benchmark/overview.json');
    readonly rows = computed(() => {
        if (!this.data.hasValue()) return [];
        const {mysql, postgres} = this.data.value().databases;
        const id = workloads[this.index()][0];
        return compareLatency(mysql.means[id], postgres.means[id]);
    });

    move(by: number): void {
        this.index.update(i => (i + by + workloads.length) % workloads.length);
    }
}
