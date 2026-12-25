import {NgDocPage} from '@ng-doc/core';
import ResourcesCategory from "../ng-doc.category";
import {BenchmarkComponent} from "../../../../components/benchmark.component";

/**
 * Compare five JVM ORMs and JDBC on MySQL and PostgreSQL across lookups, pagination, relations, concurrent reads, aggregates and writes. Expand a workload to compare mean latency and JDBC ratios.
 */
const BenchmarkPage: NgDocPage = {
    title: `Benchmark`,
    mdFile: './index.md',
    route: "benchmark",
    category: ResourcesCategory,
    order: 3,
    imports: [BenchmarkComponent],
    demos: {BenchmarkComponent}
};

export default BenchmarkPage;
