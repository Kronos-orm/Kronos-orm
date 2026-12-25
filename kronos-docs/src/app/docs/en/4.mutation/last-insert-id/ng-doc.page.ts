import {NgDocPage} from '@ng-doc/core';
import MutationCategory from "../ng-doc.category";

/**
 * Reads database-generated identity IDs from insert results.
 * @status:info NEW
 */
const LastInsertIdPage: NgDocPage = {
    title: `Last Insert ID`,
    mdFile: './index.md',
    category: MutationCategory,
    order: 6,
    route: 'last-insert-id',
};

export default LastInsertIdPage;
