import {NgDocPage} from '@ng-doc/core';
import AdvancedCategory from "../ng-doc.category";

/**
 * 本文将指导您如何使用Kronos的级联插入或更新功能。
 * @status:info 新
 */
const CascadeUpsertPage: NgDocPage = {
    title: `级联更新插入`,
    mdFile: './index.md',
    route: 'cascade-upsert',
    category: AdvancedCategory,
    order: 5,
};

export default CascadeUpsertPage;
