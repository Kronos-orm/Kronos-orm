import {NgDocPage} from '@ng-doc/core';
import MutationCategory from "../ng-doc.category";

/**
 * 本章将介绍如何更新数据库行记录。
 */
const UpdateRecordsPage: NgDocPage = {
    title: `更新`,
    mdFile: './index.md',
    route: "update",
    category: MutationCategory,
    order: 2,
};

export default UpdateRecordsPage;
