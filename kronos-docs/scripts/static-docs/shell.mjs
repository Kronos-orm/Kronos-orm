/* eslint-disable es-x/no-array-prototype-filter, es-x/no-arrow-functions, es-x/no-destructuring, es-x/no-for-of-loops, es-x/no-map, es-x/no-nullish-coalescing-operators, es-x/no-optional-chaining, es-x/no-spread-elements, es-x/no-string-prototype-padstart-padend, lodash/prefer-lodash-method -- Node 24 ESM, native platform APIs. */
import {URL} from 'node:url';
import {JSDOM} from 'jsdom';

const site = new URL(process.env.DOCS_SITE_URL ?? 'https://kotlinorm.com');
const icp = (process.env.DOCS_ICP_NUMBER ?? '').trim();
if (site.protocol !== 'https:' && site.protocol !== 'http:') throw new Error('Invalid documentation site protocol');
const languages = new Map([
    ['en', {
        other: 'zh-CN', shortDocs: 'Docs',
        docs: 'Documentation', benchmarks: 'Benchmarks', releases: 'Releases', language: '简体中文', search: 'Search docs', theme: 'Switch theme',
        filter: 'Filter pages', contents: 'On this page', previous: 'Previous', next: 'Next',
        skip: 'Skip to content', interactive: 'Interactive documentation', empty: 'No matching pages',
        markdown: 'Copy Markdown', close: 'Close', directory: 'All pages'
    }],
    ['zh-CN', {
        other: 'en', shortDocs: '文档',
        docs: '文档', benchmarks: '性能', releases: '版本更新', language: 'English', search: '搜索文档', theme: '切换主题',
        filter: '筛选标题', contents: '本页内容', previous: '上一篇', next: '下一篇',
        skip: '跳到正文', interactive: '交互文档', empty: '没有匹配的页面',
        markdown: '复制 Markdown', close: '关闭', directory: '全部章节'
    }]
]);

// Use NgDoc's ordering rather than the file system order for both rails and article pagination.
export function chaptersFor(pages, locale) {
    const categories = new Map();
    const ordered = pages.filter(page => page.locale === locale)
        .sort((a, b) => a.categoryOrder - b.categoryOrder || a.order - b.order);
    for (const page of ordered) {
        if (!page.route.startsWith('/documentation/' + locale + '/')) {
            throw new Error(`Invalid documentation route for ${page.file}`);
        }
        if (!categories.has(page.category)) {
            const title = page.categoryTitle;
            if (!title) throw new Error(`Missing category title for ${page.category}`);
            categories.set(page.category, {title, number: String(categories.size + 1).padStart(2, '0'), pages: []});
        }
        categories.get(page.category).pages.push(page);
    }
    return [...categories.values()];
}

// Only constant markup is parsed as HTML. Labels, metadata, headings and URLs are
// assigned through DOM APIs so an attribute or a title cannot inject markup.
const template = `<!doctype html><html data-theme="dark"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title></title><meta name="description">
<link rel="canonical">
<link rel="icon" href="/favicon.ico">
<script>try{const t=localStorage.getItem('ng-doc-theme-id');if(t==='light'||t==='auto'&&matchMedia('(prefers-color-scheme: light)').matches)document.documentElement.dataset.theme='light'}catch{}</script>
<link rel="stylesheet">
<script type="module"></script>
</head><body>
<a class="skip" href="#doc-main"></a>
<header class="topbar"><div>
    <button class="menu js" aria-controls="doc-sidebar">
        <svg viewBox="0 0 24 24" aria-hidden="true"><rect x="2" y="3" width="20" height="18" rx="2"/><path d="M9 3v18"/></svg>
    </button>
    <a class="brand" href="/"><img src="/favicon.ico" alt="" width="30" height="30">Kronos ORM</a>
    <nav></nav>
    <button class="search js" aria-keyshortcuts="/" aria-haspopup="dialog">
        <svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="10" cy="10" r="7"/><path d="m15 15 6 6"/></svg>
        <span></span><kbd>/</kbd>
    </button>
    <button class="markdown js" data-copy="markdown"></button>
    <a class="language"></a>
    <button class="theme js">
        <svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 3a9 9 0 0 0 0 18Z" fill="currentColor"/></svg>
    </button>
    <a class="github" href="https://github.com/Kronos-orm/Kronos-orm" aria-label="GitHub"></a>
</div></header>
<dialog><form method="dialog">
    <input type="search" autofocus autocomplete="off">
    <button>Esc</button>
</form><p role="status"></p><div class="results"></div></dialog>
<dialog class="drawer"><form method="dialog"><strong></strong><button>✕</button></form></dialog>
<footer><a href="https://github.com/Kronos-orm/Kronos-orm">GitHub</a> · <a href="https://www.apache.org/licenses/LICENSE-2.0">Apache 2.0</a></footer>
</body></html>`;

