import {NgDocPage} from '@ng-doc/core';
import AdvancedCategory from "../ng-doc.category";

/**
 * Data Guard Plugin rejects dangerous write and table operations according to user-defined policies.
 * @status:info NEW
 */
const DataGuardPluginPage: NgDocPage = {
    title: `Data Guard Plugin`,
    mdFile: './index.md',
    category: AdvancedCategory,
    order: 13,
    route: 'data-guard',
};

export default DataGuardPluginPage;
