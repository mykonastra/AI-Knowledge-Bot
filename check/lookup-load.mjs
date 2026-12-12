import assert from 'node:assert/strict';
import { performance } from 'node:perf_hooks';

const origin = new URL(process.argv[2] ?? 'http://127.0.0.1:8080');
const batches = Number(process.argv[3] ?? 40);
const width = Number(process.argv[4] ?? 8);
const mode = process.argv[5] ?? 'search';
const cache = process.argv[6] ?? 'warm';
assert.ok(Number.isInteger(batches) && batches >= 1 && batches <= 200);
assert.ok(Number.isInteger(width) && width >= 2 && width <= 16);
assert.ok(['search', 'exact'].includes(mode));
assert.ok(cache === 'warm' || (cache === 'cold' && mode === 'search'), '冷缓存测量使用 search 模式。');

const sessionResponse = await fetch(new URL('/api/session', origin), { signal: AbortSignal.timeout(10_000) });
assert.equal(sessionResponse.status, 200);
const session = await sessionResponse.json();
const cookie = sessionResponse.headers.get('set-cookie')?.split(';')[0];
assert.ok(session.demoEnabled && cookie && session.csrfHeader && session.csrfToken);
const headers = {
    Cookie: cookie, [session.csrfHeader]: session.csrfToken,
    'Content-Type': 'application/json', Accept: 'text/event-stream',
};
const question = mode === 'exact' ? 'p1' : 'P1 故障需要在多久内确认，多久同步一次进展？';

async function lookup(query) {
    const start = performance.now();
    const response = await fetch(new URL('/api/workspaces/demo/ask', origin), {
        method: 'POST', headers, body: JSON.stringify({ question: query, mode }),
        signal: AbortSignal.timeout(120_000),
    });
    assert.equal(response.status, 200);
    assert.match(response.headers.get('content-type'), /^text\/event-stream/);
    assert.match(response.headers.get('cache-control'), /no-store/);
    const body = await response.text();
    assert.doesNotMatch(body, /^event:token/m);
    if (/^event:done\ndata:\{[^\n]*"outcome":"matched"/m.test(body)) {
        assert.match(body, /^event:sources/m);
        return performance.now() - start;
    }
    assert.match(body, /^event:failure\ndata:.*请稍后重试/m);
    assert.doesNotMatch(body, /暂时无法完成/);
    return null;
}

assert.notEqual(await lookup(question), null, '预热请求应返回原文');
const series = Date.now();
const start = performance.now();
const latencies = [];
let busy = 0;
for (let batch = 0; batch < batches; batch++) {
    const query = cache === 'cold' ? question + '（检索批次 ' + series + '－' + (batch + 1) + '）' : question;
    const results = await Promise.all(Array.from({ length: width }, () => lookup(query)));
    for (const latency of results) {
        if (latency === null) busy++;
        else latencies.push(latency);
    }
}
const elapsedMs = Math.round(performance.now() - start);
latencies.sort((a, b) => a - b);
assert.ok(latencies.length > 0);
const percentile = fraction => Math.round(latencies[Math.ceil(latencies.length * fraction) - 1]);
console.log(JSON.stringify({
    mode, cache, batches, width, completed: latencies.length, busy, elapsedMs,
    p50Ms: percentile(0.5), p95Ms: percentile(0.95),
}));
