import {readFileSync, writeFileSync, mkdirSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {resolve} from 'node:path';
import {download, resolveRevision, validate} from './data.mjs';
import {mount} from './report.mjs';

const output = new URL('../../src/assets/benchmark/', import.meta.url);
const style = readFileSync(new URL('report.css', import.meta.url), 'utf8');

/** Package a single self-contained renderer for the hash route, static pages and desktop. */
export function renderer(data) {
    // The full JSON stays available as a separate artifact. Only embed the fields used on screen.
    // Publish the raw JSON separately. Both the grid and chart consume the same unrounded means.
    const means = matrix => Object.fromEntries(Object.entries(matrix).map(([id, row]) =>
        [id, Object.fromEntries(Object.entries(row).map(([name, samples]) =>
            [name, samples.reduce((total, value) => total + value, 0) / samples.length]))]));
    const databases = Object.fromEntries(Object.entries(data.databases).map(([key,{server,matrix}]) =>
        [key,{server,means:means(matrix)}]));
    const {kronos} = data.versions;
    const literal = JSON.stringify({benchmark:data.benchmark, versions:{kronos}, databases}).replaceAll('<', '\\u003c');
    return `(() => {
        const report = ${literal};
        const style = ${JSON.stringify(style)};
        const mount = ${mount.toString()};
        if (customElements.get('kronos-statistics')) return;
        customElements.define('kronos-statistics', class extends HTMLElement {
            static observedAttributes = ['lang'];
            connectedCallback() {
                if (!this.shadowRoot) this.attachShadow({mode: 'open'});
                mount(this.shadowRoot, report, style, this.lang);
            }
            attributeChangedCallback() {
                if (this.shadowRoot) this.connectedCallback();
            }
        });
    })();\n`;
}

export function desktop(data, lang = 'zh-CN') {
    return `<!doctype html><html lang="${lang}"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Kronos ORM · Benchmarks</title>
<style>body{margin:auto;background:#0e1119;color-scheme:dark;padding:clamp(16px,4vw,64px);max-width:1232px}
@media print{body{background:white;color-scheme:light;padding:0}}</style></head>
<body><kronos-statistics standalone dark lang="${lang}"></kronos-statistics><script>${renderer(data)}</script></body></html>`;
}

async function main() {
    if (process.argv[2] === '--resolve') {
        console.log(await resolveRevision());
        return;
    }
    const input = process.env.BENCHMARK_FILE;
    if (input && process.env.CI) throw new Error('CI requires an immutable benchmarkresult revision');
    const revision = input ? 'local' : process.env.BENCHMARK_REVISION || await resolveRevision();
    const data = input ? validate(JSON.parse(readFileSync(input, 'utf8'))) : await download(revision);
    mkdirSync(output, {recursive: true});
    writeFileSync(new URL('report.js', output), renderer(data));
    writeFileSync(new URL('benchmark.json', output), JSON.stringify(data) + '\n');
    writeFileSync(new URL('revision.txt', output), revision + '\n');
    for (const language of ['en', 'zh-CN']) {
        writeFileSync(new URL(`report-${language}.html`, output), desktop(data, language));
    }
    console.log(`Benchmark ${revision} · run ${data.run} · 54 workloads × 6 adapters`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) await main();
