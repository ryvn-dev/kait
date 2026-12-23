// Serves the built index on this machine only, to try it with a client:  node scripts/serve.js [index file] [port]

import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';

import { hostHeaderValidationResponse, localhostAllowedHostnames, localhostAllowedOrigins, originValidationResponse } from '@modelcontextprotocol/server';

import { createDocsHandler } from '../src/server.js';

const [file = 'dist/index.json', port = '8787'] = process.argv.slice(2);
const handler = createDocsHandler(JSON.parse(await readFile(file, 'utf8')));

createServer(async (incoming, outgoing) => {
    const chunks = [];
    for await (const chunk of incoming) chunks.push(chunk);
    const request = new Request(`http://${incoming.headers.host}${incoming.url}`, {
        method: incoming.method,
        headers: incoming.headers,
        body: chunks.length === 0 ? undefined : Buffer.concat(chunks)
    });
    const response =
        hostHeaderValidationResponse(request, localhostAllowedHostnames()) ??
        originValidationResponse(request, localhostAllowedOrigins()) ??
        (await handler.fetch(request));
    outgoing.writeHead(response.status, Object.fromEntries(response.headers));
    outgoing.end(Buffer.from(await response.arrayBuffer()));
}).listen(Number(port), '127.0.0.1', () => console.log(`http://127.0.0.1:${port}/mcp`));
