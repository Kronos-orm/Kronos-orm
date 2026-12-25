import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {literal} from '../docs-model.mjs';

export const escape = value => value.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('"', '&quot;');
const site = new URL(process.env.DOCS_SITE_URL ?? 'https://kotlinorm.com');
const icp = (process.env.DOCS_ICP_NUMBER ?? '').trim();
const project = 'https://github.com/Kronos-orm/Kronos-orm';
const labels = {
    en: {
        docs: 'Documentation', benchmarks: 'Benchmarks', releases: 'Releases', language: '简体中文', search: 'Search docs', theme: 'Switch theme',
        filter: 'Filter pages', contents: 'On this page', previous: 'Previous', next: 'Next',
        skip: 'Skip to content', interactive: 'Interactive documentation', empty: 'No matching pages',
        markdown: 'Copy Markdown', close: 'Close', directory: 'All pages'
    },
    'zh-CN': {
        docs: '文档', benchmarks: '性能', releases: '版本更新', language: 'English', search: '搜索文档', theme: '切换主题',
        filter: '筛选标题', contents: '本页内容', previous: '上一篇', next: '下一篇',
        skip: '跳到正文', interactive: '交互文档', empty: '没有匹配的页面',
        markdown: '复制 Markdown', close: '关闭', directory: '全部章节'
    }
};

// Use NgDoc's ordering rather than the file system order for both rails and article pagination.
export function chaptersFor(pages, locale) {
    const categories = new Map();
    const ordered = pages.filter(page => page.locale === locale)
        .sort((a, b) => a.categoryOrder - b.categoryOrder || a.order - b.order);
    for (const page of ordered) {
        if (!categories.has(page.category)) {
            const source = readFileSync(join(dirname(dirname(page.file)), 'ng-doc.category.ts'), 'utf8');
            const title = literal(source, 'title');
            if (!title) throw new Error(`Missing category title for ${page.category}`);
            categories.set(page.category, {title, number: String(categories.size + 1).padStart(2, '0'), pages: []});
        }
        categories.get(page.category).pages.push(page);
    }
    return [...categories.values()];
}

function topbar(locale, alternate, page) {
    const t = labels[locale];
    return `<a class="skip" href="#doc-main">${t.skip}</a>
<header class="topbar"><div>
    ${page ? `<button class="menu js" aria-label="${t.directory}" aria-controls="doc-sidebar">
        <svg viewBox="0 0 24 24" aria-hidden="true"><rect x="2" y="3" width="20" height="18" rx="2"/><path d="M9 3v18"/></svg>
    </button>` : ''}
    <a class="brand" href="/"><img src="/favicon.ico" alt="" width="30" height="30">Kronos ORM</a>
    <nav aria-label="${t.docs}">
        <a href="/documentation/${locale}/">${locale === 'en' ? 'Docs' : t.docs}</a>
        <a href="/documentation/${locale}/resources/benchmark/">${t.benchmarks}</a>
        <a href="/documentation/${locale}/resources/release-notes/">${t.releases}</a>
    </nav>
    <button class="search js" aria-label="${t.search}" aria-keyshortcuts="/" aria-haspopup="dialog">
        <svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="10" cy="10" r="7"/><path d="m15 15 6 6"/></svg>
        <span>${t.search}</span><kbd>/</kbd>
    </button>
    ${page ? `<button class="markdown js" data-copy="markdown">${t.markdown}</button>` : ''}
    <a class="language" hreflang="${locale === 'en' ? 'zh-CN' : 'en'}" href="${alternate}/">${t.language}</a>
    <button class="theme js" aria-label="${t.theme}" title="${t.theme}">
        <svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 3a9 9 0 0 0 0 18Z" fill="currentColor"/></svg>
    </button>
    <a class="github" href="${project}" aria-label="GitHub"></a>
</div></header>
<dialog aria-label="${t.search}"><form method="dialog">
    <input type="search" placeholder="${t.search}" aria-label="${t.search}" autofocus autocomplete="off">
    <button aria-label="${t.close}">Esc</button>
</form><p role="status"></p><div class="results"></div></dialog>
${page ? `<dialog class="drawer" aria-label="${t.directory}">
    <form method="dialog"><strong>${t.directory}</strong><button aria-label="${t.close}">✕</button></form>
</dialog>` : ''}`;
}

function chapterLinks(chapter, current) {
    return `<ul>${chapter.pages.map(page => `<li><a href="${page.route}/"${page === current ? ' aria-current="page"' : ''}>${escape(page.title)}</a></li>`).join('')}</ul>`;
}