/** Append strings as text nodes, including the text beside an inline icon or chapter number. */
function elements(document) {
    return (tag, attributes = {}, ...children) => {
        const node = document.createElement(tag);
        for (const [name, value] of Object.entries(attributes)) node.setAttribute(name, value);
        node.append(...children);
        return node;
    };
}

function metadata({document, el, t, locale, alternate}, {page, description, revision, chapters}) {
    const canonical = new URL(page ? page.route + '/' : '/documentation/' + locale + '/', site).href;
    document.documentElement.lang = locale;
    document.title = page ? page.title + ' | Kronos ORM' : 'Kronos ORM ' + t.docs;
    document.querySelector('meta[name="description"]').content = description ?? chapters.map(chapter => chapter.title).join(' · ');
    document.querySelector('link[rel="canonical"]').href = canonical;
    document.head.append(
        el('link', {rel: 'alternate', hreflang: locale, href: canonical}),
        el('link', {rel: 'alternate', hreflang: t.other, href: new URL(alternate, site).href})
    );
    const suffix = '?v=' + encodeURIComponent(revision);
    document.querySelector('link[rel="stylesheet"]').href = '/assets/static-docs.css' + suffix;
    document.querySelector('script[type="module"]').src = '/assets/static-docs.js' + suffix;
}

function topbar({document, el, t, base, alternate}, page) {
    const one = selector => document.querySelector(selector);
    one('.skip').textContent = t.skip;
    const nav = one('.topbar nav');
    nav.setAttribute('aria-label', t.docs);
    nav.append(
        el('a', {href: base}, t.shortDocs),
        el('a', {href: base + 'resources/benchmark/'}, t.benchmarks),
        el('a', {href: base + 'resources/release-notes/'}, t.releases)
    );
    one('.language').href = alternate;
    one('.language').hreflang = t.other;
    one('.language').textContent = t.language;
    one('.theme').title = t.theme;
    one('.theme').setAttribute('aria-label', t.theme);
    one('.search span').textContent = t.search;
    one('dialog input').placeholder = t.search;
    for (const control of document.querySelectorAll('.search, dialog:not(.drawer), dialog input')) {
        control.setAttribute('aria-label', t.search);
    }
    for (const close of document.querySelectorAll('dialog button')) close.setAttribute('aria-label', t.close);
    if (page) {
        one('.menu').setAttribute('aria-label', t.directory);
        one('.drawer').setAttribute('aria-label', t.directory);
        one('.drawer strong').textContent = t.directory;
        one('.markdown').textContent = t.markdown;
    } else {
        one('.menu').remove();
        one('.drawer').remove();
        one('.markdown').remove();
    }
}

function chapterLinks(el, chapter, current) {
    const list = el('ul');
    for (const page of chapter.pages) {
        const link = el('a', {href: page.route + '/'}, page.title);
        if (page === current) link.setAttribute('aria-current', 'page');
        list.append(el('li', {}, link));
    }
    return list;
}

