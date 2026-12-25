import {NgDocPage} from '@ng-doc/core';
import AdvancedCategory from "../ng-doc.category";

/**
 * 本章将介绍如何在KPojo实体类中定义级联关系。
 * @status:info 新
 */
const CascadeDefinitionPage: NgDocPage = {
    title: `级联关系定义`,
    mdFile: './index.md',
    route: 'cascade',
    category: AdvancedCategory,
    order: 1,
};

export default CascadeDefinitionPage;
