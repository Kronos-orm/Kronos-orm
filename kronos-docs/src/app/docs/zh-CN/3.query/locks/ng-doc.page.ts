import {NgDocPage} from '@ng-doc/core';
import QueryCategory from "../ng-doc.category";

/**
 * 本文将指导您如何使用Kronos的**锁**功能。
 * @status:success 有更新
 */
const SomeLocksPage: NgDocPage = {
  title: `加锁机制`,
  mdFile: './index.md',
  route: "locks",
  order: 10,
  category: QueryCategory,
};

export default SomeLocksPage;
