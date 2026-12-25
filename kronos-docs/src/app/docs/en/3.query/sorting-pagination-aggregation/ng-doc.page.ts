import {NgDocPage} from '@ng-doc/core';
import QueryCategory from "../ng-doc.category";

/**
 * This chapter describes orderBy, orderByDesc, take, skip, page, withTotal, aggregate functions, groupBy, and having.
 * @status:info NEW
 */
const SortingPaginationAggregationPage: NgDocPage = {
    title: `Sorting, Pagination, and Aggregation`,
    mdFile: './index.md',
    route: "sorting-pagination-aggregation",
    category: QueryCategory,
    order: 7,
};

export default SortingPaginationAggregationPage;
