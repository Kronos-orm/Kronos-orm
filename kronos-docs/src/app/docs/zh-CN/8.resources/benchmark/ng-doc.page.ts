import {NgDocPage} from '@ng-doc/core';
import ResourcesCategory from "../ng-doc.category";
import {BenchmarkComponent} from "../../../../components/benchmark.component";

/**
 * 对比五种 JVM ORM 与原生 JDBC 在 MySQL 和 PostgreSQL 上的查询与写入耗时，涵盖单表查询、分页、关联加载、并发读取、分组聚合和事务写入。展开任一场景可比较各框架的平均耗时和相对 JDBC 的倍率。
 * @status:info 新
 */
const BenchmarkPage: NgDocPage = {
    title: `性能测试`,
    mdFile: './index.md',
    route: "benchmark",
    category: ResourcesCategory,
    order: 3,
    imports: [BenchmarkComponent],
    demos: {BenchmarkComponent}
};

export default BenchmarkPage;
