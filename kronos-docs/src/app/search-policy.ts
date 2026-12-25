import type {NgDocPageIndex} from '@ng-doc/core';
import type {NgDocSearchResult} from '@ng-doc/app';
import type {Locale} from './locale/locale-policy';

interface SearchPage {
    index: NgDocPageIndex;
    title: string;
    route: string;
    body: string;
    /** Only length-changing Unicode folds need a map back to UTF-16 source offsets. */
    offsets?: Map<number, number>;
}

/** Fold a page once when the language's index is opened, never on every keystroke. */
function prepare(index: NgDocPageIndex): SearchPage {
    const content = index.content ?? '';
    const page: SearchPage = {
        index, title: index.title.toLowerCase(), route: index.route.toLowerCase(), body: content.toLowerCase()
    };
    if (content.length === page.body.length) return page;

    const offsets = new Map<number, number>();
    let original = 0;
    let folded = 0;
    for (const char of content) {
        const width = char.toLowerCase().length;
        if (width !== char.length) {
            for (let i = 0; i < width; i++) offsets.set(folded + i, original);
        }
        original += char.length;
        folded += width;
        if (original !== folded) offsets.set(folded, original);
    }
    return {...page, offsets};
}

/** Compute the excerpt and highlights only for the ten visible results. */
function excerpt(page: SearchPage, tokens: string[]): NgDocSearchResult {
    const content = page.index.content ?? '';
    const matches = tokens.flatMap(token => {
        const at = page.body.indexOf(token);
        if (at < 0) return [];
        const last = at + token.length - 1;
        const start = page.offsets?.get(at) ?? at;
        const end = page.offsets?.get(last) ?? last;
        return [{start, length: end + 1 - start}];
    });
    const first = matches.length ? Math.min(...matches.map(match => match.start)) : 0;
    let start = Math.max(0, first - 60);
    let end = Math.min(content.length, start + 240);
    if (start > 0 && /[\uDC00-\uDFFF]/u.test(content[start])) start--;
    if (end < content.length && /[\uDC00-\uDFFF]/u.test(content[end])) end--;
    const prefix = start ? '…' : '';
    const snippet = prefix + content.slice(start, end) + (end < content.length ? '…' : '');
    const positions = matches.filter(match => match.start >= start && match.start + match.length <= end)
        .map(match => ({start: match.start - start + prefix.length, length: match.length}));
    return {index: {...page.index, content: snippet}, positions: {content: positions}};
}

/** Exclude application route prefixes from scoring. A title or an exact API route wins over prose. */
export function createDocumentationSearch(indexes: NgDocPageIndex[], locale: Locale): (query: string) => NgDocSearchResult[] {
    const root = '/documentation/' + locale + '/';
    // NgDoc 22 emits one entry per paragraph while the static export emits one per
    // page. Normalize both so a multi-word search may span paragraphs and every
    // visible result has one distinct, absolute router link.
    const byRoute = new Map<string, {index: NgDocPageIndex; parts: string[]}>();
    for (const index of indexes) {
        const route = index.route.startsWith('/') ? index.route : '/' + index.route;
        if (!route.startsWith(root)) continue;
        let page = byRoute.get(route);
        if (!page) {
            page = {index: {...index, route, fragment: undefined}, parts: []};
            byRoute.set(route, page);
        }
        if (index.fragment && index.section) page.parts.push(index.section);
        if (index.content) page.parts.push(index.content);
    }
    const pages = Array.from(byRoute.values(), ({index, parts}) => prepare({...index, content: parts.join(' ')}));
    return query => {
        const tokens = [...new Set(query.trim().toLowerCase().split(/\s+/u).filter(Boolean))];
        if (!tokens.length) return [];
        const ranked: {page: SearchPage; score: number}[] = [];
        pages: for (const page of pages) {
            const route = page.route.slice(root.length);
            let score = 0;
            for (const token of tokens) {
                if (page.title === token) score += 100;
                else if (page.title.startsWith(token)) score += 60;
                else if (page.title.includes(token)) score += 40;
                else if (route.endsWith('/' + token)) score += 35;
                else if (route.includes(token)) score += 20;
                else if (page.body.includes(token)) score += 1;
                else continue pages;
            }
            ranked.push({page, score});
        }
        return ranked.sort((a, b) => b.score - a.score || a.page.index.route.localeCompare(b.page.index.route))
            .slice(0, 10).map(({page}) => excerpt(page, tokens));
    };
}

export function rankDocumentation(indexes: NgDocPageIndex[], query: string, locale: Locale): NgDocSearchResult[] {
    return createDocumentationSearch(indexes, locale)(query);
}
