import {NgDocPage} from '@ng-doc/core';
import ResourcesCategory from "../ng-doc.category";
/**
 * @status:primary 0.5.0
 */
const ChangeLogPage: NgDocPage = {
    title: `更新日志与迁移指南`,
    mdFile: './index.md',
    route: "release-notes",
    category: ResourcesCategory,
    order: 4,
};

export default ChangeLogPage;
