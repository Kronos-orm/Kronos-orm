import {NgDocPage} from '@ng-doc/core';
import AdvancedCategory from "../ng-doc.category";

/**
 * This chapter will guide you on how to use the multi-tenant feature of Kronos.
 * @status:info NEW
 */
const MultiTenantPage: NgDocPage = {
  title: `Multi Tenant`,
  mdFile: './index.md',
  route: "multi-tenant",
  order: 11,
  category: AdvancedCategory,
};

export default MultiTenantPage;
