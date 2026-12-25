import {NgDocPage} from '@ng-doc/core';
import DatabaseCategory from "../ng-doc.category";

/**
 * 本章将介绍如何在Kronos中使用数据库事务。
 * @status:info 新
 */
const TransactPage: NgDocPage = {
    title: `数据库事务`,
    mdFile: './index.md',
    route: "transactions",
    category: DatabaseCategory,
    order: 5,
};

export default TransactPage;
