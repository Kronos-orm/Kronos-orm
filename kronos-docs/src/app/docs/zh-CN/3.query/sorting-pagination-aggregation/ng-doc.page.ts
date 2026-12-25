import {NgDocPage} from '@ng-doc/core';
import QueryCategory from "../ng-doc.category";

/**
 * 本章介绍 orderBy、orderByDesc、take、skip、page、withTotal、聚合函数、groupBy 和 having。
 * @status:info NEW
 */
const SortingPaginationAggregationPage: NgDocPage = {
    title: `排序、分页与聚合`,
    mdFile: './index.md',
    route: "sorting-pagination-aggregation",
    category: QueryCategory,
    order: 7,
};

export default SortingPaginationAggregationPage;
