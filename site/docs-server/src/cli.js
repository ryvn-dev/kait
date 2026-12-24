#!/usr/bin/env node
// The command `kait`: the docs server over stdio, and the setup of a client for it.

import { readFile } from 'node:fs/promises';
import { parseArgs } from 'node:util';

import manifest from '../package.json' with { type: 'json' };
import { clients, configure, Refusal, snippet } from './clients.js';

const names = Object.keys(clients).join(', ');

const help = `kait ${manifest.version}: the documentation of Kait, the Kotlin library for AI agents, for coding agents.

Usage:
  npx @ryvn-dev/kait@latest mcp init --client <client>   set a client up for the docs server, in this directory
  npx @ryvn-dev/kait@latest mcp                          run the docs server on stdin and stdout; the client does this

Clients: ${names}

Options:
  --client <client>   the client to set up
  -h, --help          print this text
  -v, --version       print the version

The documentation is in the package. The server opens no network connection.`;

/** A command line that asks for nothing this program does. */
class UsageError extends Error {}

async function serve() {
    const { serveStdio } = await import('@modelcontextprotocol/server/stdio');
    const { docsServerFactory } = await import('./server.js');
    const index = JSON.parse(await readFile(new URL('../dist/index.json', import.meta.url), 'utf8'));
    // stdout carries the protocol. An error can quote a message of the client, so only its kind is told.
    serveStdio(docsServerFactory(index), { onerror: error => console.error(`kait: a message was not understood (${error.name})`) });
    if (process.stdin.isTTY) {
        console.error('The Kait docs server is running and waits for a client on stdin. Press Ctrl+C to stop it.');
        console.error('To set a client up: npx @ryvn-dev/kait@latest mcp init --client <client>');
    }
}

async function init(name) {
    if (name === undefined) throw new UsageError(`Name the client: npx @ryvn-dev/kait@latest mcp init --client <client>\nClients: ${names}`);
    if (!Object.hasOwn(clients, name)) throw new UsageError(`Unknown client: ${name}\nClients: ${names}`);
    const client = clients[name];
    if (client.steps) {
        console.log(client.steps);
    } else {
        try {
            const { file, changed } = await configure(client, process.cwd());
            console.log(changed ? `Added the kait server to ${file}\n` : `The kait server is already in ${file}\n`);
        } catch (error) {
            if (!(error instanceof Refusal)) throw error;
            console.error(`${error.message} Nothing was changed.\n\nThe entry to put there by hand:\n\n${snippet(client)}`);
            process.exitCode = 1;
            return;
        }
    }
    console.log('Next:');
    for (const step of [...client.next, 'Ask: "Search the Kait docs for how to retry a write tool."']) console.log(`  - ${step}`);
}

async function main() {
    let parsed;
    try {
        parsed = parseArgs({
            allowPositionals: true,
            options: {
                client: { type: 'string' },
                help: { type: 'boolean', short: 'h' },
                version: { type: 'boolean', short: 'v' }
            }
        });
    } catch (error) {
        // Node adds a second sentence about arguments that begin with a dash; no command here takes one.
        throw new UsageError(`${error.message.split(/\. |\n/)[0]}\n\n${help}`);
    }
    const { values, positionals } = parsed;
    const command = positionals.join(' ');
    if (values.version) console.log(manifest.version);
    else if (values.help) console.log(help);
    else if (command === 'mcp init') await init(values.client);
    else if (command === 'mcp' && values.client !== undefined) throw new UsageError(`--client is for init: npx @ryvn-dev/kait@latest mcp init --client ${values.client}`);
    else if (command === 'mcp') await serve();
    else throw new UsageError(command === '' ? help : `Unknown command: kait ${command}\n\n${help}`);
}

try {
    await main();
} catch (error) {
    if (!(error instanceof UsageError)) throw error;
    console.error(error.message);
    process.exitCode = 2;
}
