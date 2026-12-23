// The MCP endpoint: two read-only tools over the loaded index, served by the SDK's streamable HTTP handler.
// It keeps nothing between requests and writes nothing anywhere: no log line, no counter, no cache of a query.

import { createMcpHandler, McpServer } from '@modelcontextprotocol/server';
import * as z from 'zod/v4';

import { loadIndex } from './index.js';

export const SEARCH_TOOL = 'search_kait_docs';
export const READ_TOOL = 'read_kait_page';
const MAX_RESULTS = 20;
const MAX_QUERY_LENGTH = 200;

const searchInput = z.object({
    query: z.string().min(1).max(MAX_QUERY_LENGTH).describe('Words to look for, such as "idempotency key" or an error code like KAIT-E123'),
    limit: z.number().int().min(1).max(MAX_RESULTS).optional().describe('How many sections to return at most; 5 when left out')
});

const readInput = z.object({
    address: z
        .string()
        .min(1)
        .max(500)
        .describe('The address of a page of this site, as search_kait_docs returns it; with #section it returns that section only')
});

const readOnly = { readOnlyHint: true, destructiveHint: false, idempotentHint: true, openWorldHint: false };

function text(value) {
    return { content: [{ type: 'text', text: value }] };
}

/**
 * The handler for the parsed index file. Loading the index is the only work done here, once, when the server
 * starts; a request builds a small server object and looks things up.
 */
export function createDocsHandler(indexData) {
    const index = loadIndex(indexData);

    return createMcpHandler(() => {
        const server = new McpServer({ name: 'kait-docs', version: '0.0.0' });

        server.registerTool(
            SEARCH_TOOL,
            {
                description:
                    'Searches the Kait documentation and returns the best sections, each with its title, a short ' +
                    `summary and its address. Read one with ${READ_TOOL}.`,
                inputSchema: searchInput,
                annotations: readOnly
            },
            async ({ query, limit }) => {
                const hits = index.search(query, limit ?? 5);
                if (hits.length === 0) return text(`No section matches. Try fewer or other words, or read ${index.base}llms.txt.`);
                return text(hits.map(hit => `${hit.title}: ${hit.section}\n${hit.address}\n${hit.summary}`).join('\n\n'));
            }
        );

        server.registerTool(
            READ_TOOL,
            {
                description:
                    `Returns the Markdown of one page of the Kait documentation by its address under ${index.base}, ` +
                    'or of one section when the address ends with #section. It reads no other address.',
                inputSchema: readInput,
                annotations: readOnly
            },
            async ({ address }) => {
                const page = index.read(address);
                if (page === null) {
                    return {
                        isError: true,
                        ...text(`That is not a page of ${index.base}. Take an address from ${SEARCH_TOOL}, or read ${index.base}llms.txt.`)
                    };
                }
                return text(page.markdown);
            }
        );

        return server;
    });
}

/**
 * Sends the handler one search of its own, so that the work a process does only for its first request is done
 * when the server starts and not in a caller's request. It asks for a fixed word and keeps nothing.
 */
export async function warmUp(handler) {
    const response = await handler.fetch(
        new Request('https://warm-up.invalid/mcp', {
            method: 'POST',
            headers: { 'content-type': 'application/json', accept: 'application/json, text/event-stream' },
            body: JSON.stringify({ jsonrpc: '2.0', id: 0, method: 'tools/call', params: { name: SEARCH_TOOL, arguments: { query: 'kait' } } })
        })
    );
    await response.text();
    if (response.status !== 200) throw new Error(`The warm-up request was answered with ${response.status}.`);
}
