import assert from 'node:assert/strict';
import { parseEvents } from './sse.mjs';

const base = new URL(process.argv[2] ?? 'http://localhost:8080');
const request = (path, options) => fetch(new URL(path, base), {
    signal: AbortSignal.timeout(175_000),
    ...options
});

const readiness = await request('/readyz');
assert.equal(readiness.status, 200);
assert.equal((await readiness.json()).indexReady, true);
const health = await request('/healthz');
assert.equal(health.status, 200);
assert.deepEqual(await health.json(), { status: 'up', indexReady: true, modelsReady: true, demoReady: true });
const sessionResponse = await request('/api/session');
assert.equal(sessionResponse.status, 200);
const session = await sessionResponse.json();
assert.equal(session.demoEnabled, true, '此验收脚本需要公开演示。');
assert.ok(session.csrfToken && session.csrfHeader, '缺少会话 CSRF 信息。');
const cookie = sessionResponse.headers.get('set-cookie')?.split(';')[0];
assert.ok(cookie?.startsWith('KB_SESSION='));
assert.equal((await request('/api/workspaces/private/documents')).status, 401);

const list = await request('/api/workspaces/demo/documents');
assert.equal(list.status, 200);
const listTag = list.headers.get('etag');
assert.ok(listTag);
const unchangedList = await request('/api/workspaces/demo/documents', { headers: { 'If-None-Match': listTag } });
assert.equal(unchangedList.status, 304);
assert.equal(await unchangedList.text(), '');
assert.match(unchangedList.headers.get('cache-control'), /no-store/);
const documents = await list.json();
assert.equal(documents.length, 4);
const release = documents.find(doc => doc.title === '版本发布规范.md');
const rollback = documents.find(doc => doc.title === '回滚与恢复手册.md');
const incidents = documents.find(doc => doc.title === '生产故障分级.md');
assert.ok(release && rollback && incidents);
const reader = await request(`/api/workspaces/demo/documents/${release.id}/content`);
assert.equal(reader.status, 200);
assert.match(reader.headers.get('cache-control'), /no-store/);
const { document, passages } = await reader.json();
assert.equal(document.id, release.id);
assert.deepEqual(passages.map(passage => passage.part), Array.from({ length: release.chunks }, (_, index) => index + 1));
assert.ok(passages.some(passage => passage.section === '常规发布窗口' && passage.text.includes('14:00')));
assert.equal((await request(`/api/workspaces/private/documents/${release.id}/content`)).status, 401);
const anchoredReader = await request(`/api/workspaces/demo/documents/${release.id}/content?part=2`);
assert.equal(anchoredReader.status, 200);
assert.deepEqual((await anchoredReader.json()).passages, passages);
assert.equal((await request(`/api/workspaces/demo/documents/${release.id}/content?part=0`)).status, 400);
assert.equal((await request(`/api/workspaces/demo/documents/${release.id}/content?part=180`)).status, 404);

function ask(question, selection = {}, includeCsrf = true) {
    const headers = { Cookie: cookie, 'Content-Type': 'application/json', Accept: 'text/event-stream' };
    if (includeCsrf) headers[session.csrfHeader] = session.csrfToken;
    return request('/api/workspaces/demo/ask', { method: 'POST', headers, body: JSON.stringify({ question, ...selection }) });
}

async function events(response, terminal = 'done') {
    assert.equal(response.status, 200);
    assert.match(response.headers.get('content-type'), /^text\/event-stream/);
    assert.equal(response.headers.get('x-accel-buffering'), 'no');
    const result = parseEvents(await response.text());
    assert.equal(result[0].name, 'status');
    assert.equal(result.at(-1).name, terminal, JSON.stringify(result.at(-1)));
    return result;
}

assert.equal((await ask('P1 需要多久确认？', {}, false)).status, 403);

const p1 = await events(await ask('P1 故障需要在多久内确认，多久同步一次进展？'));
const p1Tokens = p1.filter(event => event.name === 'token');
const p1Text = p1.findLast(event => event.name === 'replace')?.data.text ?? p1Tokens.map(event => event.data.text).join('');
assert.ok(p1Tokens.length > 1, '应收到多个 token 事件。');
assert.match(p1Text, /10\s*分钟/);
assert.match(p1Text, /(?:每(?:隔)?|间隔(?:为|是)?)[\s：:]*30\s*分钟/);
assert.ok(['answered', 'excerpt'].includes(p1.at(-1).data.outcome), JSON.stringify(p1.at(-1).data));
assert.ok(p1.at(-1).data.cited.some(number =>
    p1.find(event => event.name === 'sources').data.some(source => source.number === number
        && source.title === '生产故障分级.md' && source.section === 'P1 故障响应')));
console.log(`通用检索与引用通过（${p1Tokens.length} 个 token 事件）`);

const priorQuestion = 'P1 故障需要在多久内确认？';
const followup = await events(await ask('它多久同步一次进展？', {
    previousQuestions: [priorQuestion], streamDraft: false,
}));
assert.ok(['answered', 'excerpt'].includes(followup.at(-1).data.outcome), JSON.stringify(followup.at(-1)));
assert.equal(followup.filter(event => event.name === 'token').length, 0);
assert.match(followup.findLast(event => event.name === 'replace').data.text, /(?:每(?:隔)?|间隔(?:为|是)?)[\s：:]*30\s*分钟/);
assert.ok(followup.find(event => event.name === 'sources').data.some(source => source.section === 'P1 故障响应'));

