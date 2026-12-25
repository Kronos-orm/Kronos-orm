/* eslint-disable @salesforce/aura/ecma-intrinsics, es-x/no-array-prototype-every, es-x/no-array-prototype-filter, es-x/no-array-prototype-flat, es-x/no-array-prototype-map, es-x/no-arrow-functions, es-x/no-class-fields, es-x/no-classes, es-x/no-destructuring, es-x/no-number-isfinite, es-x/no-spread-elements, lodash/prefer-constant, lodash/prefer-lodash-method -- Angular 22 targets ES2022, native platform APIs. */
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

type Row = Readonly<Record<string, number>>;
interface Matrix { means: Record<string, Row> }
interface Overview { databases: {mysql: Matrix; postgres: Matrix} }
interface Matrices { mysql: Map<string, Row>; postgres: Map<string, Row> }
interface MeasurementPair { name: string; mysql: number; postgres: number }
interface Sample { time: string; width: number; fastest: boolean }
interface Series { name: string; values: [Sample, Sample] }

function workloadsById(database?: Matrix): Map<string, Row> {
    return new Map(Object.entries<Row>(database?.means ?? {}));
}

/** Only own, finite, positive measurements can enter the chart or its scale. */
function measurements(row: Row): Map<string, number> {
    return new Map(Object.entries(row).filter(([, time]) => Number.isFinite(time) && time > 0));
}

/** The two halves share one linear scale. Each database has its own minimum, including ties. */
export function compareLatency(mysql: Row, postgres: Row): Series[] {
    const mysqlTimes = measurements(mysql);
    const postgresTimes = measurements(postgres);
    const pairs: MeasurementPair[] = [];
    for (const name of ['Kronos', 'Ktorm', 'Jimmer', 'Exposed']) {
        const mysqlTime = mysqlTimes.get(name);
        const postgresTime = postgresTimes.get(name);
        if (mysqlTime !== undefined && postgresTime !== undefined) {
            pairs.push({name, mysql: mysqlTime, postgres: postgresTime});
        }
    }
    if (!pairs.length) return [];

    const max = Math.max(...pairs.map(pair => Math.max(pair.mysql, pair.postgres)));
    const minMysql = Math.min(...pairs.map(pair => pair.mysql));
    const minPostgres = Math.min(...pairs.map(pair => pair.postgres));
    const sample = (time: number, minimum: number): Sample => ({
        time: time.toFixed(2),
        width: time / max * 100,
        fastest: time === minimum
    });
    return pairs.map((pair): Series => ({
        name: pair.name,
        values: [sample(pair.mysql, minMysql), sample(pair.postgres, minPostgres)]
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
    public readonly isZh = input.required<boolean>();
    protected readonly workloads = workloads;
    protected readonly index = signal(0);
    protected readonly data = httpResource<Overview>((): string => 'assets/benchmark/overview.json');

    // Index the downloaded data once, independently of the active workload.
    private readonly matrices = computed((): Matrices | undefined => {
        if (!this.data.hasValue()) return undefined;
        const databases = this.data.value()?.databases;
        return {
            mysql: workloadsById(databases?.mysql),
            postgres: workloadsById(databases?.postgres)
        };
    });

    protected readonly rows = computed((): Series[] => {
        const matrices = this.matrices();
        const workload = workloads.at(this.index());
        if (!matrices || !workload) return [];
        const mysql = matrices.mysql.get(workload[0]);
        const postgres = matrices.postgres.get(workload[0]);
        return mysql && postgres ? compareLatency(mysql, postgres) : [];
    });

    protected move(by: number): void {
        this.index.update(i => (i + by + workloads.length) % workloads.length);
    }
}
