// Prints every address the two tools can return from an index, one a line, for the site's link check:
//   node scripts/addresses.js [index file]

import { readFile } from 'node:fs/promises';

const [file = 'dist/index.json'] = process.argv.slice(2);
const index = JSON.parse(await readFile(file, 'utf8'));
const addresses = new Set();
for (const [page, stored] of Object.entries(index.pages)) {
    addresses.add(page);
    for (const [anchor] of stored.sections) addresses.add(`${page}#${anchor}`);
}
for (const stored of Object.values(index.search.storedFields)) addresses.add(stored.address);
console.log([...addresses].sort().join('\n'));
