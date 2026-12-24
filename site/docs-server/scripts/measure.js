// Measures index build, index load and request time on this machine:
//   node scripts/measure.js <pages directory> <site address> [query ...]
// The numbers are this machine's. A host with a CPU limit counts its own way: measure there before trusting them.

import { cpuUsage } from 'node:process';
import { performance } from 'node:perf_hooks';

import { buildIndex, loadIndex } from '../src/index.js';
import { readPages } from '../src/pages.js';
import { createDocsHandler, READ_TOOL, SEARCH_TOOL } from '../src/server.js';

const [directory, base, ...given] = process.argv.slice(2);
if (!directory || !base) {
    console.error('Usage: node scripts/measure.js <pages directory> <site address ending with /> [query ...]');
    process.exit(2);
}
const queries = given.length > 0 ? given : ['idempotency key', 'approval', 'write tool outcome unknown', 'KAIT-E123', 'resume', 'checkpointer conversation'];

function summary(samples) {
    const sorted = [...samples].sort((a, b) => a - b);
    const at = share => sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * share))];
    return `median ${at(0.5).toFixed(2)} ms, p95 ${at(0.95).toFixed(2)} ms, max ${sorted.at(-1).toFixed(2)} ms (${sorted.length} runs)`;
}

/** Wall time and CPU time (user and system, of the whole process) of each run of `work`, in milliseconds. */
async function time(runs, work) {
    const wall = [];
    const cpu = [];
    for (let run = 0; run < runs; run++) {
        const cpuBefore = cpuUsage();
        const before = performance.now();
        await work(run);
        wall.push(performance.now() - before);
        const used = cpuUsage(cpuBefore);
        cpu.push((used.user + used.system) / 1000);
    }
    return { wall, cpu };
}

function report(name, { wall, cpu }) {
    console.log(`${name}\n    wall: ${summary(wall)}\n    CPU:  ${summary(cpu)}`);
}

const pages = await readPages(directory, base);
let json = '';
const build = await time(5, async () => {
    json = JSON.stringify(buildIndex(pages, base));
});
const markdown = pages.reduce((sum, page) => sum + page.markdown.length, 0);
console.log(`${pages.length} pages, ${markdown} characters of Markdown; index file ${json.length} characters`);
report('index build (cut the pages, index them, write JSON)', build);

let index;
report(
    'index load (parse the JSON, load the search index), each time from the text',
    await time(20, async () => {
        index = loadIndex(JSON.parse(json));
    })
);

report(
    'search alone, in the loaded index',
    await time(600, async run => {
        index.search(queries[run % queries.length], 5);
    })
);

const handler = createDocsHandler(JSON.parse(json));
function request(method, params) {
    return new Request('https://measure.invalid/mcp', {
        method: 'POST',
        headers: { 'content-type': 'application/json', accept: 'application/json, text/event-stream' },
        body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params })
    });
}
async function answer(method, params) {
    const response = await handler.fetch(request(method, params));
    await response.text();
    if (response.status !== 200) throw new Error(`${method}: ${response.status}`);
}

report('first request of the process (tools/call search), with everything cold', await time(1, () => answer('tools/call', { name: SEARCH_TOOL, arguments: { query: queries[0] } })));
report(
    'whole request, tools/call search_kait_docs',
    await time(600, run => answer('tools/call', { name: SEARCH_TOOL, arguments: { query: queries[run % queries.length] } }))
);
const longest = pages.reduce((a, b) => (a.markdown.length >= b.markdown.length ? a : b));
report(
    `whole request, tools/call read_kait_page of the longest page (${longest.markdown.length} characters)`,
    await time(600, () => answer('tools/call', { name: READ_TOOL, arguments: { address: longest.address } }))
);
report('whole request, tools/list', await time(600, () => answer('tools/list')));
await handler.close();
