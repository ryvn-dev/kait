// `kait mcp init` as a user runs it: a process in a project directory, and the files it leaves there.

import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { mkdir, mkdtemp, readdir, readFile, realpath, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { afterEach, beforeEach, test } from 'node:test';

import { env, root } from './support/package.js';

let project;

beforeEach(async () => {
    project = await realpath(await mkdtemp(join(tmpdir(), 'kait-init-')));
});

afterEach(() => rm(project, { recursive: true }));

function kait(...args) {
    const { status, stdout, stderr } = spawnSync(process.execPath, [join(root, 'src', 'cli.js'), ...args], { cwd: project, encoding: 'utf8', env });
    return { status, stdout, stderr };
}

const init = client => kait('mcp', 'init', '--client', client);

function refused(client, about) {
    const { status, stderr } = init(client);
    assert.equal(status, 1, about);
    // Node's own exit code for a crash is 1 too, so the message is what tells a refusal.
    assert.match(stderr, /Nothing was changed/, about);
}

const read = file => readFile(join(project, file), 'utf8');

async function write(file, text) {
    await mkdir(dirname(join(project, file)), { recursive: true });
    await writeFile(join(project, file), text);
}

// What each client that keeps a JSON file gets in an empty directory.
const created = {
    claude: ['.mcp.json', { mcpServers: { kait: { command: 'npx', args: ['@ryvn-dev/kait@latest', 'mcp'] } } }],
    cursor: ['.cursor/mcp.json', { mcpServers: { kait: { command: 'npx', args: ['@ryvn-dev/kait@latest', 'mcp'] } } }],
    vscode: ['.vscode/mcp.json', { servers: { kait: { type: 'stdio', command: 'npx', args: ['@ryvn-dev/kait@latest', 'mcp'] } } }],
    opencode: [
        'opencode.json',
        {
            $schema: 'https://opencode.ai/config.json',
            mcp: { kait: { type: 'local', command: ['npx', '@ryvn-dev/kait@latest', 'mcp'], enabled: true } }
        }
    ]
};

for (const [client, [file, config]] of Object.entries(created)) {
    const key = Object.keys(config).at(-1);

    test(`${client}: an empty directory gets ${file} and nothing else`, async () => {
        const { status, stdout, stderr } = init(client);
        assert.equal(status, 0, stderr);
        assert.equal(await read(file), `${JSON.stringify(config, null, 2)}\n`);
        assert.ok(stdout.includes(join(project, file)), stdout);
        assert.match(stdout, /Next:/);
        const files = (await readdir(project, { recursive: true, withFileTypes: true })).filter(entry => entry.isFile());
        assert.equal(files.length, 1);
    });

    test(`${client}: another server and every other key stay as they are, byte for byte`, async () => {
        const before =
            `{\n    "zeta": [1,2,   3],\n    "${key}": {\n        "other": { "command":"x", "env": {"A": "\\u00e9"} }\n    },\n` +
            `    "last": 1.50\n}`;
        await write(file, before);
        assert.equal(init(client).status, 0);
        const after = await read(file);
        const entry = JSON.stringify(config[key].kait, null, 4).replaceAll('\n', '\n        ');
        assert.equal(after, before.replace('} }\n    }', `} },\n        "kait": ${entry}\n    }`));
        assert.deepEqual(JSON.parse(after), {
            zeta: [1, 2, 3],
            [key]: { other: { command: 'x', env: { A: 'é' } }, kait: config[key].kait },
            last: 1.5
        });
    });

    test(`${client}: a second run changes nothing and says so`, async () => {
        init(client);
        const first = await read(file);
        const { status, stdout } = init(client);
        assert.equal(status, 0);
        assert.equal(await read(file), first);
        assert.match(stdout, /already/);
    });

    test(`${client}: a broken file is refused and left as it is, and no part of it is printed`, async () => {
        const broken = `{\n  "${key}": {\n    "other": { "env": { "KEY": "secret7391" "B": 1 } }\n  }\n}\n`;
        await write(file, broken);
        const { status, stdout, stderr } = init(client);
        assert.equal(status, 1);
        assert.equal(await read(file), broken);
        assert.ok(stderr.includes(`${join(project, file)} is not valid JSON`), stderr);
        assert.match(stderr, /Nothing was changed/);
        assert.match(stderr, /"@ryvn-dev\/kait@latest"/, 'the entry to add by hand is printed');
        assert.doesNotMatch(stdout + stderr, /secret7391/);
    });

    test(`${client}: a server named kait that starts something else is not replaced`, async () => {
        const other = `{ "${key}": { "kait": { "url": "https://docs.example/mcp" } } }\n`;
        await write(file, other);
        const { status, stderr } = init(client);
        assert.equal(status, 1);
        assert.equal(await read(file), other);
        assert.match(stderr, /already has a different server named kait/);
    });
}

test('codex: the command and the TOML are printed, and no file is written', async () => {
    const { status, stdout } = init('codex');
    assert.equal(status, 0);
    assert.ok(stdout.includes('codex mcp add kait -- npx @ryvn-dev/kait@latest mcp'), stdout);
    assert.ok(stdout.includes('[mcp_servers.kait]\ncommand = "npx"\nargs = ["@ryvn-dev/kait@latest", "mcp"]\n'), stdout);
    assert.ok(stdout.includes('~/.codex/config.toml'), stdout);
    assert.deepEqual(await readdir(project), []);
});

test('comments and a trailing comma stay where the client allows them', async () => {
    const before = '{\r\n\t// my servers\r\n\t"servers": {\r\n\t\t"a": { "url": "https://a.example" }, // the "first" }\r\n\t\t/* no more */\r\n\t},\r\n}\r\n';
    await write('.vscode/mcp.json', before);
    assert.equal(init('vscode').status, 0);
    const entry = '\t\t"kait": {\r\n\t\t\t"type": "stdio",\r\n\t\t\t"command": "npx",\r\n\t\t\t"args": [\r\n\t\t\t\t"@ryvn-dev/kait@latest",\r\n\t\t\t\t"mcp"\r\n\t\t\t]\r\n\t\t},\r\n';
    assert.equal(await read('.vscode/mcp.json'), before.replace('/* no more */\r\n', `/* no more */\r\n${entry}`));

    const noted = '{\n  "servers": {\n    "a": {} // the last\n  }\n}\n';
    await write('.vscode/mcp.json', noted);
    assert.equal(init('vscode').status, 0);
    assert.ok((await read('.vscode/mcp.json')).startsWith('{\n  "servers": {\n    "a": {}, // the last\n    "kait": {\n'));

    const between = '{\n  "servers": {\n    "a": {}, /* } one */\n    "b": {} /* two */\n  }\n}\n';
    await write('.vscode/mcp.json', between);
    assert.equal(init('vscode').status, 0);
    assert.ok((await read('.vscode/mcp.json')).startsWith('{\n  "servers": {\n    "a": {}, /* } one */\n    "b": {}, /* two */\n    "kait": {\n'));
});

test('a comment is refused where the file must be plain JSON', async () => {
    const commented = '{\n  // mine\n  "mcpServers": {}\n}\n';
    await write('.mcp.json', commented);
    refused('claude');
    assert.equal(await read('.mcp.json'), commented);
});

test('the entry finds its place in files of other shapes', async () => {
    const kaitEntry = created.claude[1].mcpServers.kait;
    const shapes = {
        '': { mcpServers: { kait: kaitEntry } },
        ' \n': { mcpServers: { kait: kaitEntry } },
        '{}': { mcpServers: { kait: kaitEntry } },
        '{\n}\n': { mcpServers: { kait: kaitEntry } },
        '{"mcpServers":{}}': { mcpServers: { kait: kaitEntry } },
        '{"mcpServers":{"a":{"command":"x"}}}': { mcpServers: { a: { command: 'x' }, kait: kaitEntry } },
        '{"a":{"mcpServers":{"b":1}}}': { a: { mcpServers: { b: 1 } }, mcpServers: { kait: kaitEntry } },
        '{\n  "a": "{ \\" }"\n}\n': { a: '{ " }', mcpServers: { kait: kaitEntry } },
        '\uFEFF{\n  "mcpServers": {\n    "a": {}\n  }\n}\n': { mcpServers: { a: {}, kait: kaitEntry } }
    };
    for (const [before, expected] of Object.entries(shapes)) {
        await write('.mcp.json', before);
        const { status, stderr } = init('claude');
        assert.equal(status, 0, `${JSON.stringify(before)}: ${stderr}`);
        const after = await read('.mcp.json');
        assert.equal(after.startsWith('\uFEFF'), before.startsWith('\uFEFF'));
        assert.deepEqual(JSON.parse(after.replace(/^\uFEFF/, '')), expected, JSON.stringify(before));
    }
});

test('a file that holds something else than servers is refused', async () => {
    for (const other of ['[]', '"text"', '{"mcpServers": []}', '{"mcpServers": null}', '{"mcpServers": {"kait": 1}}']) {
        await write('.mcp.json', other);
        refused('claude', other);
        assert.equal(await read('.mcp.json'), other);
    }
    await write('.vscode/mcp.json', '{ "servers": { , } }');
    refused('vscode');
    assert.equal(await read('.vscode/mcp.json'), '{ "servers": { , } }');

    const utf16 = Buffer.from('\uFEFF{"mcpServers": {}}', 'utf16le');
    await write('.mcp.json', utf16);
    refused('claude');
    assert.deepEqual(await readFile(join(project, '.mcp.json')), utf16);
});

test('opencode: a project that has only opencode.jsonc keeps that one file', async () => {
    await write('opencode.jsonc', '{\n  // mine\n  "model": "a/b"\n}\n');
    assert.equal(init('opencode').status, 0);
    assert.equal(existsSync(join(project, 'opencode.json')), false);
    const after = await read('opencode.jsonc');
    assert.ok(after.startsWith('{\n  // mine\n  "model": "a/b",\n  "mcp": {\n    "kait": {\n'), after);
});

test('opencode: a refusal names the file that was read', async () => {
    await write('opencode.jsonc', Buffer.from('\uFEFF{}', 'utf16le'));
    const { status, stderr } = init('opencode');
    assert.equal(status, 1);
    assert.ok(stderr.startsWith(`${join(project, 'opencode.jsonc')} is not UTF-8 text.`), stderr);
});

test('a place that cannot be written is reported by name', async () => {
    await write('.cursor', 'a file');
    const { status, stderr } = init('cursor');
    assert.equal(status, 1);
    assert.ok(stderr.includes(join(project, '.cursor', 'mcp.json')), stderr);
    assert.doesNotMatch(stderr, /\n\s+at /, 'no stack trace');
});

test('an unknown command, client or option names the valid ones and exits with 2', async () => {
    const clients = /claude, cursor, vscode, codex, opencode/;
    for (const [args, message] of [
        [['mcp', 'init', '--client', 'zed'], clients],
        [['mcp', 'init'], clients],
        [['mcp', 'init', '--client'], clients],
        [['mcp', 'install'], /init/],
        [['mcp', '--client', 'claude'], /^--client is for init: npx @ryvn-dev\/kait@latest mcp init --client claude\n/],
        [['mpc'], /npx @ryvn-dev\/kait@latest mcp/],
        [['mcp', '--port', '1'], /--client/],
        [[], /npx @ryvn-dev\/kait@latest mcp/]
    ]) {
        const { status, stdout, stderr } = kait(...args);
        assert.equal(status, 2, args.join(' '));
        assert.equal(stdout, '');
        assert.match(stderr, message, args.join(' '));
    }
    assert.deepEqual(await readdir(project), []);
});

test('help and version are printed on request', async () => {
    const { version } = JSON.parse(await readFile(join(root, 'package.json'), 'utf8'));
    assert.deepEqual(kait('--version'), { status: 0, stdout: `${version}\n`, stderr: '' });
    for (const args of [['--help'], ['-h'], ['mcp', '--help'], ['mcp', 'init', '--help']]) {
        const { status, stdout } = kait(...args);
        assert.equal(status, 0, args.join(' '));
        assert.match(stdout, /npx @ryvn-dev\/kait@latest mcp init --client/, args.join(' '));
        assert.match(stdout, /claude, cursor, vscode, codex, opencode/, args.join(' '));
    }
});
