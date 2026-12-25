import {NgDocPage} from '@ng-doc/core';
import DatabaseCategory from "../ng-doc.category";

const CreateDatabaseDialectPage: NgDocPage = {
    title: `创建数据库方言`,
    mdFile: './index.md',
    route: 'create-database-dialect',
    order: 9,
    category: DatabaseCategory,
};

export default CreateDatabaseDialectPage;
