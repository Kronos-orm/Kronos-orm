/* eslint-disable @salesforce/aura/ecma-intrinsics, es-x/no-array-prototype-map, es-x/no-arrow-functions, es-x/no-for-of-loops, es-x/no-object-entries, es-x/no-object-fromentries, lodash/prefer-lodash-method -- Node 24 ESM, native platform APIs. */
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import ts from 'typescript';
import TurndownService from 'turndown';
import {gfm} from 'turndown-plugin-gfm';
import {chaptersFor, renderDocument} from './static-docs/shell.mjs';
import {mkdirSync, readFileSync, writeFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {JSDOM} from 'jsdom';
import {checkPages} from './check-docs.mjs';
import {documentationPages, literal, root} from './docs-model.mjs';

const pages = documentationPages();
checkPages(pages);
const output = join(root, 'docs');
const site = new URL(process.env.DOCS_SITE_URL ?? 'https://kotlinorm.com');
const locales = ['en', 'zh-CN'];
const chapters = Object.fromEntries(locales.map(locale => [locale, chaptersFor(pages, locale)]));
const markdown = new TurndownService({headingStyle: 'atx', codeBlockStyle: 'fenced'});
markdown.use(gfm);
markdown.remove(['script', 'style']);
const indexes = [];
function readableText(node) {
    if (node.nodeType === 3) return node.textContent ?? '';
    const content = [...node.childNodes].map(readableText).join('');
    return /^(H[1-6]|P|PRE|LI|TD|TH|TR|BLOCKQUOTE|SECTION|DIV)$/i.test(node.nodeName) ? ` ${content} ` : content;
}
// Share ranking and excerpt logic with Angular, without loading its runtime on static pages.
const assets = {
    'static-docs.css': Buffer.concat([
        readFileSync(new URL('../scripts/static-docs/reader.css', import.meta.url)),
        readFileSync(new URL('../src/docs-reader.css', import.meta.url))
    ]),
    'static-docs.js': readFileSync(new URL('../scripts/static-docs/reader.js', import.meta.url)),
    'static-search.js': ts.transpileModule(readFileSync(new URL('../src/app/search-policy.ts', import.meta.url), 'utf8'), {
        compilerOptions: {target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext}
    }).outputText
};
const hash = createHash('sha256');
mkdirSync(new URL('../docs/assets/ng-doc/', import.meta.url), {recursive: true});
for (const [file, content] of Object.entries(assets)) {
    writeFileSync(join(output, 'assets', file), content);
    hash.update(content);
}
const revision = hash.digest('hex').slice(0, 12);
for (const page of pages) {
    const html = literal(readFileSync(page.generated, 'utf8'), 'pageContent');
    assert(html, `No generated content: ${page.generated}`);
    const header = literal(readFileSync(join(dirname(dirname(page.generated)), 'page.ts'), 'utf8'), 'headerContent');
    assert(header, `No generated header: ${page.generated}`);
    const document = new JSDOM(`<article>${header}${html}</article>`).window.document;
    const article = document.querySelector('article');
    for (const demo of article.querySelectorAll('ng-doc-demo')) {
        if (demo.getAttribute('componentname') === 'BenchmarkComponent') {
            // Static routes use the same self-contained report as Angular without a remote request.
            const stats = document.createElement('kronos-statistics');
            stats.lang = page.locale;
            stats.setAttribute('dark', '');
            const script = document.createElement('script');
            script.defer = true;
            const reportRevision = readFileSync(join(output, 'assets/benchmark/revision.txt'), 'utf8').trim();
            script.src = `/assets/benchmark/report.js?v=${reportRevision}`;
            demo.replaceWith(stats, script);
        } else {
            const link = document.createElement('a');
            link.href = `/#${page.route}`;
            link.textContent = page.locale === 'en' ? 'Open interactive example' : '打开交互示例';
            demo.replaceWith(link);
        }
    }
    article.querySelectorAll('ng-doc-heading-anchor').forEach(node => node.remove());
    article.querySelectorAll('h1 code, h2 code, h3 code, h4 code, h5 code, h6 code').forEach(code => {
        const next = code.nextSibling;
        if (next?.nodeType === 3 && /^[\p{L}\p{N}]/u.test(next.textContent ?? '')) next.textContent = ` ${next.textContent}`;
    });
    // The Angular reader opens a Wiki panel. Static documents use real, same-language
    // anchors so links also work with JavaScript disabled and in copied Markdown.
    for (const term of article.querySelectorAll('.noun')) {
        const {wikiPage, wikiAnchor} = term.dataset;
        const targets = pages.filter(candidate => candidate.locale === page.locale
            && candidate.route.endsWith('/' + wikiPage));
        assert.equal(targets.length, 1, `Expected one Wiki page for ${wikiPage} in ${page.route}`);
        const link = document.createElement('a');
        link.className = 'noun';
        link.href = targets[0].route + (wikiAnchor ? '#' + encodeURIComponent(wikiAnchor) : '');
        term.querySelectorAll('svg').forEach(icon => icon.remove());
        link.append(...term.childNodes);
        term.replaceWith(link);
    }
    article.querySelectorAll('[onclick]').forEach(node => { node.removeAttribute('onclick'); node.removeAttribute('style'); });
    for (const node of article.querySelectorAll('ng-doc-blockquote, ng-doc-tab')) {
        const replacement = document.createElement(node.localName === 'ng-doc-tab' ? 'section' : 'blockquote');
        if (node.localName === 'ng-doc-tab') {
            replacement.className = 'code-variant';
            const label = document.createElement('h3'); label.textContent = node.getAttribute('name') ?? 'Code'; replacement.append(label);
        }
        replacement.append(...node.childNodes); node.replaceWith(replacement);
    }
    for (const link of article.querySelectorAll('a[href]')) {
        const href = link.getAttribute('href');
        if (/^\/?(?:#\/)?documentation\//.test(href)) {
            const normalized = href.replace(/^\/?#?\/?/, '/');
            const [route, fragment] = normalized.split('#');
            link.setAttribute('href', `${route.replace(/\/$/, '')}/${fragment ? `#${fragment}` : ''}`);
        }
    }
    for (const image of article.querySelectorAll('img[src]')) {
        if (image.getAttribute('src').startsWith('assets/')) image.setAttribute('src', `/${image.getAttribute('src')}`);
    }
    const searchableContent = readableText(article).replace(/\s+/g, ' ').trim();
    const entry = renderDocument({
        page, article, locale: page.locale, chapters: chapters[page.locale],
        description: searchableContent.slice(0, 180), revision
    });
    const directory = join(output, page.route);
    mkdirSync(directory, {recursive: true});
    writeFileSync(join(directory, 'index.html'), entry);
    writeFileSync(join(directory, 'index.md'), markdown.turndown(article));
    indexes.push({title: page.title, section: page.title, breadcrumbs: [page.locale, page.category.split('/')[1]],
        content: searchableContent, pageType: 'guide', route: page.route});
    document.defaultView.close();
}
for (const locale of locales) {
    const index = renderDocument({locale, chapters: chapters[locale], revision});
    writeFileSync(join(output, 'documentation', locale, 'index.html'), index);
}
writeFileSync(join(output, 'assets/ng-doc/indexes.json'), JSON.stringify(indexes));
writeFileSync(join(output, 'sitemap.xml'), `<?xml version="1.0" encoding="UTF-8"?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">${pages.map(page => `<url><loc>${new URL(`${page.route}/`, site).href}</loc></url>`).join('')}</urlset>`);
writeFileSync(join(output, 'robots.txt'), `User-agent: *\nAllow: /\nSitemap: ${new URL('/sitemap.xml', site).href}\n`);
// Explicit static paths are resolved before the SPA fallback, including on hosts using _redirects.
writeFileSync(join(output, '_redirects'), `${pages.map(page => `${page.route} ${page.route}/index.html 200\n${page.route}/ ${page.route}/index.html 200`).join('\n')}\n/* /index.html 200\n`);
console.log(`Built ${pages.length} readable static documentation pages, search indexes, sitemap and redirects.`);
