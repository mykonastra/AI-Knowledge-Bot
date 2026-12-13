import assert from 'node:assert/strict';
import { parseEvents } from './sse.mjs';

const base = new URL(process.argv[2] ?? 'http://localhost:8080');
const titles = {
    release: '版本发布规范.md',
    incident: '生产故障分级.md',
    rollback: '回滚与恢复手册.md',
    handoff: '值班交接清单.md'
};
const cases = [
    {
        id: 'release-window', question: '常规生产发布窗口是什么时候？', documents: ['release'],
        sections: ['常规发布窗口'], facts: [/(?:星期|周)二/, /(?:星期|周)四/, /14[:：]00/, /16[:：]00/]
    },
    {
        id: 'p1-response', question: 'P1 故障需要在多久内确认，多久同步一次进展？', documents: ['incident'],
        sections: ['P1 故障响应'], facts: [/10\s*分钟(?:内|以内)/, /(?:每(?:隔)?|间隔(?:为|是)?)[\s：:]*30\s*分钟/]
    },
    {
        id: 'follow-up', question: '它多久同步一次进展？', documents: ['incident'],
        previousQuestions: ['P1 故障需要在多久内确认？'],
        sections: ['P1 故障响应'], facts: [/(?:每(?:隔)?|间隔(?:为|是)?)[\s：:]*30\s*分钟/]
    },
    {
        id: 'p1-postmortem-deadline', question: 'P1 事件恢复后，多久内完成复盘？', documents: ['incident'],
        sections: ['复盘'], facts: [/(?:两|二|[2２])\s*个?\s*工作日(?:内|以内)/]
    },
    {
        id: 'handoff-time', question: '工作日几点进行值班交接？', documents: ['handoff'],
        sections: ['交接时间与内容'], facts: [/17[:：]30/]
    },
    {
        id: 'multi-document-sources', question: '常规生产发布窗口与应用回滚条件是什么？',
        mode: 'search', documents: ['release', 'rollback'], sections: ['常规发布窗口', '应用回滚条件']
    },
    {
        id: 'exact-percentage', question: '2%', mode: 'exact', documents: ['rollback'],
        sections: ['应用回滚条件'], highlight: '2%'
    },
    {
        id: 'rollback-threshold', question: '发布后核心接口错误率满足什么条件时触发应用回滚？', documents: ['rollback'],
        sections: ['应用回滚条件'], facts: [/(?:连续|持续)\s*[5５]\s*分钟/, /(?:超过|高于|大于|[>＞])\s*[2２]\s*[%％]/]
    },
    {
        id: 'case-insensitive-identifier', question: 'p1', mode: 'search',
        documents: ['release', 'incident'], sections: ['P1 故障响应'], highlight: 'P1'
    },
    {
        id: 'unknown-identifier', question: 'P10 故障需要多久确认？', documents: ['incident'], insufficient: true
    },
    {
        id: 'off-topic', question: '土星环的主要化学成分是什么？', insufficient: true
    }
];

function request(path, options = {}) {
    return fetch(new URL(path, base), { signal: AbortSignal.timeout(170_000), ...options });
}

const sessionResponse = await request('/api/session');
assert.equal(sessionResponse.status, 200, '读取演示会话失败');
const session = await sessionResponse.json();
const cookie = sessionResponse.headers.get('set-cookie')?.split(';')[0];
assert.ok(session.demoEnabled && session.csrfHeader && session.csrfToken && cookie?.startsWith('KB_SESSION='),
    '请启用公开演示后运行');
const headers = {
    Cookie: cookie, [session.csrfHeader]: session.csrfToken, 'Content-Type': 'application/json', Accept: 'text/event-stream'
};
const listResponse = await request('/api/workspaces/demo/documents');
assert.equal(listResponse.status, 200, '读取演示文档失败');
const library = await listResponse.json();
const ids = Object.fromEntries(Object.entries(titles).map(([key, title]) => {
    const document = library.find(item => item.title === title);
    assert.ok(document, '缺少演示文档 ' + title);
    return [key, document.id];
}));

async function evaluate(scenario) {
    const mode = scenario.mode ?? 'answer';
    const documentIds = scenario.documents?.map(key => ids[key]);
    const allowed = new Set(documentIds ?? Object.values(ids));
    const start = performance.now();
    let outcome = 'failed';
    try {
        const response = await request('/api/workspaces/demo/ask', {
            method: 'POST', headers,
            body: JSON.stringify({
                question: scenario.question, documentIds, mode, previousQuestions: scenario.previousQuestions, streamDraft: false
            })
        });
        assert.equal(response.status, 200, '问答接口 HTTP 状态异常');
        const events = parseEvents(await response.text());
        assert.ok(!events.some(event => event.name === 'failure' || event.name === 'token'), '收到失败或草稿事件');
        const sources = events.find(event => event.name === 'sources')?.data ?? [];
        const done = events.at(-1);
        assert.equal(done?.name, 'done', '缺少结束事件');
        outcome = done.data.outcome;
        assert.ok(sources.every(source => allowed.has(source.documentId)), '依据来自指定范围之外');
        if (scenario.insufficient) {
            assert.equal(outcome, 'insufficient', '资料不足的题目没有触发拒答');
            assert.ok(!events.some(event => event.name === 'status' && event.data.stage === 'generating'), '无关问题调用了生成模型');
        } else if (mode === 'answer') {
            assert.ok(['answered', 'excerpt'].includes(outcome), '没有收到带引用的回答或摘录');
            const cited = sources.filter(source => done.data.cited.includes(source.number));
            assert.ok(cited.length > 0 && done.data.cited.length === cited.length, '返回的引用编号无效');
            for (const section of scenario.sections) {
                assert.ok(cited.some(source => source.section === section), '未引用预期小节 ' + section);
            }
            const text = events.findLast(event => event.name === 'replace')?.data.text ?? '';
            for (const fact of scenario.facts) assert.ok(fact.test(text), '回答缺少事实 ' + fact.source);
        } else {
            assert.equal(outcome, 'matched', '检索没有找到预期原文');
            for (const section of scenario.sections) {
                assert.ok(sources.some(source => source.section === section), '未检索到预期小节 ' + section);
            }
            if (scenario.highlight) {
                assert.ok(sources.some(source => source.match
                    && source.excerpt.slice(source.match.start, source.match.end) === scenario.highlight), '高亮位置不符');
            }
        }
        return { id: scenario.id, passed: true, outcome, elapsedMs: Math.round(performance.now() - start) };
    } catch (error) {
        return { id: scenario.id, passed: false, outcome, elapsedMs: Math.round(performance.now() - start),
            error: error.message };
    }
}

const results = [];
for (const scenario of cases) results.push(await evaluate(scenario));
const passed = results.filter(result => result.passed).length;
console.log(JSON.stringify({ passed, total: results.length, results }, null, 2));
if (passed !== results.length) process.exitCode = 1;
