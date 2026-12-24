// The clients that `kait mcp init` knows, and how the entry for this server gets into the file of each.

import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { dirname, join } from 'node:path';
import { isDeepStrictEqual } from 'node:util';

const NAME = 'kait';
const COMMAND = 'npx';
const ARGS = ['kait@latest', 'mcp'];

/**
 * `files` are the places the client reads in a project, the usual one first; the first that exists is used. `key` is
 * the member that holds the servers. `comments` says that the client reads its file as JSON with comments. A client
 * without `files` keeps its servers outside the project: its `steps` are printed and no file is written.
 */
export const clients = {
    claude: {
        label: 'Claude Code',
        files: ['.mcp.json'],
        key: 'mcpServers',
        entry: { command: COMMAND, args: ARGS },
        next: ['Start Claude Code in this directory and approve the kait server when it asks.', 'Type /mcp to see that it is connected.']
    },
    cursor: {
        label: 'Cursor',
        files: ['.cursor/mcp.json'],
        key: 'mcpServers',
        entry: { command: COMMAND, args: ARGS },
        next: ['Open this directory in Cursor.', 'Open Customize in the sidebar and see that the kait server is on.']
    },
    vscode: {
        label: 'VS Code',
        files: ['.vscode/mcp.json'],
        key: 'servers',
        comments: true,
        entry: { type: 'stdio', command: COMMAND, args: ARGS },
        next: ['Open this directory in VS Code.', 'Run the command "MCP: List Servers", select kait and start it.']
    },
    codex: {
        label: 'Codex',
        steps: `Codex keeps its servers in ~/.codex/config.toml, outside this project. Run:

  codex mcp add ${NAME} -- ${[COMMAND, ...ARGS].join(' ')}

Or add these lines to ~/.codex/config.toml:

[mcp_servers.${NAME}]
command = ${JSON.stringify(COMMAND)}
args = [${ARGS.map(arg => JSON.stringify(arg)).join(', ')}]
`,
        next: ['Start Codex again and type /mcp to see that it is connected.']
    },
    opencode: {
        label: 'OpenCode',
        files: ['opencode.json', 'opencode.jsonc'],
        key: 'mcp',
        comments: true,
        entry: { type: 'local', command: [COMMAND, ...ARGS], enabled: true },
        schema: 'https://opencode.ai/config.json',
        next: ['Start OpenCode in this directory.', 'Run "opencode mcp list" to see that it is connected.']
    }
};

/** A file that is left as it is, and why. */
export class Refusal extends Error {}

const isObject = value => typeof value === 'object' && value !== null && !Array.isArray(value);
// One whole comment, never a part of one or two with text between: a bracket in a comment closes nothing.
const comment = String.raw`//[^\r\n]*(?![^\r\n])|/\*(?:[^*]|\*(?!/))*\*/`;

/** `text` with a space for each character of a comment and of a comma before a closing bracket: every offset stays. */
function plainJson(text) {
    const found = new RegExp(String.raw`"(?:[^"\\\r\n]|\\.)*"|${comment}|,(?=(?:\s|${comment})*[}\]])`, 'g');
    return text.replace(found, part => (part.startsWith('"') ? part : part.replace(/[^\r\n]/g, ' ')));
}

function parse(json) {
    try {
        return JSON.parse(json);
    } catch (error) {
        // The message of JSON.parse can quote the file, and a file of servers can hold keys: only the place is told.
        const place = /line \d+ column \d+/.exec(error.message)?.[0];
        throw new Refusal(`is not valid JSON${place ? ` (${place})` : ''}`);
    }
}

/** The members of the object that opens at `open` in valid JSON, with the offsets where each starts and ends. */
function membersOf(json, open) {
    const token = /"(?:[^"\\]|\\.)*"|[{}[\]:,]|[^\s{}[\]:,"]+/g;
    token.lastIndex = open + 1;
    const members = [];
    let member = null;
    let depth = 0;
    for (;;) {
        const { 0: part, index: start } = token.exec(json);
        if (depth === 0 && part === '}') return { members, close: start };
        if (depth === 0 && part === ',') {
            member = null;
        } else if (member === null) {
            member = { name: JSON.parse(part), start };
            members.push(member);
        } else if (depth > 0 || part !== ':') {
            member.value ??= start;
            member.end = token.lastIndex;
            if (part === '{' || part === '[') depth += 1;
            if (part === '}' || part === ']') depth -= 1;
        }
    }
}

