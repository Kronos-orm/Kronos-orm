import {NgDocPage} from '@ng-doc/core';
import MutationCategory from "../ng-doc.category";

/**
 * This chapter describes how to update records in the database.
 * @status:success UPDATED
 */
const UpdateRecordsPage: NgDocPage = {
    title: `Update`,
    mdFile: './index.md',
    route: "update",
    category: MutationCategory,
    order: 2,
};

export default UpdateRecordsPage;
