import assert from 'node:assert/strict';
import { cp, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { buildIndex, loadIndex } from '../src/index.js';
import { builtHeadings, readPages, sectionsOf } from '../src/pages.js';
import { createDocsHandler, READ_TOOL, SEARCH_TOOL, warmUp } from '../src/server.js';

const BASE = 'https://docs.example/kait/';
const site = join(dirname(fileURLToPath(import.meta.url)), 'fixture', 'site');

let indexData;
let handler;
let written;
const real = {};
const streams = [
    [console, ['log', 'info', 'warn', 'error', 'debug', 'trace']],
    [process.stdout, ['write']],
    [process.stderr, ['write']]
];

// Nothing here may reach a network or write a line: a fetch fails the test, and every line written is kept.
before(async () => {
    real.fetch = globalThis.fetch;
    globalThis.fetch = () => assert.fail('the server made a network request');
    // The index goes through JSON, as it does between the deploy and the start of the server.
    indexData = JSON.parse(JSON.stringify(buildIndex(await readPages(site, BASE), BASE)));
    handler = createDocsHandler(indexData);
});

after(async () => {
    globalThis.fetch = real.fetch;
    await handler.close();
});

function capture() {
    written = [];
    for (const [target, names] of streams) {
        for (const name of names) {
            const key = `${target === console ? 'console' : target === process.stdout ? 'out' : 'err'}.${name}`;
            real[key] = target[name];
            target[name] = (...parts) => {
                // The test runner reports to its parent process in binary chunks on the same stream (seen on Node 26).
                // Those are not lines of the server: they go on, and every text written is kept.
                if (target !== console && typeof parts[0] !== 'string') return real[key].apply(target, parts);
                written.push(parts.map(String).join(' '));
                return true;
            };
        }
    }
}

function release() {
    for (const [target, names] of streams) {
        for (const name of names) target[name] = real[`${target === console ? 'console' : target === process.stdout ? 'out' : 'err'}.${name}`];
    }
    return written;
}

async function post(method, params, on = handler) {
    const response = await on.fetch(
        new Request('https://docs.example/mcp', {
            method: 'POST',
            headers: { 'content-type': 'application/json', accept: 'application/json, text/event-stream' },
            body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params })
        })
    );
    return { response, body: bodyOf(response, await response.text()) };
}

/** The one JSON-RPC message of a response: a JSON body, or the single event of an event stream. */
function bodyOf(response, text) {
    if (response.headers.get('content-type')?.startsWith('application/json')) return JSON.parse(text);
    const events = text.split('\n').filter(line => line.startsWith('data: '));
    assert.equal(events.length, 1, text);
    return JSON.parse(events[0].slice('data: '.length));
}

/** The same request as a client of the 2026-07-28 revision sends it: no handshake, an envelope in each request. */
function current(method, params = {}) {
    const envelope = { 'io.modelcontextprotocol/protocolVersion': '2026-07-28', 'io.modelcontextprotocol/clientCapabilities': {} };
    return handler.fetch(
        new Request('https://docs.example/mcp', {
            method: 'POST',
            headers: {
                'content-type': 'application/json',
                accept: 'application/json, text/event-stream',
                'mcp-protocol-version': '2026-07-28',
                'mcp-method': method,
                ...(params.name === undefined ? {} : { 'mcp-name': params.name })
            },
            body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params: { ...params, _meta: envelope } })
        })
    );
}

async function callTool(name, args, on = handler) {
    const { body } = await post('tools/call', { name, arguments: args }, on);
    assert.equal(body.error, undefined, JSON.stringify(body));
    return body.result;
}

test('the two tools are listed with their schemas, and both only read', async () => {
    const { response, body } = await post('tools/list');
    assert.equal(response.status, 200);
    const tools = Object.fromEntries(body.result.tools.map(tool => [tool.name, tool]));
    assert.deepEqual(Object.keys(tools).sort(), [READ_TOOL, SEARCH_TOOL].sort());
    assert.equal(SEARCH_TOOL, 'search_kait_docs');
    assert.equal(READ_TOOL, 'read_kait_page');

    const search = tools[SEARCH_TOOL].inputSchema;
    assert.equal(search.type, 'object');
    assert.deepEqual(search.required, ['query']);
    assert.equal(search.properties.query.type, 'string');
    assert.equal(search.properties.limit.type, 'integer');
    assert.equal(search.properties.limit.maximum, 20);
    assert.ok(search.properties.query.description.length > 0);

    const read = tools[READ_TOOL].inputSchema;
    assert.deepEqual(read.required, ['address']);
    assert.equal(read.properties.address.type, 'string');

    for (const tool of Object.values(tools)) {
        assert.equal(tool.annotations.readOnlyHint, true);
        assert.ok(tool.description.length > 0);
    }
});

