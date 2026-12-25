import {NgDocPage} from '@ng-doc/core';
import AdvancedCategory from "../ng-doc.category";

/**
 * 本文将指导您如何使用Kronos的级联插入功能。
 * @status:info 新
 */
const CascadeInsertPage: NgDocPage = {
    title: `级联插入`,
    mdFile: './index.md',
    route: 'cascade-insert',
    category: AdvancedCategory,
    order: 2,
};

export default CascadeInsertPage;
