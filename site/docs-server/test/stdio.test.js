// `kait mcp` as a client starts it: a process of its own, one JSON-RPC message a line on stdin and stdout.

import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { readFile, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { after, before, test } from 'node:test';

import { BASE, env, packageCopy, root } from './support/package.js';

const guard = ['--import', join(root, 'test', 'support', 'no-network.js')];
// Where Node has its permission model, the server also runs without the right to write a file or start a process.
const locked = process.allowedNodeEnvironmentFlags.has('--permission') ? ['--permission', '--allow-fs-read=*'] : [];

let copy;
before(async () => {
    copy = await packageCopy();
});
after(() => rm(copy, { recursive: true }));

/** Starts the server; every line of its stdout must be one JSON-RPC message, and stderr is kept. */
function start() {
    const server = spawn(process.execPath, [...locked, ...guard, join(copy, 'src', 'cli.js'), 'mcp'], { cwd: copy, env });
    const waiting = new Map();
    const messages = [];
    let stderr = '';
    server.stderr.on('data', chunk => (stderr += chunk));
    const lines = createInterface({ input: server.stdout });
    lines.on('line', line => {
        const message = JSON.parse(line);
        assert.equal(message.jsonrpc, '2.0', line);
        messages.push(message);
        waiting.get(message.id)?.(message);
    });
    const ended = Promise.all([new Promise(resolve => server.on('exit', resolve)), new Promise(resolve => lines.on('close', resolve))]);
    let id = 0;
    return {
        messages,
        stderr: () => stderr,
        send: message => server.stdin.write(`${typeof message === 'string' ? message : JSON.stringify({ jsonrpc: '2.0', ...message })}\n`),
        request(method, params = {}) {
            id += 1;
            const answer = new Promise((resolve, reject) => {
                waiting.set(id, resolve);
                server.on('exit', code => reject(new Error(`the server ended with ${code}: ${stderr}`)));
            });
            this.send({ id, method, params });
            return answer;
        },
        async end() {
            server.stdin.end();
            const [code] = await ended;
            return code;
        }
    };
}

const hello = { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'test', version: '1' } };

test('a client connects, lists the tools, searches and reads a page', async () => {
    const server = start();
    const opened = await server.request('initialize', hello);
    const { version } = JSON.parse(await readFile(join(root, 'package.json'), 'utf8'));
    assert.equal(opened.result.protocolVersion, '2025-06-18');
    assert.equal(opened.result.serverInfo.name, 'kait-docs');
    assert.equal(opened.result.serverInfo.version, version);
    server.send({ method: 'notifications/initialized' });

    const { result: listed } = await server.request('tools/list');
    assert.deepEqual(listed.tools.map(tool => tool.name).sort(), ['read_kait_page', 'search_kait_docs']);

    const { result: found } = await server.request('tools/call', { name: 'search_kait_docs', arguments: { query: 'idempotency key' } });
    const address = found.content[0].text.split('\n')[1];
    assert.equal(address, `${BASE}guide/tools/#write-tools`);

    const { result: page } = await server.request('tools/call', { name: 'read_kait_page', arguments: { address } });
    assert.ok(page.content[0].text.startsWith('## Write tools\n'));

    const { result: refused } = await server.request('tools/call', { name: 'read_kait_page', arguments: { address: 'https://other.example/' } });
    assert.equal(refused.isError, true);

    assert.equal(await server.end(), 0, server.stderr());
    assert.equal(server.stderr(), '');
    assert.equal(server.messages.length, 5);
});

test('a client of the 2026-07-28 revision is answered without a handshake', async () => {
    const server = start();
    const { result } = await server.request('tools/call', {
        name: 'search_kait_docs',
        arguments: { query: 'idempotency key', limit: 1 },
        _meta: { 'io.modelcontextprotocol/protocolVersion': '2026-07-28', 'io.modelcontextprotocol/clientCapabilities': {} }
    });
    assert.match(result.content[0].text, /^Tools: Write tools\n/);
    assert.equal(await server.end(), 0);
});

test('a line that is no message is reported on stderr without its text, and the server goes on', async () => {
    const server = start();
    server.send('{"marker7391": ');
    const opened = await server.request('initialize', hello);
    assert.equal(opened.result.serverInfo.name, 'kait-docs');
    assert.equal(await server.end(), 0);
    assert.doesNotMatch(server.stderr(), /marker7391/);
});

test('the guard ends a process that uses the network', () => {
    for (const code of [
        "await fetch('http://127.0.0.1:18080/')",
        "(await import('node:net')).connect(9, '127.0.0.1')",
        "(await import('node:https')).get('https://127.0.0.1:9/')",
        "(await import('node:http')).createServer().listen(0)",
        "(await import('node:dgram')).createSocket('udp4').send('x', 9, '127.0.0.1')"
    ]) {
        const { status, stderr } = spawnSync(process.execPath, [...guard, '--input-type=module', '-e', code], { encoding: 'utf8', env });
        assert.equal(status, 86, `${code}: ${stderr}`);
    }
});