const followupOutsideSelection = await events(await ask('它多久同步一次进展？', {
    previousQuestions: [priorQuestion], streamDraft: false, documentId: release.id,
}));
assert.equal(followupOutsideSelection.at(-1).data.outcome, 'insufficient');
assert.deepEqual(followupOutsideSelection.find(event => event.name === 'sources').data, []);
console.log('接续前文、校验后输出及追问范围隔离通过');

const scoped = await events(await ask('常规生产发布窗口是什么时候？', { documentId: release.id }));
const scopedSources = scoped.find(event => event.name === 'sources').data;
assert.ok(scopedSources.length > 0 && scopedSources.every(source => source.documentId === release.id));
assert.equal(scoped.at(-1).data.outcome, 'answered');
const releaseText = scoped.findLast(event => event.name === 'replace')?.data.text
    ?? scoped.filter(event => event.name === 'token').map(event => event.data.text).join('');
assert.match(releaseText, /(?:周|星期)二/);
assert.match(releaseText, /(?:周|星期)四/);
assert.match(releaseText, /14[:：]00/);
assert.match(releaseText, /16[:：]00/);
console.log('指定文档检索与发布窗口回答通过');

const searchQuestion = '常规生产发布窗口是什么时候，触发应用回滚的错误率条件是什么？';
const search = await events(await ask(searchQuestion, { documentIds: [release.id, rollback.id], mode: 'search' }));
assert.deepEqual(search.map(event => event.name), ['status', 'sources', 'done']);
assert.equal(search.at(-1).data.outcome, 'matched');
assert.deepEqual(search.at(-1).data.cited, []);
assert.deepEqual(new Set(search[1].data.map(source => source.documentId)), new Set([release.id, rollback.id]));
assert.ok(search[1].data.some(source => source.excerpt.includes('14:00')));
assert.ok(search[1].data.some(source => source.excerpt.includes('2%')));

const missing = 'e'.repeat(64);
for (const documentIds of [[missing], [release.id, missing]]) {
    const absent = await events(await ask(searchQuestion, { documentIds, mode: 'search' }), 'failure');
    assert.deepEqual(absent.map(event => event.name), ['status', 'failure']);
    assert.equal(absent[1].data.status, 409);
    assert.equal(absent[1].data.code, 'documentScopeChanged');
}
assert.equal((await ask(searchQuestion, { documentId: release.id, documentIds: [rollback.id] })).status, 400);

const compound = await events(await ask('P1 故障响应时限和复盘要求分别是什么？', { mode: 'search' }));
const compoundSections = compound[1].data.map(source => source.section);
assert.ok(compoundSections.includes('P1 故障响应') && compoundSections.includes('复盘'), JSON.stringify(compoundSections));
assert.ok(!compoundSections.some(heading => heading.includes('P2')));
const partial = await events(await ask('P1 和 P42 故障分别需要多久确认？', { documentId: incidents.id, mode: 'search' }));
assert.equal(partial.at(-1).data.outcome, 'matched');
assert.deepEqual(partial.at(-1).data.missingCodes, ['p42']);
assert.ok(partial.find(event => event.name === 'sources').data.some(source => source.section === 'P1 故障响应'));
console.log('多文档原文检索、范围切换、P1 复盘及编号覆盖反馈通过');

for (const mode of ['exact', 'search']) {
    const literal = await events(await ask('p1', { documentIds: [release.id, incidents.id], mode }));
    assert.deepEqual(literal.map(event => event.name), ['status', 'sources', 'done']);
    assert.equal(literal.at(-1).data.outcome, 'matched');
    assert.ok(literal[1].data.length > 0 && literal[1].data.every(source =>
        source.documentId === incidents.id && source.excerpt.slice(source.match.start, source.match.end) === 'P1'));
}
const percentage = await events(await ask('2%', { documentId: rollback.id, mode: 'exact' }));
assert.ok(percentage[1].data.some(source => source.excerpt.slice(source.match.start, source.match.end) === '2%'));
const absentLiteral = await events(await ask('.*', { mode: 'exact' }));
assert.equal(absentLiteral.at(-1).data.outcome, 'insufficient');
assert.deepEqual(absentLiteral[1].data, []);

for (const code of ['P4', 'P10']) {
    const missingCode = await events(await ask(code + ' 故障需要多久确认？'));
    assert.deepEqual(missingCode.map(event => event.name), ['status', 'sources', 'replace', 'done']);
    assert.deepEqual(missingCode[1].data, []);
    assert.match(missingCode[2].data.text, new RegExp(code, 'i'));
    assert.equal(missingCode.at(-1).data.outcome, 'insufficient');
}
console.log('编号直查、精确查找、高亮偏移、字面标点及无依据编号拒答通过');

const unrelated = await events(await ask('土星环的主要化学成分是什么？'));
assert.equal(unrelated.at(-1).data.outcome, 'insufficient');
assert.equal(unrelated.filter(event => event.name === 'token').length, 0, '缺少证据时不应调生成模型。');
console.log('无证据拒答、列表条件请求、文档阅读、CSRF 和匿名私有访问检查通过');

for (let batch = 0; batch < 5; batch++) {
    await Promise.all(Array.from({ length: 8 }, async () => {
        const response = await ask(searchQuestion, { documentIds: [release.id, rollback.id], mode: 'search' });
        assert.equal(response.status, 200);
        assert.match(response.headers.get('content-type'), /^text\/event-stream/);
        assert.match(response.headers.get('cache-control'), /no-store/);
        const text = await response.text();
        assert.match(text, /"outcome":"matched"|正在处理请求/);
    }));
}
console.log('同一会话并发请求的 SSE 响应通过');
