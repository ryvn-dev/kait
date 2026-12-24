// The search index: built once when the site is deployed, loaded once when the server starts.

import MiniSearch from 'minisearch';

export const INDEX_FORMAT = 1;
const SUMMARY_LENGTH = 240;

/** The same options build and load the index; a change here needs a new INDEX_FORMAT. */
const searchOptions = {
    fields: ['heading', 'title', 'text'],
    storeFields: ['heading', 'title', 'address', 'summary'],
    searchOptions: { boost: { heading: 3, title: 2 }, prefix: true, combineWith: 'AND' }
};

function summaryOf(text) {
    const plain = text
        .replace(/^#{1,6}\s+.*$/m, '')
        .replace(/\s+/g, ' ')
        .trim();
    return plain.length <= SUMMARY_LENGTH ? plain : `${plain.slice(0, SUMMARY_LENGTH).replace(/\s+\S*$/, '')} ...`;
}

/** What is written at deploy time: the pages, where their sections are, and the search index over the sections. */
export function buildIndex(pages, base) {
    const search = new MiniSearch(searchOptions);
    const stored = {};
    const documents = [];
    for (const page of pages) {
        const sections = page.sections;
        stored[page.address] = {
            title: page.title,
            markdown: page.markdown,
            sections: sections.filter(section => section.anchor !== '').map(({ anchor, start, end }) => [anchor, start, end])
        };
        for (const section of sections) {
            const text = page.markdown.slice(section.start, section.end);
            documents.push({
                id: documents.length,
                heading: section.heading || page.title,
                title: page.title,
                address: section.anchor === '' || section.level === 1 ? page.address : `${page.address}#${section.anchor}`,
                summary: summaryOf(text),
                text
            });
        }
    }
    search.addAll(documents);
    return { format: INDEX_FORMAT, base, pages: stored, search: search.toJSON() };
}

/** The index as the server uses it. `data` is the parsed file that buildIndex wrote. */
export function loadIndex(data) {
    if (data?.format !== INDEX_FORMAT) throw new Error(`The index has format ${data?.format}, and this server reads ${INDEX_FORMAT}: build it again.`);
    const search = MiniSearch.loadJS(data.search, searchOptions);
    const base = new URL(data.base);
    const pages = new Map(Object.entries(data.pages));

    return {
        base: data.base,
        pageCount: pages.size,

        /** The best sections for `query`, each with the address of its page and section. */
        search(query, limit) {
            // Every word first: it is the precise answer. A question in whole sentences seldom has a section with all
            // of its words, so then the sections with most of them are given, best first, and never "nothing".
            let hits = search.search(query);
            if (hits.length === 0) hits = search.search(query, { combineWith: 'OR' });
            return hits
                .slice(0, limit)
                .map(hit => ({ title: hit.title, section: hit.heading, address: hit.address, summary: hit.summary }));
        },

        /**
         * The Markdown of the page at `address`, or of one section when the address has an anchor; null when the
         * address is not a page of this site. Nothing is read from a disk or a network: a page is in the index or
         * it is not there.
         */
        read(address) {
            let url;
            try {
                url = new URL(address, base);
            } catch {
                return null;
            }
            if (url.origin !== base.origin || url.search !== '' || url.username !== '' || url.password !== '') return null;
            const page = pages.get(url.origin + url.pathname) ?? pages.get(`${url.origin}${url.pathname}/`);
            if (page === undefined) return null;
            const found = url.origin + url.pathname + (pages.has(url.origin + url.pathname) ? '' : '/');
            if (url.hash === '') return { address: found, title: page.title, markdown: page.markdown };
            const anchor = decodeURIComponent(url.hash.slice(1));
            const section = page.sections.find(([name]) => name === anchor);
            if (section === undefined) return null;
            return { address: `${found}#${anchor}`, title: page.title, markdown: page.markdown.slice(section[1], section[2]) };
        }
    };
}