test('a search returns sections, each with the address of its page', async () => {
    const result = await callTool(SEARCH_TOOL, { query: 'idempotency key' });
    assert.notEqual(result.isError, true);
    const hits = result.content[0].text.split('\n\n').map(hit => hit.split('\n'));
    assert.equal(hits[0][0], 'Tools: Write tools');
    assert.equal(hits[0][1], `${BASE}guide/tools/#write-tools`);
    assert.match(hits[0][2], /idempotency key/);
    for (const [, address] of hits) assert.ok(address.startsWith(BASE), address);
});

test('a search tells two sections of the same name apart by their page, and keeps the limit', async () => {
    const all = await callTool(SEARCH_TOOL, { query: 'write tools' });
    const addresses = all.content[0].text.split('\n\n').map(hit => hit.split('\n')[1]);
    assert.ok(addresses.includes(`${BASE}guide/tools/#write-tools`));
    assert.ok(addresses.includes(`${BASE}guide/verify/#write-tools`));

    const one = await callTool(SEARCH_TOOL, { query: 'write tools', limit: 1 });
    assert.equal(one.content[0].text.split('\n\n').length, 1);
});

test('a line that begins with # inside a code block is no section', async () => {
    const result = await callTool(SEARCH_TOOL, { query: 'heading code' });
    assert.match(result.content[0].text, new RegExp(`${BASE}start/#install`));
    const hits = result.content[0].text.split('\n\n').map(hit => hit.split('\n'));
    for (const [title, address] of hits) {
        assert.doesNotMatch(title, /Not a heading/);
        assert.doesNotMatch(address, /not-a-heading/);
    }
});

test('a client of the current revision is answered without a handshake, in one JSON body', async () => {
    const response = await current('tools/call', { name: SEARCH_TOOL, arguments: { query: 'idempotency key', limit: 1 } });
    assert.equal(response.status, 200);
    assert.ok(response.headers.get('content-type').startsWith('application/json'));
    const body = await response.json();
    assert.match(body.result.content[0].text, new RegExp(`^Tools: Write tools\\n${BASE}guide/tools/#write-tools\\n`));
});

test('a request that would open a stream or a session is refused', async () => {
    for (const method of ['GET', 'DELETE']) {
        const response = await handler.fetch(new Request('https://docs.example/mcp', { method, headers: { accept: 'text/event-stream' } }));
        assert.equal(response.status, 405, method);
    }
});

test('a search finds the sections that have most of its words, when none has them all', async () => {
    const result = await callTool(SEARCH_TOOL, { query: 'idempotency key zzzunknownword' });
    assert.notEqual(result.isError, true);
    const addresses = result.content[0].text.split('\n\n').map(hit => hit.split('\n')[1]);
    assert.ok(addresses.includes(`${BASE}guide/tools/#write-tools`), result.content[0].text);
});

