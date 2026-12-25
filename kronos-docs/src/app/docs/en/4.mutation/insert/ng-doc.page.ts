import {NgDocPage} from '@ng-doc/core';
import MutationCategory from "../ng-doc.category";

/**
 * This chapter describes how to insert records into the database.
 * @status:success UPDATED
 */
const InsertRecordsPage: NgDocPage = {
    title: `Insert`,
    mdFile: './index.md',
    route: "insert",
    category: MutationCategory,
    order: 1,
};

export default InsertRecordsPage;
