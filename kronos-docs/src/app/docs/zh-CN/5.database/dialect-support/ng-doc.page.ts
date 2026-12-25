import {NgDocPage} from '@ng-doc/core';
import DatabaseCategory from "../ng-doc.category";

const DatabaseDialectPage: NgDocPage = {
    title: `数据库方言支持`,
    mdFile: './index.md',
    route: 'dialect-support',
    order: 6,
    category: DatabaseCategory,
};

export default DatabaseDialectPage;
