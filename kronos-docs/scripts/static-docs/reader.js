/* eslint-disable @lwc/lwc/no-restricted-browser-globals-during-ssr, compat/compat, es-x/no-array-prototype-map, es-x/no-arrow-functions, es-x/no-destructuring, es-x/no-for-of-loops, es-x/no-import-meta, es-x/no-optional-catch-binding, es-x/no-optional-chaining, es-x/no-spread-elements, lodash/prefer-lodash-method -- Browser ES modules, native platform APIs, client-only code, standard URL support. */
// Enhance server-rendered links and articles without bootstrapping the Angular application.
const root = document.documentElement;
const zh = root.lang === 'zh-CN';
const locale = zh ? 'zh-CN' : 'en';
const one = selector => document.querySelector(selector);
const revision = new URL(import.meta.url).search;

function savePreference(key, value) {
    try { window.localStorage.setItem(key, value); } catch { /* Private mode */ }
}

function theme(dark) {
    root.dataset.theme = dark ? 'dark' : 'light';
    one('kronos-statistics')?.toggleAttribute('dark', dark);
}

theme(root.dataset.theme === 'dark');
one('.theme').onclick = () => {
    theme(root.dataset.theme !== 'dark');
    savePreference('ng-doc-theme-id', root.dataset.theme);
};
savePreference('language', locale);

const language = one('.language');
const interactive = one('.interactive');
const hashRoute = interactive?.getAttribute('href');
function updateLinks() {
    language.search = location.search;
    language.hash = location.hash;
    if (interactive) interactive.setAttribute('href', hashRoute + location.search + location.hash);
}
window.addEventListener('hashchange', updateLinks);
updateLinks();

// Keep all chapters in HTML so search engines and readers without JS can follow every link.
const filter = one('.filter');
const chapters = [...document.querySelectorAll('.chapter')].map(node => ({
    node, links: [...node.querySelectorAll('li')].map(item => ({
        item, title: (item.textContent + ' ' + item.firstElementChild.pathname).toLowerCase()
    }))
}));

// Filtering may open several chapters. Clearing the filter must restore the reader's choices.
function updateChapter(node, query) {
    if (node.tagName !== 'DETAILS') return;
    if (query) {
        if (node.dataset.previous === undefined) node.dataset.previous = String(node.open);
        node.open = !node.hidden;
    } else if (node.dataset.previous !== undefined) {
        node.open = node.dataset.previous === 'true';
        delete node.dataset.previous;
    }
}

filter.addEventListener('input', () => {
    const query = filter.value.toLowerCase().trim();
    for (const {node, links} of chapters) {
        for (const {item, title} of links) item.hidden = !title.includes(query);
        node.hidden = links.every(({item}) => item.hidden);
        updateChapter(node, query);
    }
    one('.empty').hidden = !chapters.every(({node}) => node.hidden);
});
filter.addEventListener('keydown', event => {
    if (event.key === 'Enter') one('.chapter:not([hidden]) li:not([hidden]) a')?.click();
});

const activePage = one('a[aria-current="page"]');
if (activePage && activePage.getBoundingClientRect().bottom > window.innerHeight - 20) {
    const sidebar = one('.sidebar');
    sidebar.scrollTop = activePage.getBoundingClientRect().top - sidebar.clientHeight / 2;
}

const drawer = one('.drawer');
if (drawer) {
    // Move the navigation rather than duplicating the entire tree and its filter on mobile.
    const mobile = matchMedia('(max-width: 900px)');
    const sidebar = one('.sidebar');
    const menu = one('.menu');
    const layout = one('.layout');
    const sync = () => menu.setAttribute('aria-expanded', String(
        mobile.matches ? drawer.open : !layout.classList.contains('collapsed')));
    menu.onclick = () => {
        if (mobile.matches) {
            drawer.append(sidebar);
            drawer.showModal();
            activePage?.scrollIntoView({block: 'nearest'});
        } else layout.classList.toggle('collapsed');
        sync();
    };
    drawer.addEventListener('close', () => {
        layout.prepend(sidebar);
        sync();
    });
    mobile.addEventListener('change', () => {
        if (!mobile.matches) drawer.close();
        sync();
    });
    sync();
}

const contents = one('.toc details');
if (contents) {
    const narrow = matchMedia('(max-width: 1240px)');
    const adapt = () => { contents.open = !narrow.matches; };
    adapt();
    narrow.addEventListener('change', adapt);
    const links = [...contents.querySelectorAll('a')];
    contents.addEventListener('click', event => {
        if (narrow.matches && event.target.closest('a')) contents.open = false;
    });
    if ('IntersectionObserver' in window) {
        const headings = links.map(link => document.getElementById(decodeURIComponent(link.hash.slice(1))));
        let previous;
        const observer = new IntersectionObserver(() => {
            if (narrow.matches) return;
            const index = headings.findLastIndex(node => node.getBoundingClientRect().top <= 100);
            const active = links[Math.max(0, index)];
            if (previous === active) return;
            previous?.removeAttribute('aria-current');
            active.setAttribute('aria-current', 'location');
            previous = active;
            const bounds = active.getBoundingClientRect();
            if (bounds.top < 100 || bounds.bottom > window.innerHeight - 20) {
                one('.toc').scrollTop += bounds.top - window.innerHeight / 2;
            }
        }, {rootMargin: '-90px 0px 0px'});
        headings.forEach(node => observer.observe(node));
    }
}

