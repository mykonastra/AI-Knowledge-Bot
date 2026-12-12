import assert from 'node:assert/strict';
import { performance } from 'node:perf_hooks';

const origin = new URL(process.argv[2] ?? 'http://127.0.0.1:8080');
const scenario = [
    ['故障响应', 'P1 故障需要在多久内确认，多久同步一次进展？'],
    ['发布窗口', '常规生产发布窗口是什么时候？'],
    ['重复故障问题', 'P1 故障需要在多久内确认，多久同步一次进展？'],
];
const rounds = Number(process.argv[3] ?? '1');
assert.ok(Number.isInteger(rounds) && rounds >= 1 && rounds <= 8, '轮数须为 1–8。');
const mode = process.argv[4] ?? 'answer';
assert.ok(['answer', 'verified', 'search'].includes(mode), '模式须为 answer、verified 或 search。');

const sessionResponse = await fetch(new URL('/api/session', origin));
assert.equal(sessionResponse.status, 200);
const session = await sessionResponse.json();
assert.equal(session.demoEnabled, true, '性能测量使用演示空间。');
const cookie = sessionResponse.headers.get('set-cookie')?.split(';')[0];
assert.ok(cookie && session.csrfHeader && session.csrfToken);

async function measure(question) {
    const start = performance.now();
    const response = await fetch(new URL('/api/workspaces/demo/ask', origin), {
        method: 'POST',
        headers: {
            Cookie: cookie,
            [session.csrfHeader]: session.csrfToken,
            'Content-Type': 'application/json',
            Accept: 'text/event-stream',
        },
        body: JSON.stringify(mode === 'search' ? { question, mode } : { question, streamDraft: mode !== 'verified' }),
        signal: AbortSignal.timeout(175_000),
    });
    assert.equal(response.status, 200);
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    const time = () => Math.round(performance.now() - start);
    let buffer = '';
    let sourcesMs = null;
    let firstTokenMs = null;
    let doneMs = null;
    let outcome = null;
    let responseBytes = 0;
    let tokenEvents = 0;
    try {
        while (true) {
            const chunk = await reader.read();
            if (chunk.done) break;
            responseBytes += chunk.value.byteLength;
            buffer += decoder.decode(chunk.value, { stream: true });
            let boundary;
            while ((boundary = /\r?\n\r?\n/.exec(buffer))) {
                const event = buffer.slice(0, boundary.index);
                buffer = buffer.slice(boundary.index + boundary[0].length);
                if (event.startsWith('event:sources')) sourcesMs ??= time();
                if (event.startsWith('event:token')) {
                    firstTokenMs ??= time();
                    tokenEvents++;
                }
                if (event.startsWith('event:done')) {
                    doneMs = time();
                    outcome = JSON.parse(event.split('\n').find(line => line.startsWith('data:')).slice(5)).outcome;
                }
                if (event.startsWith('event:failure')) throw new Error(event);
            }
        }
    } finally {
        await reader.cancel().catch(() => {});
    }
    assert.ok(doneMs !== null, '没有收到答复结束事件。');
    if (mode === 'search') {
        assert.equal(outcome, 'matched');
    }
    if (mode !== 'answer') {
        assert.equal(firstTokenMs, null);
    }
    return { sourcesMs, firstTokenMs, doneMs, outcome, responseBytes, tokenEvents };
}

for (let round = 1; round <= rounds; round++) {
    for (const [name, question] of scenario) {
        const sample = { round, mode, name, ...await measure(question) };
        console.log(JSON.stringify(sample));
    }
}