function filter({el, t}) {
    return [
        el('input', {class: 'filter js', type: 'search', 'aria-label': t.filter, placeholder: t.filter, autocomplete: 'off'}),
        el('p', {class: 'empty', role: 'status', hidden: ''}, t.empty)
    ];
}

function directory(context, chapters) {
    const {el, t} = context;
    const title = el('div', {class: 'index-title'}, el('h1', {}, 'Kronos ORM ' + t.docs), ...filter(context));
    const categories = el('div', {class: 'categories'});
    for (const chapter of chapters) {
        const heading = el('h2', {}, el('small', {}, chapter.number), chapter.title);
        categories.append(el('section', {class: 'chapter'}, heading, chapterLinks(el, chapter)));
    }
    return el('main', {id: 'doc-main', class: 'directory'}, title, categories);
}

function sidebar(context, chapters, page) {
    const {el, t} = context;
    const nav = el('nav', {class: 'sidebar', id: 'doc-sidebar', 'aria-label': t.directory}, ...filter(context));
    for (const chapter of chapters) {
        const summary = el('summary', {}, el('small', {}, chapter.number), chapter.title);
        const group = el('details', {class: 'chapter'}, summary, chapterLinks(el, chapter, page));
        group.open = chapter.pages.includes(page);
        nav.append(group);
    }
    return nav;
}

function pagination({el, t}, pages, current) {
    const index = pages.indexOf(current);
    const link = (page, label) => page
        ? el('a', {href: page.route + '/'}, el('small', {}, label), page.title)
        : el('span');
    return el('div', {class: 'pager'},
        link(index > 0 ? pages.at(index - 1) : null, '← ' + t.previous),
        link(pages.at(index + 1), t.next + ' →'));
}

function contents({el, t}, article) {
    const list = el('ol');
    for (const heading of article.querySelectorAll('h2[id], h3[id]')) {
        if (!heading.id) continue;
        const link = el('a', {href: '#' + encodeURIComponent(heading.id)}, heading.textContent.trim());
        list.append(el('li', {class: heading.localName}, link));
    }
    if (!list.childElementCount) return null;
    const details = el('details', {open: ''}, el('summary', {}, t.contents), list);
    return el('nav', {class: 'toc', 'aria-label': t.contents}, details);
}

function reader(context, {chapters, page, article}) {
    const {el, t, base} = context;
    const current = chapters.find(chapter => chapter.pages.includes(page));
    const trail = el('div', {class: 'trail'}, el('a', {href: base}, t.directory), el('span', {}, '/'), current.title);
    const interactive = el('a', {class: 'interactive', href: '/#' + page.route}, t.interactive + ' ↗');
    const pager = pagination(context, chapters.flatMap(chapter => chapter.pages), page);
    const layout = el('div', {class: 'layout'}, sidebar(context, chapters, page));
    const toc = contents(context, article);
    if (toc) layout.append(toc);
    else layout.classList.add('no-toc');
    // Leave the source article attached to its own document for the Markdown export.
    const content = context.document.importNode(article, true);
    layout.append(el('main', {id: 'doc-main'}, trail, content, interactive, pager));
    return layout;
}

export function renderDocument(options) {
    const {locale, page, chapters} = options;
    const t = languages.get(locale);
    if (!t) throw new Error('Unsupported documentation language');
    const dom = new JSDOM(template);
    try {
        const {document} = dom.window;
        const el = elements(document);
        const base = '/documentation/' + locale + '/';
        const alternate = (page ? page.route + '/' : base).replace(base, '/documentation/' + t.other + '/');
        const context = {document, el, t, base, locale, alternate};
        metadata(context, options);
        topbar(context, page);
        const footer = document.querySelector('footer');
        footer.before(page ? reader(context, options) : directory(context, chapters));
        if (icp) {
            footer.append(el('a', {class: 'icp-footer', href: 'https://beian.miit.gov.cn/',
                target: '_blank', rel: 'noopener noreferrer'}, icp));
        }
        return dom.serialize();
    } finally {
        dom.window.close();
    }
}
