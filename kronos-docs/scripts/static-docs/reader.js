// Enhance server-rendered links and articles without bootstrapping the Angular application.
const html = document.documentElement;
const zh = html.lang === 'zh-CN';
const one = selector => document.querySelector(selector);
const revision = new URL(import.meta.url).search;

function theme(dark) {
    html.dataset.theme = dark ? 'dark' : 'light';
    one('kronos-statistics')?.toggleAttribute('dark', dark);
}

theme(html.dataset.theme === 'dark');
one('.theme').onclick = () => {
    theme(html.dataset.theme !== 'dark');
    try { localStorage.setItem('ng-doc-theme-id', html.dataset.theme); } catch { /* Private mode */ }
};
try { localStorage.setItem('language', html.lang); } catch { /* Private mode */ }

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
filter.addEventListener('input', () => {
    const query = filter.value.toLowerCase().trim();
    for (const {node, links} of chapters) {
        for (const {item, title} of links) item.hidden = !title.includes(query);
        node.hidden = links.every(({item}) => item.hidden);
        if (node.tagName === 'DETAILS') {
            if (query && node.dataset.previous === undefined) node.dataset.previous = String(node.open);
            if (query) node.open = !node.hidden;
            else if (node.dataset.previous !== undefined) {
                node.open = node.dataset.previous === 'true';
                delete node.dataset.previous;
            }
        }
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
async function load() {
    const [policy, response] = await Promise.all([
        import('./static-search.js' + revision),
        fetch('/assets/ng-doc/indexes.json')
    ]);
    if (!response.ok) throw Error('Missing index');
    return policy.createDocumentationSearch(await response.json(), html.lang);
}

async function search() {
    const query = input.value.trim();
    results.replaceChildren();
    status.textContent = '';
    if (!query) return;
    if (!loading) status.textContent = zh ? '正在加载…' : 'Loading…';
    try {
        const rank = await (loading ??= load());
        if (query !== input.value.trim() || !dialog.open) return;
        const matches = rank(query);
        status.textContent = matches.length ? '' : zh ? '找不到相关文档' : 'No matching pages';
        for (const {index} of matches) {
            const link = document.createElement('a');
            link.href = index.route + '/';
            const title = document.createElement('strong');
            title.textContent = index.title;
            const body = document.createElement('span');
            body.textContent = index.content;
            link.append(title, body);
            results.append(link);
        }
    } catch {
        loading = undefined;
        status.textContent = zh ? '暂时无法加载搜索，请重试' : 'Search could not load. Please try again.';
    }
}

input.addEventListener('input', search);
one('.search').onclick = () => {
    dialog.showModal();
    input.select();
    if (input.value.trim()) search();
};
dialog.addEventListener('keydown', event => {
    if (event.isComposing) return;
    // Search inputs normally consume the first Escape to clear the text.
    // Keep the query for the next opening and dismiss the dialog immediately.
    if (event.key === 'Escape') {
        event.preventDefault();
        dialog.close();
        return;
    }
    const links = [...results.querySelectorAll('a')];
    if (event.key === 'Enter' && event.target === input) {
        event.preventDefault();
        links[0]?.click();
    } else if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
        event.preventDefault();
        const next = links.indexOf(event.target) + (event.key === 'ArrowDown' ? 1 : -1);
        (links[next] ?? input).focus();
    }
});
document.addEventListener('keydown', event => {
    if (event.defaultPrevented || event.isComposing || dialog.open || drawer?.open || event.altKey) return;
    if ((event.metaKey || event.ctrlKey) ? event.key.toLowerCase() !== 'k' :
        event.key !== '/' || event.target.closest('input,textarea,[contenteditable]')) return;
    event.preventDefault();
    one('.search').click();
});
html.classList.add('ready');
