import {NgDocPage} from '@ng-doc/core';
import QueryCategory from "../ng-doc.category";

const SelectJoinTablesPage: NgDocPage = {
    title: `连表查询`,
    mdFile: './index.md',
    route: "join",
    category: QueryCategory,
    order: 5,
};

export default SelectJoinTablesPage;