function filter(t) {
    return `<input class="filter js" type="search" aria-label="${t.filter}" placeholder="${t.filter}" autocomplete="off">
    <p class="empty" role="status" hidden>${t.empty}</p>`;
}

function sidebar(chapters, page, t) {
    const groups = chapters.map(chapter => `
        <details class="chapter"${chapter.pages.includes(page) ? ' open' : ''}>
            <summary><small>${chapter.number}</small>${escape(chapter.title)}</summary>
            ${chapterLinks(chapter, page)}
        </details>`).join('');
    return `<nav id="doc-sidebar" class="sidebar" aria-label="${t.directory}">${filter(t)}${groups}</nav>`;
}

function pagination(pages, current, t) {
    const index = pages.indexOf(current);
    const link = (page, label) => page ? `<a href="${page.route}/"><small>${label}</small>${escape(page.title)}</a>` : '<span></span>';
    return `<div class="pager">${link(pages[index - 1], '← ' + t.previous)}${link(pages[index + 1], t.next + ' →')}</div>`;
}

function body(locale, chapters, page, article) {
    const t = labels[locale];
    if (!page) {
        return `<main id="doc-main" class="directory">
            <div class="index-title"><h1>Kronos ORM ${t.docs}</h1>${filter(t)}</div>
            <div class="categories">${chapters.map(chapter => `<section class="chapter">
                <h2><small>${chapter.number}</small>${escape(chapter.title)}</h2>
                ${chapterLinks(chapter)}
            </section>`).join('')}</div>
        </main>`;
    }
    const current = chapters.find(chapter => chapter.pages.includes(page));
    const headings = [...article.querySelectorAll('h2[id], h3[id]')].filter(node => node.id);
    const list = headings.map(heading => `<li class="${heading.localName}"><a href="#${encodeURIComponent(heading.id)}">${escape(heading.textContent.trim())}</a></li>`).join('');
    const toc = list ? `<nav class="toc" aria-label="${t.contents}">
        <details open><summary>${t.contents}</summary><ol>${list}</ol></details>
    </nav>` : '';
    return `<div class="layout${list ? '' : ' no-toc'}">
        ${sidebar(chapters, page, t)}
        ${toc}
        <main id="doc-main">
            <div class="trail"><a href="/documentation/${locale}/">${t.directory}</a><span>/</span>${escape(current.title)}</div>
            ${article.outerHTML}
            <a class="interactive" href="/#${page.route}">${t.interactive} ↗</a>
            ${pagination(chapters.flatMap(chapter => chapter.pages), page, t)}
        </main>
    </div>`;
}

export function renderDocument({locale, chapters, page, article, description, revision}) {
    const route = page?.route ?? `/documentation/${locale}`;
    const other = locale === 'en' ? 'zh-CN' : 'en';
    const alternate = route.replace(`/documentation/${locale}`, `/documentation/${other}`);
    const canonical = new URL(route + '/', site).href;
    const title = page ? `${escape(page.title)} | Kronos ORM` : `Kronos ORM ${labels[locale].docs}`;
    return `<!doctype html><html lang="${locale}" data-theme="dark"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${title}</title><meta name="description" content="${escape(description ?? chapters.map(chapter => chapter.title).join(' · '))}">
<link rel="canonical" href="${canonical}">
<link rel="alternate" hreflang="${locale}" href="${canonical}">
<link rel="alternate" hreflang="${other}" href="${new URL(alternate + '/', site).href}">
<link rel="icon" href="/favicon.ico">
<script>try{const t=localStorage.getItem('ng-doc-theme-id');if(t==='light'||t==='auto'&&matchMedia('(prefers-color-scheme: light)').matches)document.documentElement.dataset.theme='light'}catch{}</script>
<link rel="stylesheet" href="/assets/static-docs.css?v=${revision}">
<script type="module" src="/assets/static-docs.js?v=${revision}"></script>
</head><body>
${topbar(locale, alternate, page)}
${body(locale, chapters, page, article)}
<footer><a href="${project}">GitHub</a> · <a href="https://www.apache.org/licenses/LICENSE-2.0">Apache 2.0</a>
${icp ? `<a class="icp-footer" href="https://beian.miit.gov.cn/" target="_blank" rel="noopener noreferrer">${escape(icp)}</a>` : ''}</footer>
</body></html>`;
}
