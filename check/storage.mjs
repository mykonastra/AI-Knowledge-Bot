import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { existsSync, mkdtempSync, readFileSync, rmSync, rmdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';

const bash = process.argv[2] ?? 'bash';
const root = fileURLToPath(new URL('../', import.meta.url));
const project = 'kb-storage-' + randomUUID().slice(0, 8);
const directory = mkdtempSync(join(tmpdir(), 'kb-storage-'));
const archive = join(directory, 'storage backup.tar.gz');
const failed = join(directory, 'failed backup.tar.gz');
const broken = join(directory, 'broken.tar.gz');
const invalid = join(directory, 'invalid.tar.gz');
const gzipShim = join(directory, 'gzip');
const collections = '/api/v2/tenants/default_tenant/databases/default_database/collections';
const env = { ...process.env, COMPOSE_PROJECT_NAME: project, MSYS_NO_PATHCONV: '1' };
let restoredVolume;

function docker(...args) {
    return execFileSync('docker', args, { cwd: root, env, encoding: 'utf8', timeout: 100000 }).trim();
}

const composeFiles = ['-f', 'compose.yml', '-f', 'check/runtime.compose.yml'];
const compose = (...args) => docker('compose', '-p', project, ...composeFiles, ...args);
const recovery = (...args) => docker('compose', '-p', project + '-restored', ...composeFiles, '-f', 'compose.restore.yml', ...args);
const bashPath = path => path.replaceAll('\\', '/');

function runBash(...args) {
    const run = spawnSync(bash, args, { cwd: root, env, encoding: 'utf8', timeout: 120000 });
    if (run.error) throw run.error;
    return run;
}

const script = (file, source) => runBash('deploy/' + file, bashPath(source));

async function request(origin, path, body) {
    const options = { signal: AbortSignal.timeout(3500) };
    if (body !== undefined) {
        options.method = 'POST';
        options.headers = { 'Content-Type': 'application/json' };
        options.body = JSON.stringify(body);
    }
    const response = await fetch('http://' + origin + path, options);
    assert.ok(response.ok, await response.clone().text());
    return response.json();
}

async function ready(origin) {
    assert.match(origin, /^127\.0\.0\.1:[1-9]\d+$/);
    const deadline = Date.now() + 40000;
    let error;
    while (Date.now() < deadline) {
        try {
            const result = await request(origin, collections);
            assert.ok(Array.isArray(result));
            return result;
        } catch (failure) {
            error = failure;
            await delay(350);
        }
    }
    throw new Error('Chroma did not return its collection catalog', { cause: error });
}

const active = 'github-101';
const archived = 'archive/github-101';
const activeDocument = 'a'.repeat(64);
const archivedDocument = 'b'.repeat(64);
const wanted = 'RLS-210 现行确认时限为 10 分钟。';
const previous = 'RLS-210 原确认时限为 45 分钟。';

function volumeNames() {
    return docker('volume', 'ls', '--quiet', '--filter', 'label=io.knowledgebot.restore=true').split('\n').filter(Boolean).sort();
}

async function verifyWorkspace(origin, id) {
    const route = collections + '/' + id;
    const retained = await request(origin, route + '/get', {
        where: { workspace: archived }, include: ['documents', 'metadatas']
    });
    assert.deepEqual(retained.ids, [archivedDocument + '-1']);
    assert.deepEqual(retained.documents, [previous]);
    const search = await request(origin, route + '/query', {
        where: { workspace: active }, query_embeddings: [[1, 0, 0]], n_results: 2, include: ['documents', 'metadatas']
    });
    assert.deepEqual(search.ids, [[activeDocument + '-1']]);
    assert.deepEqual(search.documents, [[wanted]]);
}

try {
    compose('up', '-d', '--wait', '--wait-timeout', '90', 'chroma');
    let original = compose('port', 'chroma', '8000');
    await ready(original);
    const seeded = await request(original, collections, {
        name: 'storage-verification', get_or_create: true, configuration: { hnsw: { space: 'cosine' } }
    });
    assert.match(seeded.id, /^[a-f0-9-]{36}$/);
    await request(original, collections + '/' + seeded.id + '/upsert', {
        ids: [activeDocument + '-1', archivedDocument + '-1'],
        embeddings: [[1, 0, 0], [1, 0, 0]],
        documents: [wanted, previous],
        metadatas: [
            { workspace: active, document_id: activeDocument, part: 1 },
            { workspace: archived, document_id: archivedDocument, part: 1 }
        ]
    });
    await verifyWorkspace(original, seeded.id);

    writeFileSync(gzipShim, `#!/usr/bin/env bash
set -eu
[[ $(docker inspect --format '{{.State.Running}}' "$TEST_CHROMA") == true ]]
printf 'Chroma was running when the archive check failed.\\n' >&2
exit 73
`, { mode: 0o700 });
    const interrupted = runBash('-c', 'shim=$(cd -- "$1" && pwd) && PATH="$shim:$PATH" TEST_CHROMA="$3" bash deploy/backup.sh "$2"',
        'backup-check', bashPath(directory), bashPath(failed), compose('ps', '-q', 'chroma'));
    assert.equal(interrupted.status, 73, interrupted.stderr);
    assert.match(interrupted.stderr, /Chroma was running/);
    assert.equal(existsSync(failed), false);
    original = compose('port', 'chroma', '8000');
    await ready(original);
    await verifyWorkspace(original, seeded.id);

    const saved = script('backup.sh', archive);
    assert.equal(saved.status, 0, saved.stderr);
    original = compose('port', 'chroma', '8000');
    await ready(original);
    await verifyWorkspace(original, seeded.id);
    assert.equal(compose('ps', '--all', '-q', 'app'), '');

    const previousVolumes = volumeNames();
    const bytes = readFileSync(archive);
    assert.notEqual(script('backup.sh', archive).status, 0);
    assert.deepEqual(readFileSync(archive), bytes);
    writeFileSync(broken, bytes.subarray(0, Math.floor(bytes.length / 2)));
    const incomplete = script('restore.sh', broken);
    assert.notEqual(incomplete.status, 0);
    assert.match(incomplete.stderr, /gzip integrity check/);
    assert.deepEqual(volumeNames(), previousVolumes);

    writeFileSync(join(directory, 'chroma.sqlite3'), 'not a database');
    const sample = runBash('-c', 'tar --force-local -C "$1" -czf "$2" ./chroma.sqlite3', 'archive-check',
        bashPath(directory), bashPath(invalid));
    assert.equal(sample.status, 0, sample.stderr);
    const unreadable = script('restore.sh', invalid);
    assert.notEqual(unreadable.status, 0);
    assert.match(unreadable.stderr, /valid SQLite database/);
    assert.deepEqual(volumeNames(), previousVolumes);

    const recovered = script('restore.sh', archive);
    assert.equal(recovered.status, 0, recovered.stderr);
    const candidate = recovered.stdout.trim();
    assert.match(candidate, /^[A-Za-z0-9][A-Za-z0-9_.-]+$/);
    assert.ok(!previousVolumes.includes(candidate) && volumeNames().includes(candidate));
    restoredVolume = candidate;
    env.KB_RESTORE_VOLUME = restoredVolume;
    recovery('up', '-d', '--wait', '--wait-timeout', '90', 'chroma');
    const recoveredOrigin = recovery('port', 'chroma', '8000');
    const catalog = await ready(recoveredOrigin);
    assert.ok(catalog.some(collection => collection.id === seeded.id));
    await verifyWorkspace(recoveredOrigin, seeded.id);
    await verifyWorkspace(original, seeded.id);
    console.log('A real Chroma backup restored both workspaces and supported a scoped vector search.');
    console.log('Chroma restarted before archive validation. Failed backups published no archive.');
    console.log('Incomplete and unreadable archives were rejected without changing the original data.');
} finally {
    const cleanup = [];
    if (restoredVolume) cleanup.push(() => recovery('down', '--volumes'), () => docker('volume', 'rm', restoredVolume));
    cleanup.push(() => compose('down', '--volumes'), () => {
        for (const file of [archive, failed, broken, invalid, gzipShim, join(directory, 'chroma.sqlite3')]) {
            rmSync(file, { force: true });
        }
        rmdirSync(directory);
    });
    for (const task of cleanup) {
        try {
            task();
        } catch (error) {
            console.error('Could not clean up an isolated storage check resource:', error.message);
            process.exitCode = 1;
        }
    }
}
