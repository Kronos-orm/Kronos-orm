import {NgDocPage} from '@ng-doc/core';
import GettingStartedCategory from "../ng-doc.category";

const FirstQueryPage: NgDocPage = {
    title: `First Query`,
    mdFile: './index.md',
    route: "first-query",
    category: GettingStartedCategory,
    order: 4,
};

export default FirstQueryPage;
