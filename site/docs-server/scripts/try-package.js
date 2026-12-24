// Runs a packed tarball the way a user will run it once it is published:  node scripts/try-package.js <tarball>
//
// A registry on this machine serves the tarball as @ryvn-dev/kait@latest and sends every other request on to
// registry.npmjs.org. With it, an empty npm cache and an empty directory, `npx @ryvn-dev/kait@latest mcp init --client claude`
// writes .mcp.json, and then the command in that file is started and asked. The version it prints, the version the server
// names and the Kait release its pages describe must be one. Nothing is published.

import assert from 'node:assert/strict';
import { execFile, execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdir, mkdtemp, readFile, rm } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { basename, join } from 'node:path';
import { createInterface } from 'node:readline';
import { promisify } from 'node:util';

const [tarball] = process.argv.slice(2);
if (!tarball) {
    console.error('Usage: node scripts/try-package.js <tarball>');
    process.exit(2);
}
const bytes = await readFile(tarball);
const manifest = JSON.parse(execFileSync('tar', ['-xzOf', tarball, 'package/package.json'], { encoding: 'utf8' }));
const { name, version } = manifest;

const registry = createServer((request, response) => {
    const origin = `http://${request.headers.host}`;
    const file = `/${name}/-/${basename(tarball)}`;
    if (request.url === file) {
        response.end(bytes);
    } else if (decodeURIComponent(request.url) === `/${name}`) {
        // npm asks for a scoped name with its slash encoded.
        const integrity = `sha512-${createHash('sha512').update(bytes).digest('base64')}`;
        response.setHeader('content-type', 'application/json');
        response.end(
            JSON.stringify({ name, 'dist-tags': { latest: version }, versions: { [version]: { ...manifest, dist: { tarball: origin + file, integrity } } } })
        );
    } else {
        response.writeHead(307, { location: `https://registry.npmjs.org${request.url}` }).end();
    }
});
await new Promise(resolve => registry.listen(0, '127.0.0.1', resolve));

const place = await mkdtemp(join(tmpdir(), 'kait-try-'));
const project = join(place, 'project');
await mkdir(project);
// None of this user's npm settings: a token in ~/.npmrc is not read, and no package that is cached is used.
const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^npm_|^NODE_COMPILE_CACHE$/i.test(key)));
Object.assign(env, {
    npm_config_registry: `http://127.0.0.1:${registry.address().port}/`,
    npm_config_userconfig: join(place, 'npmrc'),
    npm_config_cache: join(place, 'cache'),
    npm_config_audit: 'false',
    npm_config_update_notifier: 'false'
});

try {
    const npx = async (...args) => (await promisify(execFile)('npx', [`${name}@latest`, ...args], { cwd: project, env })).stdout;
    assert.equal(await npx('--version'), `${version}\n`);
    console.log((await npx('mcp', 'init', '--client', 'claude')).split('\n')[0]);
    const { command, args } = JSON.parse(await readFile(join(project, '.mcp.json'), 'utf8')).mcpServers.kait;
    console.log(`Starting: ${[command, ...args].join(' ')}`);

    const started = performance.now();
    const server = spawn(command, args, { cwd: project, env, stdio: ['pipe', 'pipe', 'inherit'] });
    const ended = new Promise(resolve => server.on('exit', resolve));
    const lines = createInterface({ input: server.stdout })[Symbol.asyncIterator]();
    const ask = async (method, params) => {
        server.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', id: 1, method, params })}\n`);
        const { value, done } = await lines.next();
        assert.ok(!done, `the server ended before it answered ${method}`);
        const { result, error } = JSON.parse(value);
        assert.equal(error, undefined, value);
        return result;
    };
    const call = async (tool, input) => (await ask('tools/call', { name: tool, arguments: input })).content[0].text;

    const { serverInfo } = await ask('initialize', { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'try-package', version } });
    assert.equal(serverInfo.version, version);
    console.log(`${serverInfo.name} ${serverInfo.version} answered after ${Math.round(performance.now() - started)} ms`);
    const address = (await call('search_kait_docs', { query: 'idempotency key' })).split('\n')[1];
    const section = await call('read_kait_page', { address });
    assert.match(section, /^#+ /);
    console.log(`search_kait_docs found ${address}, and read_kait_page returned ${section.length} characters of it`);
    const [, release] = /^> Kait (\S+)\. /m.exec(await call('read_kait_page', { address: address.split('#')[0] })) ?? [];
    assert.equal(release, version, `the pages in the package are those of Kait ${release}: build dist/index.json again`);
    console.log(`The pages are those of Kait ${release}`);
    server.stdin.end();
    assert.equal(await ended, 0);
} finally {
    registry.close();
    await rm(place, { recursive: true, force: true });
}
