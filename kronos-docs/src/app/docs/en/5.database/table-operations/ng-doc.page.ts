import {NgDocPage} from '@ng-doc/core';
import DatabaseCategory from "../ng-doc.category";

/**
 * This chapter describes how to create, delete, empty, and synchronize database tables.
 * @status:success UPDATED
 */
const DatabaseOperationPage: NgDocPage = {
    title: `Table Operations`,
    mdFile: './index.md',
    route: "table-operations",
    category: DatabaseCategory,
    order: 2,
};

export default DatabaseOperationPage;