test('the pages about the tests of Kait come after the pages for its users', async () => {
    const page = (path, markdown) => ({ address: BASE + path, title: /^# (.+)$/m.exec(markdown)[1], markdown, sections: sectionsOf(markdown) });
    const index = loadIndex(
        buildIndex(
            [
                page('coverage-ledger/', '# Coverage ledger\n\nA retry of a write, a retry after a restart, a retry of a write after a timeout, duplicate.'),
                page('guide/tools/', '# Tools\n\nThis long page says many other things first, and then how a retry of a write works after a timeout.'),
                page('guide/restart/', '# Go on later\n\nWhat a turn does after a restart.')
            ],
            BASE
        )
    );
    const found = (query, limit = 5) => index.search(query, limit).map(hit => hit.address.slice(BASE.length));

    assert.deepEqual(found('retry write timeout', 1), ['guide/tools/'], 'both have every word');
    assert.deepEqual(found('duplicate after a restart', 1), ['guide/restart/'], 'only the ledger has every word');
    assert.ok(found('retry write timeout').includes('coverage-ledger/'), 'the ledger is still found');
    assert.deepEqual(found('duplicate'), ['coverage-ledger/'], 'a word that no other page has');
    assert.equal(found('coverage ledger')[0], 'coverage-ledger/', 'a search that names the page');
    assert.equal(found('coverage ledger retry')[0], 'coverage-ledger/', 'a search that names the page and a word in it');
});

test('a search that finds nothing says so and is no error', async () => {
    const result = await callTool(SEARCH_TOOL, { query: 'zzzunknownword' });
    assert.notEqual(result.isError, true);
    assert.match(result.content[0].text, /^No section matches/);
});

test('a page is read by its address, and a section by the address a search returned', async () => {
    const page = await callTool(READ_TOOL, { address: `${BASE}guide/tools/` });
    assert.ok(page.content[0].text.startsWith('# Tools\n'));
    assert.match(page.content[0].text, /## Read tools/);

    const section = await callTool(READ_TOOL, { address: `${BASE}guide/tools/#when-the-outcome-is-unknown` });
    assert.ok(section.content[0].text.startsWith('### When the outcome is unknown\n'));
    assert.doesNotMatch(section.content[0].text, /## Read tools/);

    const llms = await callTool(READ_TOOL, { address: `${BASE}llms.txt` });
    assert.ok(llms.content[0].text.startsWith('# Kait\n'));

    const withoutSlash = await callTool(READ_TOOL, { address: `${BASE}start` });
    assert.ok(withoutSlash.content[0].text.startsWith('# Start\n'));
});

test('an address outside the site is refused, and nothing is fetched or read for it', async () => {
    const outside = [
        'https://other.example/kait/start/',
        'http://docs.example/kait/start/',
        'https://docs.example.other.example/kait/start/',
        'https://user@docs.example/kait/start/',
        'https://docs.example/kait/../secret/',
        'https://docs.example/elsewhere/',
        `${BASE}start/?x=1`,
        `${BASE}guide/`,
        `${BASE}start/index.md`,
        `${BASE}start/#no-such-section`,
        '../../../../etc/passwd',
        'file:///etc/passwd',
        '//other.example/kait/start/',
        'not an address'
    ];
    for (const address of outside) {
        const result = await callTool(READ_TOOL, { address });
        assert.equal(result.isError, true, address);
        assert.match(result.content[0].text, /^That is not a page of https:\/\/docs\.example\/kait\//, address);
    }
});

test('arguments the schema rejects do not reach the tools', async () => {
    for (const [name, args] of [
        [SEARCH_TOOL, {}],
        [SEARCH_TOOL, { query: '' }],
        [SEARCH_TOOL, { query: 'x'.repeat(201) }],
        [SEARCH_TOOL, { query: 'tools', limit: 21 }],
        [READ_TOOL, { address: 7 }]
    ]) {
        const { body } = await post('tools/call', { name, arguments: args });
        assert.ok(body.error !== undefined || body.result.isError === true, JSON.stringify(body));
    }
});

test('no state is kept between requests', async () => {
    const first = await post('tools/call', { name: SEARCH_TOOL, arguments: { query: 'write tools' } });
    await callTool(SEARCH_TOOL, { query: 'counterexample', limit: 1 });
    await callTool(READ_TOOL, { address: `${BASE}start/` });
    await callTool(READ_TOOL, { address: 'https://other.example/' });
    const again = await post('tools/call', { name: SEARCH_TOOL, arguments: { query: 'write tools' } });
    assert.deepEqual(again.body, first.body);

    // No session is opened and nothing is set on the caller.
    for (const { response } of [first, again]) {
        assert.equal(response.headers.get('mcp-session-id'), null);
        assert.equal(response.headers.get('set-cookie'), null);
    }
    // A second handler over the same data answers the same: the answer comes from the index alone.
    const other = createDocsHandler(indexData);
    assert.deepEqual((await post('tools/call', { name: SEARCH_TOOL, arguments: { query: 'write tools' } }, other)).body, first.body);
    await other.close();
    // Nor does the warm-up at start-up leave anything behind.
    const warmed = createDocsHandler(indexData);
    await warmUp(warmed);
    assert.deepEqual((await post('tools/call', { name: SEARCH_TOOL, arguments: { query: 'write tools' } }, warmed)).body, first.body);
    await warmed.close();
    // What a request needs is in the request: the index is as it was loaded.
    assert.deepEqual(indexData, JSON.parse(JSON.stringify(buildIndex(await readPages(site, BASE), BASE))));
});

test('no query and no address is logged', async () => {
    capture();
    let lines;
    try {
        await callTool(SEARCH_TOOL, { query: 'idempotency marker7391' });
        await callTool(SEARCH_TOOL, { query: 'tools' });
        await callTool(READ_TOOL, { address: `${BASE}start/#marker7391` });
        await callTool(READ_TOOL, { address: 'https://other.example/marker7391' });
        await post('tools/call', { name: SEARCH_TOOL, arguments: { query: 7391 } });
        await warmUp(handler);
    } finally {
        lines = release();
    }
    assert.deepEqual(lines, []);
});

/** The ids that the built page at `address` has on its headings. */
async function idsOf(address) {
    const folder = address.slice(BASE.length);
    return builtHeadings(await readFile(join(site, folder, 'index.html'), 'utf8')).map(heading => heading.id);
}

test('every address with an anchor that the tools can return is an id of the built page', async () => {
    const addresses = new Set();
    for (const [page, stored] of Object.entries(indexData.pages)) for (const [anchor] of stored.sections) addresses.add(`${page}#${anchor}`);
    for (const query of ['tools', 'write', 'example', 'rule report', 'agent', 'step']) {
        const result = await callTool(SEARCH_TOOL, { query, limit: 20 });
        for (const hit of result.content[0].text.split('\n\n')) addresses.add(hit.split('\n')[1]);
    }
    const anchored = [...addresses].filter(address => address.includes('#'));
    assert.ok(anchored.length >= 11, `${anchored.length} addresses with an anchor`);
    for (const address of anchored) {
        const [page, anchor] = address.split('#');
        assert.ok((await idsOf(page)).includes(anchor), `${address} is not an id of the built page`);
        assert.notEqual((await callTool(READ_TOOL, { address })).isError, true, address);
    }
});

test('an anchor is the id the built page has, also where no rule would give it', async () => {
    const dash = await callTool(SEARCH_TOOL, { query: 'rule report', limit: 1 });
    assert.equal(dash.content[0].text.split('\n')[1], `${BASE}guide/verify/#a-rule--and-its-report`);

    const twice = await callTool(SEARCH_TOOL, { query: 'example', limit: 5 });
    const addresses = twice.content[0].text.split('\n\n').map(hit => hit.split('\n')[1]);
    assert.deepEqual(addresses.sort(), [`${BASE}guide/tools/#example`, `${BASE}guide/tools/#example_1`]);
    const second = await callTool(READ_TOOL, { address: `${BASE}guide/tools/#example_1` });
    assert.match(second.content[0].text, /books a room/);
});

async function changedSite(folder, change) {
    const copy = await mkdtemp(join(tmpdir(), 'docs-server-'));
    await cp(site, copy, { recursive: true });
    const file = join(copy, folder, 'index.html');
    const html = change(await readFile(file, 'utf8'));
    if (html === null) await rm(file);
    else await writeFile(file, html);
    return copy;
}

test('the anchors follow the built page when its ids change', async () => {
    const copy = await changedSite('start', html => html.replaceAll('"install"', '"set-up"').replaceAll('#install', '#set-up'));
    try {
        const changed = buildIndex(await readPages(copy, BASE), BASE);
        assert.deepEqual(
            changed.pages[`${BASE}start/`].sections.map(([anchor]) => anchor),
            ['start', 'set-up', 'a-first-agent']
        );
    } finally {
        await rm(copy, { recursive: true });
    }
});

test('a page whose built headings are not those of its Markdown is refused, and so is one without a built page', async () => {
    const cases = [
        [html => html.replace(/<h2 id="install">[\s\S]*?<\/h2>\n/, ''), /the Markdown has 3 headings of level 1 to 3 and the built page has 2/],
        [html => html.replace('>Install<', '>Uninstall<'), /heading 2 is "Install" in the Markdown and "Uninstall" in the built page/],
        [html => html.replace('<h2 id="install">', '<h2>'), /gives heading 2, "Install", no id/],
        [() => null, /there is no built index.html beside it/]
    ];
    for (const [change, message] of cases) {
        const copy = await changedSite('start', change);
        try {
            await assert.rejects(readPages(copy, BASE), message);
        } finally {
            await rm(copy, { recursive: true });
        }
    }
});
