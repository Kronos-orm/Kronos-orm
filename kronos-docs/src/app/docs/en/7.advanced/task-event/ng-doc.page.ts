import {NgDocPage} from '@ng-doc/core';
import AdvancedCategory from "../ng-doc.category";

/**
 * This chapter will introduce how to register task events to achieve event listening and processing for tasks.
 * @status:info NEW
 */
const TaskEventPage: NgDocPage = {
  title: `Task events handling`,
  mdFile: './index.md',
  route: "task-event",
  order: 12,
  category: AdvancedCategory,
};

export default TaskEventPage;
