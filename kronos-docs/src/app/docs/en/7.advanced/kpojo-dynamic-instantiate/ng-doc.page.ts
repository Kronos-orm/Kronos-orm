import {NgDocPage} from '@ng-doc/core';
import AdvancedCategory from "../ng-doc.category";

/**
 * This chapter shows how Kronos creates KPojo instances from complete KType metadata without reflective construction.
 * @status:info NEW
 */
const KPojoGenericInstantiatePage: NgDocPage = {
    title: `KPojo Dynamic Instantiate`,
    mdFile: './index.md',
    route: 'kpojo-dynamic-instantiate',
    order: 14,
    category: AdvancedCategory,
};

export default KPojoGenericInstantiatePage;
