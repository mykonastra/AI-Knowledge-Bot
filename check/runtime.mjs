import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { existsSync } from 'node:fs';
import { createServer } from 'node:http';
import { createInterface } from 'node:readline';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';
import { parseEvents } from './sse.mjs';

assert.equal(process.argv.length, 3, 'Usage: node check/runtime.mjs path/to/app.jar');
const jar = resolve(process.argv[2]);
assert.ok(existsSync(jar), 'Build the application before starting the runtime check.');
const root = fileURLToPath(new URL('../', import.meta.url));
const project = 'kb-runtime-' + randomUUID().slice(0, 8);
const compose = (...args) => execFileSync('docker', ['compose', '-p', project, '-f', 'compose.yml',
    '-f', 'check/runtime.compose.yml', ...args], { cwd: root, encoding: 'utf8', timeout: 135_000 });
const embedModel = 'runtime-embed:1';
const chatModel = 'runtime-chat:1';
let online = false;
let chats = 0;
let catalogChecks = 0;
let generated = '';
let generatedCitations = [1];

function json(response, status, body) {
    response.writeHead(status, { 'Content-Type': 'application/json' });
    response.end(JSON.stringify(body));
}

const ollama = createServer(async (request, response) => {
    if (request.method === 'GET' && request.url === '/api/tags') catalogChecks++;
    if (!online) {
        request.resume();
        json(response, 503, { error: 'Model temporarily unavailable' });
        return;
    }
    if (request.method === 'GET' && request.url === '/api/tags') {
        json(response, 200, { models: [{ name: embedModel }, { name: chatModel }] });
        return;
    }
    try {
        const chunks = [];
        for await (const chunk of request) chunks.push(chunk);
        const payload = JSON.parse(Buffer.concat(chunks).toString());
        if (request.url === '/api/embed' && payload.model === embedModel) {
            const texts = Array.isArray(payload.input) ? payload.input : [payload.input];
            const embeddings = texts.map(text => {
                if (text.startsWith('Instruct:') && text.includes('单独执行已审核的数据恢复方案')) return [-1, -1, -1];
                if (/应用回滚条件|怎样才触发回滚/.test(text)) return [1, 0, 0];
                if (/常规发布窗口|什么时候可以常规发布/.test(text)) return [1, 1, 1];
                if (/交接时间与内容|值班交接是几点/.test(text)) return [1, 0, 1];
                return /复盘/.test(text) ? [0, 0, 1] : [0, 1, 0];
            });
            json(response, 200, { model: embedModel, embeddings });
            return;
        }
        if (request.url === '/api/chat' && payload.model === chatModel && payload.options?.num_predict === 144
            && payload.options.seed === 42 && payload.format?.properties?.citations?.type === 'array') {
            chats++;
            response.writeHead(200, { 'Content-Type': 'application/x-ndjson' });
            response.end(JSON.stringify({ model: chatModel, created_at: new Date().toISOString(),
                message: { role: 'assistant', content: JSON.stringify({ answer: generated, citations: generatedCitations }) },
                done: true, done_reason: 'stop' }) + '\n');
            return;
        }
        json(response, 400, { error: 'Unexpected model, options, or endpoint' });
    } catch {
        if (!response.headersSent) json(response, 400, { error: 'Unexpected model request' });
    }
});

let app;
let appPort;
const logs = [];
async function eventually(description, check) {
    const deadline = Date.now() + 45_000;
    let lastError;
    while (Date.now() < deadline) {
        if (app?.exitCode !== null) throw new Error('The application exited while waiting for ' + description);
        try {
            const value = await check();
            if (value) return value;
        } catch (error) {
            lastError = error;
        }
        await delay(250);
    }
    throw new Error('Timed out waiting for ' + description, { cause: lastError });
}

const http = (path, options = {}) => fetch('http://127.0.0.1:' + appPort + path, {
    signal: AbortSignal.timeout(12_000), ...options
});

