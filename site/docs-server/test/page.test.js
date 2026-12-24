// docs/mcp.md and the README of this package tell users what the command does: they must say what it really does.

import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { test } from 'node:test';

import { clients, withEntry } from '../src/clients.js';
import { root } from './support/package.js';

const page = await readFile(join(root, '..', '..', 'docs', 'mcp.md'), 'utf8');
const readme = await readFile(join(root, 'README.md'), 'utf8');

/** The code blocks of the section whose heading begins with `heading`. */
function blocks(heading) {
    const section = page.split(/^#{2,3} /m).filter(part => part.startsWith(heading));
    assert.equal(section.length, 1, heading);
    return [...section[0].matchAll(/^```(\w+)\n([\s\S]*?)^```$/gm)].map(([, language, code]) => ({ language, code }));
}

test('the page shows the file that the command writes for each client', () => {
    for (const client of Object.values(clients).filter(({ files }) => files)) {
        const shown = blocks(`${client.label}: \`${client.files[0]}\``);
        assert.equal(shown.length, 1, client.label);
        assert.deepEqual(JSON.parse(shown[0].code), JSON.parse(withEntry('', client)), client.label);
    }
    const [toml] = blocks('Codex: `~/.codex/config.toml`');
    assert.ok(clients.codex.steps.includes(toml.code), toml.code);
});

test('the page has the command of every client, and every command is a real one', () => {
    for (const [name, client] of Object.entries(clients)) {
        const [first] = blocks(`${client.label}\n`);
        assert.equal(first.language, 'bash');
        if (client.files) assert.equal(first.code, `npx @ryvn-dev/kait@latest mcp init --client ${name}\n`);
        else assert.ok(client.steps.includes(first.code), first.code);
    }
    for (const [text, where] of [[page, 'docs/mcp.md'], [readme, 'README.md']]) {
        const named = [...text.matchAll(/--client (\w+)/g)].map(([, name]) => name);
        assert.ok(named.length > 0, where);
        for (const name of named) assert.ok(Object.hasOwn(clients, name), `${where}: ${name}`);
    }
});