async function copy(button, read) {
    const label = button.textContent;
    button.disabled = true;
    try {
        await navigator.clipboard.writeText(await read());
        button.textContent = zh ? '已复制' : 'Copied';
    } catch {
        button.textContent = zh ? '复制失败' : 'Copy failed';
    }
    setTimeout(() => {
        button.textContent = label;
        button.disabled = false;
    }, 1500);
}

const markdown = one('.markdown');
if (markdown) markdown.onclick = () => copy(markdown, async () => {
    const pathname = new URL(one('link[rel="canonical"]').href).pathname;
    const response = await fetch(pathname + 'index.md');
    if (!response.ok || response.headers.get('Content-Type')?.includes('text/html')) throw Error('Missing Markdown');
    return response.text();
});
for (const pre of document.querySelectorAll('article pre')) {
    const block = document.createElement('div');
    block.className = 'example';
    const button = document.createElement('button');
    button.textContent = zh ? '复制' : 'Copy';
    button.onclick = () => copy(button, () => pre.textContent);
    pre.replaceWith(block);
    block.append(pre, button);
}

// Fetch the shared index and ranking module only for the first nonempty search.
const dialog = one('dialog[aria-label]:not(.drawer)');
const input = one('dialog input');
const results = one('.results');
const status = one('dialog [role=status]');
let loading;
let searchVersion = 0;

async function load() {
    const [policy, response] = await Promise.all([
        import('./static-search.js' + revision),
        fetch('/assets/ng-doc/indexes.json')
    ]);
    if (!response.ok) throw Error('Missing index');
    const rank = policy.createDocumentationSearch(await response.json(), locale);
    // Only navigate to known pages in the current language, even with an outdated search index.
    const destinations = new Map();
    for (const anchor of document.querySelectorAll('.chapter li a')) {
        destinations.set(anchor.pathname, anchor.href);
    }
    return {rank, destinations};
}

function showResults(matches, destinations) {
    const list = document.createDocumentFragment();
    for (const {index} of matches) {
        const destination = destinations.get(index.route + '/');
        if (!destination) continue;
        const link = document.createElement('a');
        link.href = destination;
        const title = document.createElement('strong');
        title.textContent = index.title;
        const body = document.createElement('span');
        body.textContent = index.content;
        link.append(title, body);
        list.append(link);
    }
    results.replaceChildren(list);
    const empty = zh ? '找不到相关文档' : 'No matching pages';
    status.textContent = results.childElementCount ? '' : empty;
}

function searchIndex() {
    if (!loading) {
        status.textContent = zh ? '正在加载…' : 'Loading…';
        loading = load().catch(error => {
            loading = undefined;
            throw error;
        });
    }
    return loading;
}

async function search() {
    const version = ++searchVersion;
    const query = input.value.trim();
    results.replaceChildren();
    status.textContent = '';
    if (!query) return;
    try {
        const {rank, destinations} = await searchIndex();
        if (version !== searchVersion || !dialog.open) return;
        showResults(rank(query), destinations);
    } catch {
        if (version !== searchVersion || !dialog.open) return;
        status.textContent = zh ? '暂时无法加载搜索，请重试' : 'Search could not load. Please try again.';
    }
}

input.addEventListener('input', search);
one('.search').onclick = () => {
    dialog.showModal();
    input.select();
    if (input.value.trim()) search();
};
function moveResultFocus(event) {
    event.preventDefault();
    const links = [...results.querySelectorAll('a')];
    const step = event.key === 'ArrowDown' ? 1 : -1;
    const next = links.indexOf(event.target) + step;
    (links[next] ?? input).focus();
}

dialog.addEventListener('keydown', event => {
    if (event.isComposing) return;
    // Search inputs normally consume the first Escape to clear the text.
    // Keep the query for the next opening and dismiss the dialog immediately.
    if (event.key === 'Escape') {
        event.preventDefault();
        dialog.close();
        return;
    }
    if (event.key === 'Enter' && event.target === input) {
        event.preventDefault();
        results.querySelector('a')?.click();
    } else if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
        moveResultFocus(event);
    }
});

function isSearchShortcut(event) {
    if (event.metaKey || event.ctrlKey) return event.key.toLowerCase() === 'k';
    return event.key === '/' && !event.target.closest('input,textarea,[contenteditable]');
}

document.addEventListener('keydown', event => {
    if (event.defaultPrevented || event.isComposing || dialog.open || drawer?.open || event.altKey) return;
    if (!isSearchShortcut(event)) return;
    event.preventDefault();
    one('.search').click();
});
root.classList.add('ready');