try {
    compose('up', '-d', '--wait', '--wait-timeout', '90', 'chroma');
    const chroma = compose('port', 'chroma', '8000').trim();
    assert.match(chroma, /^127\.0\.0\.1:[1-9]\d+$/);

    ollama.listen(0, '127.0.0.1');
    await once(ollama, 'listening');
    app = spawn('java', ['-jar', jar, '--server.address=127.0.0.1', '--server.port=0',
        '--kb.chroma-url=http://' + chroma, '--spring.ai.ollama.base-url=http://127.0.0.1:' + ollama.address().port,
        '--kb.oauth.enabled=false', '--kb.demo-enabled=true', '--spring.ai.ollama.chat.num-predict=144'], {
        cwd: root, env: { ...process.env, OLLAMA_CHAT_MODEL: chatModel, OLLAMA_EMBED_MODEL: embedModel },
        stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true
    });
    app.on('error', error => logs.push(error.message));
    for (const stream of [app.stdout, app.stderr]) {
        createInterface({ input: stream }).on('line', line => {
            logs.push(line);
            if (logs.length > 32) logs.shift();
            const started = /Tomcat started on port (\d+)/.exec(line);
            if (started) appPort = Number(started[1]);
        });
    }
    await eventually('Chroma readiness', async () => appPort && (await http('/readyz')).status === 200);
    const offline = await http('/healthz');
    assert.equal(offline.status, 503);
    assert.deepEqual(await offline.json(), { status: 'unavailable', indexReady: true, modelsReady: false, demoReady: false });
    const documentsPath = '/api/workspaces/demo/documents';
    assert.deepEqual(await (await http(documentsPath)).json(), []);
    assert.equal((await http('/api/workspaces/private/documents')).status, 401);
    console.log('Index readiness works during a cold model outage.');

    online = true;
    await eventually('background demo indexing', async () => (await http('/healthz')).status === 200);
    const documents = await (await http(documentsPath)).json();
    assert.equal(documents.length, 4);
    const rollback = documents.find(document => document.title === '回滚与恢复手册.md');
    assert.ok(rollback);
    const session = await http('/api/session');
    assert.equal(session.status, 200);
    const cookie = session.headers.get('set-cookie')?.split(';')[0];
    const { csrfHeader, csrfToken, model } = await session.json();
    assert.ok(cookie && csrfToken && csrfHeader);
    assert.equal(model, chatModel);
    const headers = { Cookie: cookie, [csrfHeader]: csrfToken, 'Content-Type': 'application/json', Accept: 'text/event-stream' };
    async function ask(body, terminal = 'done') {
        const response = await http('/api/workspaces/demo/ask', {
            method: 'POST', headers, body: JSON.stringify({ documentId: rollback.id, streamDraft: false, ...body })
        });
        assert.equal(response.status, 200);
        assert.match(response.headers.get('content-type'), /^text\/event-stream/);
        const events = parseEvents(await response.text());
        assert.equal(events[0]?.name, 'status');
        assert.equal(events.at(-1)?.name, terminal, JSON.stringify(events));
        return events;
    }

    generated = '核心接口错误率连续五分钟超过百分之三时触发回滚。';
    const conflicting = await ask({ question: '核心接口错误率怎样才触发回滚？' });
    assert.equal(conflicting.at(-1).data.outcome, 'excerpt');
    assert.equal(conflicting.at(-1).data.fallback, 'quantityMismatch');
    assert.match(conflicting.find(event => event.name === 'replace').data.text, /连续 5 分钟超过 2%/);
    generated = '核心接口错误率连续五分钟为百分之二时触发回滚。';
    const equality = await ask({ question: '核心接口错误率怎样才触发回滚？' });
    assert.equal(equality.at(-1).data.fallback, 'quantityMismatch');
    assert.match(equality.find(event => event.name === 'replace').data.text, /连续 5 分钟超过 2%/);
    generated = '核心接口错误率连续五分钟高于百分之二时触发回滚。';
    const grounded = await ask({ question: '核心接口错误率怎样才触发回滚？' });
    assert.equal(grounded.at(-1).data.outcome, 'answered');
    assert.deepEqual(grounded.at(-1).data.cited, [1]);
    assert.equal(chats, 3);
    console.log('The HTTP model payload keeps configured options and distinguishes exceeding a threshold from equality.');

    const incidentManual = documents.find(document => document.title === '生产故障分级.md');
    assert.ok(incidentManual);
    const comparison = { documentId: incidentManual.id, question: 'P1 和 P2 各需要多久确认？' };
    generatedCitations = [1, 2];
    generated = 'P1 在 30 分钟内确认。P2 在 10 分钟内确认。';
    const swapped = await ask(comparison);
    assert.equal(swapped.at(-1).data.outcome, 'excerpt');
    const originals = swapped.find(event => event.name === 'replace').data.text;
    assert.match(originals, /P1 告警发出后.*10 分钟内确认/);
    assert.match(originals, /P2，30 分钟内确认/);
    generated = '两个确认时限分别是 30 分钟和 10 分钟。';
    assert.equal((await ask(comparison)).at(-1).data.outcome, 'excerpt');
    generated = 'P1 在 10 分钟内确认。P2 在 30 分钟内确认。';
    const actualDeadlines = await ask(comparison);
    assert.equal(actualDeadlines.at(-1).data.outcome, 'answered');
    assert.equal(chats, 6);
    console.log('Identifier-specific checks reject swapped or unassigned deadlines and keep the independently supported equal duration.');

    const review = { documentId: incidentManual.id, question: 'P1 复盘的时限是什么？' };
    generatedCitations = [1];
    generated = 'P1 事件恢复后三个工作日内完成复盘。';
    const wrongReview = await ask(review);
    assert.equal(wrongReview.at(-1).data.fallback, 'quantityMismatch');
    assert.match(wrongReview.find(event => event.name === 'replace').data.text, /两个工作日内完成复盘/);
    generated = 'P1 事件恢复后 2 个工作日内完成复盘。';
    const rightReview = await ask(review);
    assert.equal(rightReview.at(-1).data.outcome, 'answered');
    assert.deepEqual(rightReview.at(-1).data.cited, [1]);
    assert.equal(chats, 8);
    console.log('Chinese deadlines and percentage phrases are checked against equivalent Arabic values and the cited source.');

    const release = documents.find(document => document.title === '版本发布规范.md');
    assert.ok(release);
    const publication = { documentId: release.id, question: '什么时候可以常规发布？' };
    generated = '每周二、周五 14:00 到 16:00 可以常规发布。';
    const wrongWindow = await ask(publication);
    assert.equal(wrongWindow.at(-1).data.fallback, 'quantityMismatch');
    assert.match(wrongWindow.find(event => event.name === 'replace').data.text, /每周二、周四 14:00–16:00/);
    generated = '每星期二和星期四的 14:00 至 16:00 可以常规发布。';
    const rightWindow = await ask(publication);
    assert.equal(rightWindow.at(-1).data.outcome, 'answered');
    const citedWindow = rightWindow.find(event => event.name === 'replace').data;
    assert.deepEqual(citedWindow.citationSpans.map(span => citedWindow.text.slice(span.start, span.end)), ['[1]']);
    assert.equal(chats, 10);
    console.log('The cited clock window rejects a nearby freeze day and accepts equivalent weekday notation.');

    const handoff = documents.find(document => document.title === '值班交接清单.md');
    assert.ok(handoff);
    const handoffQuestion = { documentId: handoff.id, question: '值班交接是几点？' };
    generated = '每天 17:30 进行值班交接。';
    const dailyHandoff = await ask(handoffQuestion);
    assert.equal(dailyHandoff.at(-1).data.fallback, 'quantityMismatch');
    assert.match(dailyHandoff.find(event => event.name === 'replace').data.text, /工作日 17:30/);
    generated = '每个工作日北京时间 17:30 进行交接。';
    assert.equal((await ask(handoffQuestion)).at(-1).data.outcome, 'answered');
    assert.equal(chats, 12);

    const originalPhrase = '单独执行已审核的数据恢复方案';
    const semanticMiss = await ask({ question: originalPhrase, mode: 'search' });
    assert.equal(semanticMiss.at(-1).data.fallback, 'semanticMissLiteral');
    const [originalMatch] = semanticMiss.find(event => event.name === 'sources').data;
    assert.equal(originalMatch.documentId, rollback.id);
    assert.equal(originalMatch.excerpt.slice(originalMatch.match.start, originalMatch.match.end), originalPhrase);

    online = false;
    const literal = await ask({ question: '执行健康检查', mode: 'search' });
    assert.equal(literal.at(-1).data.fallback, 'embeddingUnavailableLiteral');
    const [literalSource] = literal.find(event => event.name === 'sources').data;
    assert.equal(literalSource.documentId, rollback.id);
    assert.equal(literalSource.excerpt.slice(literalSource.match.start, literalSource.match.end), '执行健康检查');
    await ask({ question: '执行健康检查' }, 'failure');
    const fullWidth = await ask({ question: 'Ｐ１', mode: 'search', documentId: incidentManual.id });
    assert.equal(fullWidth.at(-1).data.outcome, 'matched');
    const fullWidthMatches = fullWidth.find(event => event.name === 'sources').data;
    assert.ok(fullWidthMatches.length > 0 && fullWidthMatches.every(source => source.match
        && source.excerpt.slice(source.match.start, source.match.end) === 'P1'));
    const exact = await ask({ question: '2%', mode: 'exact' });
    assert.equal(exact.at(-1).data.outcome, 'matched');
    assert.ok(exact.find(event => event.name === 'sources').data.some(source => source.page === 0 && source.match));
    const spaced = await ask({ question: '连续\t5　分钟超过  2%', mode: 'exact' });
    assert.equal(spaced.at(-1).data.outcome, 'matched');
    const spacedSources = spaced.find(event => event.name === 'sources').data;
    assert.ok(spacedSources.some(source => source.excerpt.slice(source.match.start, source.match.end) === '连续 5 分钟超过 2%'));
    const page = await http(documentsPath + '/' + rollback.id + '/content?part=1');
    assert.equal(page.status, 200);
    assert.ok((await page.json()).passages.some(passage => passage.text.includes('连续 5 分钟超过 2%')));
    const outline = await http(documentsPath + '/' + rollback.id + '/outline');
    assert.equal(outline.status, 200);
    assert.deepEqual((await outline.json()).map(entry => entry.section), ['应用回滚条件', '回滚后的验证']);
    const within = await http(documentsPath + '/' + rollback.id + '/find', {
        method: 'POST', headers: { ...headers, Accept: 'application/json' }, body: JSON.stringify({ phrase: '回滚后的验证' })
    });
    assert.equal(within.status, 200);
    assert.deepEqual(await within.json(), [{ part: 2, page: 0, section: '回滚后的验证', sectionMatch: { start: 0, end: 6 } }]);
    const withinAgain = await http(documentsPath + '/' + rollback.id + '/find', {
        method: 'POST', headers: { ...headers, Accept: 'application/json' }, body: JSON.stringify({ phrase: '回滚后的验证' })
    });
    assert.equal(withinAgain.status, 200);
    assert.deepEqual(await withinAgain.json(), [{ part: 2, page: 0, section: '回滚后的验证', sectionMatch: { start: 0, end: 6 } }]);
    for (const mode of ['exact', 'search', 'answer']) {
        const stale = await ask({ question: '2%', documentId: undefined, mode,
            documentIds: [rollback.id, '0'.repeat(64)] }, 'failure');
        assert.deepEqual(stale.map(event => event.name), ['status', 'failure']);
        assert.equal(stale[1].data.status, 409);
        assert.equal(stale[1].data.code, 'documentScopeChanged');
    }
    assert.equal(chats, 12);
    console.log('Literal fallback, exact search, heading lookup, outline and passage reads work after losing the model again.');

    await delay(2200);
    const beforeBurst = catalogChecks;
    await Promise.all(Array.from({ length: 8 }, async () => {
        const response = await http('/healthz');
        assert.equal(response.status, 503);
        assert.deepEqual(await response.json(), { status: 'unavailable', indexReady: true, modelsReady: false, demoReady: true });
    }));
    assert.equal(catalogChecks, beforeBurst + 1);
    assert.equal((await http('/readyz')).status, 200);
    console.log('Eight concurrent health requests share a single dependency check during a model outage.');
} catch (error) {
    if (logs.length) console.error(logs.join('\n'));
    throw error;
} finally {
    app?.kill();
    ollama.closeAllConnections();
    ollama.close();
    try {
        compose('down', '--volumes');
    } catch (error) {
        console.error('Could not remove the isolated Compose project ' + project, error.message);
        process.exitCode = 1;
    }
}
