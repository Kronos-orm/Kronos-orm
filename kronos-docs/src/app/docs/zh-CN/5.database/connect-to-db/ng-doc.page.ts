import {NgDocPage} from '@ng-doc/core';
import DatabaseCategory from "../ng-doc.category";

/**
 * 本章将详细介绍如何创建数据库连接。
 */
const ConnectToDbPage: NgDocPage = {
    title: `连接到数据库`,
    mdFile: './index.md',
    route: "connect-to-db",
    category: DatabaseCategory,
    order: 1,
};

export default ConnectToDbPage;
