import {NgDocPage} from '@ng-doc/core';
import GettingStartedCategory from "../ng-doc.category";

/**
 * This chapter will guide you on how to get started with Kronos quickly, you can find some sample projects [here](https://github.com/Kronos-orm?tab=repositories)。
 */
const QuickStartPage: NgDocPage = {
    title: `Quick Start`,
    mdFile: './index.md',
    route: "quick-start",
    category: GettingStartedCategory,
    order: 3,
};

export default QuickStartPage;