/** `text` with one member more at the end of the object that opens at `open`; nothing else of it changes. */
function insertMember(text, json, open, name, value) {
    const { members, close } = membersOf(json, open);
    const last = members.at(-1);
    const from = last?.end ?? open + 1;
    const rest = text.slice(from, close);
    const kept = rest.trimEnd();
    const comma = new RegExp(String.raw`^(?:\s|${comment})*,`).test(rest);
    const head = text.slice(0, from) + (last && !comma ? ',' : '') + kept;

    if (last && !text.slice(open, close).includes('\n')) {
        return `${head} ${JSON.stringify(name)}: ${JSON.stringify(value)}${rest.slice(kept.length)}${text.slice(close)}`;
    }
    const lineOf = offset => text.slice(text.lastIndexOf('\n', offset - 1) + 1, offset);
    const indentOf = offset => /^[ \t]*/.exec(lineOf(offset))[0];
    const unit = /\n([ \t]+)"/.exec(text)?.[1] ?? '  ';
    const newline = text.includes('\r\n') ? '\r\n' : '\n';
    const indent = last && lineOf(last.start).trim() === '' ? indentOf(last.start) : indentOf(open) + unit;
    const member = `${JSON.stringify(name)}: ${JSON.stringify(value, null, unit)}`.replaceAll('\n', newline + indent);
    const end = last ? (comma ? ',' : '') + rest.slice(kept.length) : newline + indentOf(open);
    return head + newline + indent + member + end + text.slice(close);
}

/** The text of the client's file with the entry in it: the same text when the entry is there already. */
export function withEntry(text, { key, entry, comments, schema }) {
    const mark = text.startsWith('\uFEFF') ? '\uFEFF' : '';
    const body = text.slice(mark.length);
    if (body.trim() === '') {
        return `${mark}${JSON.stringify({ ...(schema && { $schema: schema }), [key]: { [NAME]: entry } }, null, 2)}\n`;
    }
    const read = source => (comments ? plainJson(source) : source);
    const json = read(body);
    const config = parse(json);
    if (!isObject(config)) throw new Refusal('holds no JSON object');
    const servers = Object.hasOwn(config, key) ? config[key] : undefined;
    if (servers !== undefined && !isObject(servers)) throw new Refusal(`has a "${key}" that is not an object`);
    if (servers !== undefined && Object.hasOwn(servers, NAME)) {
        const there = servers[NAME];
        if (isObject(there) && Object.entries(entry).every(([name, value]) => isDeepStrictEqual(there[name], value))) return text;
        throw new Refusal(`already has a different server named ${NAME}`);
    }

    const root = json.indexOf('{');
    const place = membersOf(json, root).members.findLast(member => member.name === key);
    const after = place ? insertMember(body, json, place.value, NAME, entry) : insertMember(body, json, root, key, { [NAME]: entry });

    // What is written must be the old configuration and the entry, whatever the layout of the file was.
    const expected = { ...config, [key]: { ...servers, [NAME]: entry } };
    let result;
    try {
        result = JSON.parse(read(after));
    } catch {
        result = undefined;
    }
    if (!isDeepStrictEqual(result, expected)) throw new Refusal('has a layout that this command cannot add to');
    return mark + after;
}

async function readText(file) {
    let bytes;
    try {
        bytes = await readFile(file);
    } catch (error) {
        if (error.code === 'ENOENT') return null;
        throw error;
    }
    try {
        return new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes);
    } catch {
        throw new Refusal('is not UTF-8 text');
    }
}

/** What a user adds by hand when the file is refused. */
export function snippet({ key, entry }) {
    return JSON.stringify({ [key]: { [NAME]: entry } }, null, 2);
}

/** Writes the entry into the client's file under `directory`. Returns the file and whether it was changed. */
export async function configure(client, directory) {
    let file = join(directory, client.files[0]);
    try {
        let text = null;
        for (const name of client.files) {
            text = await readText(join(directory, name));
            if (text !== null) {
                file = join(directory, name);
                break;
            }
        }
        const after = withEntry(text ?? '', client);
        if (after === text) return { file, changed: false };
        await mkdir(dirname(file), { recursive: true });
        await writeFile(file, after);
        return { file, changed: true };
    } catch (error) {
        if (error instanceof Refusal) throw new Refusal(`${file} ${error.message}.`);
        if (error.code) throw new Refusal(`${file} cannot be read or written (${error.code}).`);
        throw error;
    }
}
