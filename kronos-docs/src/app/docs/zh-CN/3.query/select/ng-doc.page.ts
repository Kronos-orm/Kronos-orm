import {NgDocPage} from '@ng-doc/core';
import QueryCategory from "../ng-doc.category";

/**
 * 本章将介绍如何查询数据库中的记录。
 */
const SelectRecordsPage: NgDocPage = {
  title: `查询`,
  mdFile: './index.md',
    route: "select",
  category: QueryCategory,
  order: 1,
};

export default SelectRecordsPage;
