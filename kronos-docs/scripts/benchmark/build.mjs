/* eslint-disable @salesforce/aura/ecma-intrinsics, @typescript-eslint/explicit-module-boundary-types, es-x/no-arrow-functions, es-x/no-default-parameters, es-x/no-destructuring, es-x/no-json, es-x/no-object-entries, es-x/no-object-fromentries, es-x/no-rest-spread-properties, lodash/prefer-lodash-method -- Node 24 ESM, native platform APIs, plain JavaScript exports. */
import {readFileSync, writeFileSync, mkdirSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {resolve} from 'node:path';
import {download, resolveRevision, validate} from './data.mjs';
import {mount} from './report.mjs';

const output = new URL('../../src/assets/benchmark/', import.meta.url);
const style = readFileSync(new URL('report.css', import.meta.url), 'utf8');

/** Preserve full precision for cross-framework comparisons. Round only in the UI. */
function means(matrix) {
    return Object.fromEntries(Object.entries(matrix).map(([id, row]) =>
        [id, Object.fromEntries(Object.entries(row).map(([name, samples]) =>
            [name, samples.reduce((total, value) => total + value, 0) / samples.length]))]));
}

/** Project the validated report into the small public payload used by the homepage. */
export function overview(data) {
    const databases = Object.fromEntries(Object.entries(data.databases).map(([key, {server, matrix}]) =>
        [key, {server, means: means(matrix)}]));
    return {versions: {kronos: data.versions.kronos}, databases};
}

/** Package a single self-contained renderer for the hash route, static pages and desktop. */
export function renderer(data, summary = overview(data)) {
    const versions = data.schemaVersion === 2
        ? {...summary.versions, exposed: data.versions.exposed}
        : summary.versions;
    const literal = JSON.stringify({benchmark: data.benchmark, versions, databases: summary.databases}).replace(/</g, '\\u003c');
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

function standalone(script, lang) {
    return `<!doctype html><html lang="${lang}"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Kronos ORM · Benchmarks</title>
<style>body{margin:auto;background:#0e1119;color-scheme:dark;padding:clamp(16px,4vw,64px);max-width:1232px}
@media print{body{background:white;color-scheme:light;padding:0}}</style></head>
<body><kronos-statistics standalone dark lang="${lang}"></kronos-statistics><script>${script}</script></body></html>`;
}

export function desktop(data, lang = 'zh-CN') {
    return standalone(renderer(data), lang);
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
    const summary = overview(data);
    const script = renderer(data, summary);
    mkdirSync(output, {recursive: true});
    writeFileSync(new URL('../../src/assets/benchmark/report.js', import.meta.url), script);
    writeFileSync(new URL('overview.json', output), JSON.stringify(summary) + '\n');
    writeFileSync(new URL('benchmark.json', output), JSON.stringify(data) + '\n');
    writeFileSync(new URL('revision.txt', output), revision + '\n');
    for (const language of ['en', 'zh-CN']) {
        writeFileSync(new URL(`report-${language}.html`, output), standalone(script, language));
    }
    const rows = Object.values(summary.databases).flatMap(db => Object.values(db.means));
    console.log(`Benchmark ${revision} · run ${data.run} · ${rows.length} workloads × ${Object.keys(rows[0]).length} adapters`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) await main();
