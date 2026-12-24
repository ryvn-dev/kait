// The package as npm would publish it: its files, its version, its dependencies and its licence.

import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { readFile, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { test } from 'node:test';

import { packageCopy, root } from './support/package.js';

const read = async file => readFile(join(root, file), 'utf8');
const manifest = JSON.parse(await read('package.json'));

test('the tarball holds what runs and nothing else', async () => {
    const copy = await packageCopy();
    try {
        const { status, stdout, stderr } = spawnSync('npm', ['pack', '--dry-run', '--json', '--ignore-scripts'], { cwd: copy, encoding: 'utf8' });
        assert.equal(status, 0, stderr);
        const [packed] = JSON.parse(stdout);
        assert.equal(packed.name, '@ryvn-dev/kait');
        assert.deepEqual(packed.files.map(file => file.path).sort(), [
            'LICENSE',
            'README.md',
            'dist/index.json',
            'package.json',
            'src/cli.js',
            'src/clients.js',
            'src/index.js',
            'src/server.js'
        ]);
    } finally {
        await rm(copy, { recursive: true });
    }
});

test('the version is the one of the Kait release', async () => {
    const [, version] = /^\s*version = "([^"]+)"$/m.exec(await read('../../build.gradle.kts'));
    assert.equal(manifest.version, version, 'package.json differs from the root build.gradle.kts: npm version <version> --no-git-tag-version');
    const lock = JSON.parse(await read('package-lock.json'));
    assert.equal(lock.version, version);
    assert.equal(lock.packages[''].version, version);
});

test('every dependency is pinned to one version', () => {
    for (const [name, version] of Object.entries({ ...manifest.dependencies, ...manifest.devDependencies })) {
        assert.match(version, /^\d+\.\d+\.\d+$/, name);
    }
});

test('the licence is the one of the repository', async () => {
    assert.equal(await read('LICENSE'), await read('../../LICENSE'));
});
