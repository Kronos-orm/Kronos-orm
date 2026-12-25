import {NgDocPage} from '@ng-doc/core';
import DatabaseCategory from "../ng-doc.category";

/**
 * In this chapter, we will introduce how to use database transactions in Kronos.
 * @status:info NEW
 */
const TransactPage: NgDocPage = {
    title: `Database Transactions`,
    mdFile: './index.md',
    route: "transactions",
    category: DatabaseCategory,
    order: 5,
};

export default TransactPage;
