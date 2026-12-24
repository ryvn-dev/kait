// A copy of this package in a temporary directory, with an index built from the fixture, so that the tests need no
// built site and do not touch dist/.

import { cp, mkdir, mkdtemp, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { basename, dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { buildIndex } from '../../src/index.js';
import { readPages } from '../../src/pages.js';

export const BASE = 'https://docs.example/kait/';
export const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const site = join(root, 'test', 'fixture', 'site');

/** The environment for a process of a test, without Node's compile cache, which can be a directory beside the project. */
export const env = { ...process.env };
delete env.NODE_COMPILE_CACHE;

export async function packageCopy() {
    const copy = await mkdtemp(join(tmpdir(), 'kait-package-'));
    const left = new Set(['node_modules', 'dist', '.wrangler']);
    await cp(root, copy, { recursive: true, filter: source => !left.has(basename(source)) });
    await symlink(join(root, 'node_modules'), join(copy, 'node_modules'), 'dir');
    await mkdir(join(copy, 'dist'));
    await writeFile(join(copy, 'dist', 'index.json'), JSON.stringify(buildIndex(await readPages(site, BASE), BASE)));
    return copy;
}
