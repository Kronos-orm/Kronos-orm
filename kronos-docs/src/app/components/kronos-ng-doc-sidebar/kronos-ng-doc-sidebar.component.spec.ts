/* eslint-disable es-x/no-array-prototype-map, es-x/no-arrow-functions, es-x/no-optional-chaining, jest/prefer-importing-jest-globals, lodash/prefer-lodash-method -- Angular 22 targets ES2022, native platform APIs, Jasmine tests. */
import type {NgDocNavigation} from '@ng-doc/app';
import {chapterIndex, filterChapters} from './kronos-ng-doc-sidebar.component';

describe('Documentation chapters', () => {
    const sections: NgDocNavigation[] = [
        {route: '/documentation/en/query', title: 'Query'},
        {route: '/documentation/zh-CN/query', title: '查询', order: 2, children: [
            {route: '/documentation/zh-CN/query/join', title: '关联查询', order: 2},
            {route: '/documentation/zh-CN/query/hidden', title: '内部章节', hidden: true},
            {route: '/documentation/zh-CN/query/select', title: '选择列', order: 1,
                metadata: {description: '', tags: {status: [':info 新', ':stable']}}}
        ]},
        {route: '/documentation/zh-CN/mapping', title: '映射', order: 1}
    ];

    it('respects the active locale, hidden pages, ordering and displayable statuses', () => {
        const chapters = chapterIndex(sections, 'zh-CN');
        expect(chapters.map(chapter => chapter.title)).toEqual(['映射', '查询']);
        expect(chapters[1].pages.map(page => page.title)).toEqual(['选择列', '关联查询']);
        expect(chapters[1].pages[0].badges).toEqual(['新']);
        expect(sections[1].children?.[0].title).toBe('关联查询');
    });

    it('searches the translated title and API path together without renumbering', () => {
        const chapters = chapterIndex(sections, 'zh-CN');
        const results = filterChapters(chapters, ' 查询   JOIN ');
        expect(results.map(chapter => chapter.number)).toEqual(['02']);
        expect(results[0].pages.map(page => page.title)).toEqual(['关联查询']);
        expect(filterChapters(chapters, 'none')).toEqual([]);
        expect(filterChapters(chapters, '  ')).toBe(chapters);
    });
});
