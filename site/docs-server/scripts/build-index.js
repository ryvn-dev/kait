// Builds the index file at deploy time:  node scripts/build-index.js <pages directory> <site address> [out file]

import { mkdir, writeFile } from 'node:fs/promises';
import { dirname } from 'node:path';

import { buildIndex } from '../src/index.js';
import { readPages } from '../src/pages.js';

const [directory, base, out = 'dist/index.json'] = process.argv.slice(2);
if (!directory || !base) {
    console.error('Usage: node scripts/build-index.js <pages directory> <site address ending with /> [out file]');
    process.exit(2);
}
const pages = await readPages(directory, base);
const json = JSON.stringify(buildIndex(pages, base));
await mkdir(dirname(out), { recursive: true });
await writeFile(out, json);
console.log(`${out}: ${pages.length} pages, ${json.length} characters`);
