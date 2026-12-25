import {NgDocPage} from '@ng-doc/core';
import QueryCategory from "../ng-doc.category";

/**
 * This chapter describes how to select records from the database.
 * @status:success UPDATED
 */
const SelectRecordsPage: NgDocPage = {
    title: `Select`,
    mdFile: './index.md',
    route: "select",
    category: QueryCategory,
    order: 1,
};

export default SelectRecordsPage;
