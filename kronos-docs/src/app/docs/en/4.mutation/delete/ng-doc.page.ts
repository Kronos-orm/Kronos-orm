import {NgDocPage} from '@ng-doc/core';
import MutationCategory from "../ng-doc.category";

/**
 * This chapter describes how to delete records from the database.
 * @status:success UPDATED
 */
const DeleteRecordsPage: NgDocPage = {
    title: `Delete`,
    mdFile: './index.md',
    route: "delete",
    category: MutationCategory,
    order: 3,
};

export default DeleteRecordsPage;
