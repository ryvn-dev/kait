// Reads the site's Markdown pages and cuts them into the sections the search returns. The anchor of a section is
// read from the built page and never worked out here, so it cannot differ from the site's.

import { readdir, readFile } from 'node:fs/promises';
import { join, relative, sep } from 'node:path';

export const LLMS_FILE = 'llms.txt';

/** A heading as it is compared between the Markdown and the built page: its letters and digits only. */
function plain(text) {
    return text
        .replace(/<[^>]*>/g, '')
        .replace(/&(?:#\d+|#x[0-9a-f]+|\w+);/gi, '')
        .replace(/!?\[([^\]]*)\]\([^)]*\)/g, '$1')
        .normalize('NFKD')
        .toLowerCase()
        .replace(/[^\p{L}\p{N}]/gu, '');
}

/**
 * The headings of level 1 to 3 of a built page, in order, each with the id the site gave it. Only the page's own
 * text is read, the part inside <article>, so a heading of the menu is none.
 */
export function builtHeadings(html) {
    const article = /<article\b[\s\S]*?<\/article>/.exec(html)?.[0] ?? html;
    const headings = [];
    for (const found of article.matchAll(/<h([1-3])\b([^>]*)>([\s\S]*?)<\/h\1>/g)) {
        const id = /\bid="([^"]*)"/.exec(found[2])?.[1];
        const text = found[3].replace(/<a\b[^>]*class="[^"]*headerlink[^"]*"[\s\S]*?<\/a>/g, '');
        headings.push({ level: Number(found[1]), id, text });
    }
    return headings;
}

/**
 * The sections of one page: each begins at a heading of level 1 to 3 outside a code block, and ends before the
 * next one. `start` and `end` are offsets into the Markdown, so that a section is read without a second copy.
 *
 * No anchor is made here. `built` is what builtHeadings read from the page as the site built it, and the anchor
 * of a section is the id of the heading at the same place there; a page whose headings are not the same in both
 * is refused, since an address that the site does not have is worse than no index. Without `built`, as for a
 * plain text file, the sections have no anchor and are found under the address of their page.
 */
export function sectionsOf(markdown, built = null, name = 'the page') {
    const sections = [];
    let fence = null;
    let offset = 0;
    let open = { heading: '', level: 0, start: 0 };
    for (const line of markdown.split('\n')) {
        const mark = /^\s{0,3}(`{3,}|~{3,})/.exec(line);
        if (mark) {
            if (fence === null) fence = mark[1][0];
            else if (mark[1][0] === fence) fence = null;
        }
        const heading = fence === null ? /^(#{1,3})\s+(.+?)\s*#*\s*$/.exec(line) : null;
        if (heading) {
            if (offset > open.start) sections.push({ ...open, end: offset });
            open = { heading: heading[2], level: heading[1].length, start: offset };
        }
        offset += line.length + 1;
    }
    const end = Math.min(offset, markdown.length);
    if (end > open.start) sections.push({ ...open, end });
    const kept = sections.filter(section => markdown.slice(section.start, section.end).trim() !== '');

    const headed = kept.filter(section => section.level > 0);
    if (built !== null) {
        if (built.length !== headed.length) {
            throw new Error(`${name}: the Markdown has ${headed.length} headings of level 1 to 3 and the built page has ${built.length}.`);
        }
        headed.forEach((section, place) => {
            const real = built[place];
            if (real.level !== section.level || plain(real.text) !== plain(section.heading)) {
                throw new Error(`${name}: heading ${place + 1} is "${section.heading}" in the Markdown and "${real.text.replace(/<[^>]*>/g, '').trim()}" in the built page.`);
            }
            if (!real.id) throw new Error(`${name}: the built page gives heading ${place + 1}, "${section.heading}", no id.`);
        });
    }
    return kept.map(section => ({ ...section, anchor: built === null || section.level === 0 ? '' : built[headed.indexOf(section)].id }));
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
 * Every page under `directory`, which is the site as it was built: `<page>/index.md` is the page at
 * `<base><page>/`, with its built `index.html` beside it, from which its anchors are taken; `llms.txt` is the page
 * at `<base>llms.txt`. `base` is the address of the site and ends with a slash.
 */
export async function readPages(directory, base) {
    if (!/^https?:\/\/[^?#]+\/$/.test(base)) throw new Error(`The site's address must be an http(s) URL that ends with "/": ${base}`);
    const pages = [];
    for (const file of await indexFiles(directory)) {
        const folder = relative(directory, join(file, '..')).split(sep).join('/');
        const markdown = await readFile(file, 'utf8');
        const html = await readFile(join(file, '..', 'index.html'), 'utf8').catch(() => null);
        if (html === null) throw new Error(`${file}: there is no built index.html beside it, so its anchors are not known.`);
        const title = /^#\s+(.+)$/m.exec(markdown)?.[1] ?? folder;
        pages.push({ address: base + (folder === '' ? '' : `${folder}/`), title, markdown, sections: sectionsOf(markdown, builtHeadings(html), file) });
    }
    const llms = await readFile(join(directory, LLMS_FILE), 'utf8').catch(() => null);
    if (llms !== null) pages.push({ address: base + LLMS_FILE, title: LLMS_FILE, markdown: llms, sections: sectionsOf(llms) });
    if (pages.length === 0) throw new Error(`No <page>/index.md and no ${LLMS_FILE} under ${directory}`);
    return pages;
}
