import {NgDocPage} from '@ng-doc/core';
import ResourcesCategory from "../ng-doc.category";

/**
 * @status:primary 0.5.0
 */
const ChangeLogPage: NgDocPage = {
    title: `Release notes and migration guide`,
    mdFile: './index.md',
    route: "release-notes",
    category: ResourcesCategory,
    order: 4,
};

export default ChangeLogPage;
