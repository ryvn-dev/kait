// Reads the site's Markdown pages and cuts them into the sections the search returns.

import { readdir, readFile } from 'node:fs/promises';
import { join, relative, sep } from 'node:path';

export const LLMS_FILE = 'llms.txt';

/** The anchor the site gives a heading: lower case, punctuation dropped, spaces to hyphens. */
export function slug(heading) {
    return heading
        .replace(/[`*_]/g, '')
        .normalize('NFKD')
        .toLowerCase()
        .replace(/[^\p{L}\p{N}\s_-]/gu, '')
        .trim()
        .replace(/[\s]+/g, '-');
}

/**
 * The sections of one page: each begins at a heading of level 1 to 3 outside a code block, and ends before the
 * next one. `start` and `end` are offsets into the Markdown, so that a section is read without a second copy.
 */
export function sectionsOf(markdown) {
    const sections = [];
    const used = new Map();
    let fence = null;
    let offset = 0;
    let open = { heading: '', level: 0, anchor: '', start: 0 };
    for (const line of markdown.split('\n')) {
        const mark = /^\s{0,3}(`{3,}|~{3,})/.exec(line);
        if (mark) {
            if (fence === null) fence = mark[1][0];
            else if (mark[1][0] === fence) fence = null;
        }
        const heading = fence === null ? /^(#{1,3})\s+(.+?)\s*#*\s*$/.exec(line) : null;
        if (heading) {
            if (offset > open.start) sections.push({ ...open, end: offset });
            const base = slug(heading[2]);
            const seen = used.get(base) ?? 0;
            used.set(base, seen + 1);
            open = { heading: heading[2], level: heading[1].length, anchor: seen === 0 ? base : `${base}_${seen}`, start: offset };
        }
        offset += line.length + 1;
    }
    const end = Math.min(offset, markdown.length);
    if (end > open.start) sections.push({ ...open, end });
    return sections.filter(section => markdown.slice(section.start, section.end).trim() !== '');
}

async function indexFiles(directory) {
    const found = [];
    for (const entry of await readdir(directory, { withFileTypes: true })) {
        const path = join(directory, entry.name);
        if (entry.isDirectory()) found.push(...(await indexFiles(path)));
        else if (entry.name === 'index.md') found.push(path);
    }
    return found.sort();
}

/**
 * Every page under `directory`: `<page>/index.md` is the page at `<base><page>/`, and `llms.txt` the one at
 * `<base>llms.txt`. `base` is the address of the site and ends with a slash.
 */
export async function readPages(directory, base) {
    if (!/^https?:\/\/[^?#]+\/$/.test(base)) throw new Error(`The site's address must be an http(s) URL that ends with "/": ${base}`);
    const pages = [];
    for (const file of await indexFiles(directory)) {
        const folder = relative(directory, join(file, '..')).split(sep).join('/');
        const markdown = await readFile(file, 'utf8');
        const title = /^#\s+(.+)$/m.exec(markdown)?.[1] ?? folder;
        pages.push({ address: base + (folder === '' ? '' : `${folder}/`), title, markdown });
    }
    const llms = await readFile(join(directory, LLMS_FILE), 'utf8').catch(() => null);
    if (llms !== null) pages.push({ address: base + LLMS_FILE, title: LLMS_FILE, markdown: llms });
    if (pages.length === 0) throw new Error(`No <page>/index.md and no ${LLMS_FILE} under ${directory}`);
    return pages;
}
