const byId = id => document.getElementById(id);
const ui = {
    question: byId('question'), form: byId('ask-form'), send: byId('ask'), stop: byId('stop'),
    thread: byId('thread'), turns: byId('turns'), sources: byId('sources'), welcome: byId('welcome'),
    list: byId('document-list'), file: byId('file'), count: byId('document-count'),
    upload: byId('upload'), libraryStatus: byId('library-status'), reachability: byId('reachability'),
    filter: byId('document-filter'), uploadErrors: byId('upload-errors'),
    references: byId('reference-panel'), reader: byId('document-reader'),
    readerTitle: byId('reader-title'), readerStatus: byId('reader-status'), readerParts: byId('reader-parts')
};
const state = {
    session: null, scope: null, documentId: null, documents: [], turns: [], active: null,
    sourceTurn: null, reader: null, loading: false, writing: false, listVersion: 0
};

function create(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
}

function announce(message) {
    byId('announcement').textContent = message;
}

function libraryMessage(message, error = false) {
    ui.libraryStatus.textContent = message;
    ui.libraryStatus.dataset.error = String(error);
}

function setReachability(status, label) {
    ui.reachability.dataset.state = status;
    ui.reachability.lastElementChild.textContent = label;
    ui.reachability.setAttribute('aria-label', label);
}

async function checkHealth() {
    try {
        const response = await fetch('/healthz', { cache: 'no-store', signal: AbortSignal.timeout(8500) });
        setReachability(response.ok ? 'up' : 'down', response.ok ? '本地模型就绪' : '服务未就绪');
    } catch {
        setReachability('down', '服务未就绪');
    }
}

function csrfHeaders() {
    if (!state.session?.csrfToken) return {};
    return { [state.session.csrfHeader]: state.session.csrfToken };
}

async function requests(path, options = {}) {
    const response = await fetch(path, { cache: 'no-store', credentials: 'same-origin', ...options });
    if (response.ok) return response;
    const body = await response.json().catch(() => ({}));
    const generic = response.status === 401 || response.status === 403
        ? '登录或操作授权已失效，请刷新页面后重试。' : '操作未完成，请稍后重试。';
    const error = new Error(body.message || generic);
    error.status = response.status;
    throw error;
}

function endpoint(path) {
    return `/api/workspaces/${state.scope}/${path}`;
}

function visibleScope() {
    return state.scope === 'demo' || (state.scope === 'private' && state.session?.privateAccess);
}

function updateComposer() {
    const ready = visibleScope() && state.documents.length > 0 && !state.loading && !state.writing;
    ui.question.disabled = !ready;
    ui.question.placeholder = ready ? '输入你想核对的问题…' : '文档就绪后可开始提问';
    ui.send.disabled = !ready || !ui.question.value.trim() || !!state.active;
    ui.send.hidden = !!state.active;
    ui.stop.hidden = !state.active;
    byId('character-count').textContent = `${ui.question.value.length} / 500`;
    byId('reset-chat').disabled = state.turns.length === 0;
    ui.upload.disabled = state.writing || state.loading || !!state.active;
}

function updateWelcome() {
    const isPrivate = state.scope === 'private';
    const signedIn = state.session?.privateAccess;
    byId('active-scope').textContent = isPrivate ? '私有空间' : state.scope === 'demo' ? '公开演示' : '知识库问答';
    byId('active-document').textContent = state.documents.find(doc => doc.id === state.documentId)?.title ?? '全部文档';
    byId('context-label').textContent = isPrivate ? '仅当前账号可访问' : '发布与应急运维';
    byId('welcome-title').textContent = isPrivate && !signedIn ? '进入私有知识空间' : '从资料中找到答案';
    if (!state.session) {
        byId('welcome-description').textContent = '暂时无法连接知识库。请刷新页面重试。';
    } else if (!isPrivate) {
        byId('welcome-description').textContent = '查询版本发布、生产值班和故障处理流程。回答会附上引用，右侧可以核对文档原文。';
    } else if (signedIn && state.documents.length > 0) {
        byId('welcome-description').textContent = '选择一份文档或检索整个空间。提问后可点开引用，核对对应页码或文档小节。';
    } else if (signedIn) {
        byId('welcome-description').textContent = '从左侧上传第一份 Markdown、TXT 或含文本层的 PDF。索引完成后即可提问。';
    } else {
        byId('welcome-description').textContent = state.session.githubLogin
            ? '请用已获授权的 GitHub 账号登录，然后上传文档并提问。' : '此部署尚未配置 GitHub 登录。';
    }
    byId('welcome-login').hidden = !isPrivate || signedIn || !state.session?.githubLogin;
    byId('suggestions').hidden = state.scope !== 'demo' || state.documents.length === 0 || !!state.documentId;
    ui.welcome.hidden = state.turns.length > 0;
    ui.turns.hidden = state.turns.length === 0;
}

function renderLibrary() {
    byId('demo-tab').hidden = !state.session?.demoEnabled;
    byId('demo-tab').setAttribute('aria-pressed', String(state.scope === 'demo'));
    byId('private-tab').setAttribute('aria-pressed', String(state.scope === 'private'));
    ui.upload.hidden = state.scope !== 'private' || !state.session?.privateAccess;
    ui.count.textContent = visibleScope() && !state.loading ? String(state.documents.length) : '';
    const hint = byId('library-hint');
    hint.textContent = state.loading ? '正在读取文档列表。'
        : !visibleScope() ? '登录后可访问私有文档。'
        : state.scope === 'demo' ? '示例资料为虚构的团队手册。'
        : '可批量上传 Markdown、TXT 和 PDF，单份最多 6 MB。';
    ui.filter.hidden = state.documents.length < 2;
    renderDocuments();
    updateWelcome();
    updateComposer();
}

function renderDocuments() {
    const query = ui.filter.hidden ? '' : ui.filter.value.trim().toLocaleLowerCase();
    const filtered = state.documents.filter(doc => doc.title.toLocaleLowerCase().includes(query));
    ui.list.replaceChildren();
    if (state.documents.length) ui.list.append(documentRow(null, '检索全部文档'));
    for (const doc of filtered) ui.list.append(documentRow(doc, doc.title));
    byId('document-empty').hidden = !query || filtered.length > 0;
}

function documentRow(doc, label) {
    const id = doc?.id ?? null;
    const selected = id === state.documentId;
    const row = create('li', selected ? 'document-item active' : 'document-item');
    const button = create('button', 'document-select');
    button.type = 'button';
    button.title = doc ? `${doc.title}（${doc.chunks} 段）` : label;
    button.setAttribute('aria-pressed', String(selected));
    const icon = create('span', 'file-icon');
    icon.setAttribute('aria-hidden', 'true');
    button.append(icon, create('span', 'file-name', label));
    button.addEventListener('click', () => {
        state.documentId = id;
        renderLibrary();
        ui.list.querySelector('[aria-pressed="true"]')?.focus();
    });
    row.append(button);
    if (doc) {
        const preview = create('button', 'document-preview', '≡');
        preview.type = 'button';
        preview.setAttribute('aria-label', `查看文档 ${doc.title}`);
        preview.title = '查看文档';
        preview.addEventListener('click', () => void openReader(doc.id, doc.title, null, preview));
        row.append(preview);
    }
    if (doc && state.scope === 'private') {
        const remove = create('button', 'document-delete', '×');
        remove.type = 'button';
        remove.setAttribute('aria-label', `删除 ${doc.title}`);
        remove.addEventListener('click', () => confirmDelete(doc));
        row.append(remove);
    }
    return row;
}

async function loadDocuments() {
    const version = ++state.listVersion;
    if (!visibleScope()) {
        state.loading = false;
        renderLibrary();
        return;
    }
    state.loading = true;
    renderLibrary();
    try {
        const documents = await (await requests(endpoint('documents'))).json();
        if (version !== state.listVersion) return;
        state.documents = documents;
        if (!documents.some(doc => doc.id === state.documentId)) state.documentId = null;
    } catch (error) {
        if (version === state.listVersion) libraryMessage(error.message, true);
    } finally {
        if (version === state.listVersion) {
            state.loading = false;
            renderLibrary();
        }
    }
}

function clearTurns() {
    const active = state.active;
    state.active = null;
    active?.controller.abort();
    state.turns = [];
    ui.turns.replaceChildren();
    setEvidence(null);
    updateWelcome();
    updateComposer();
}

function selectWorkspace(scope) {
    if (state.scope === scope || state.writing) return;
    state.scope = scope;
    state.documentId = null;
    state.documents = [];
    ui.question.value = '';
    ui.filter.value = '';
    ui.uploadErrors.replaceChildren();
    clearTurns();
    libraryMessage('');
    loadDocuments();
}

async function start() {
    void checkHealth();
    try {
        state.session = await (await requests('/api/session')).json();
        const params = new URLSearchParams(window.location.search);
        const { demoEnabled, githubLogin, privateAccess, username, model } = state.session;
        byId('login').hidden = !githubLogin || privateAccess;
        byId('logout').hidden = !privateAccess;
        byId('username').hidden = !username;
        byId('username').textContent = username ?? '';
        byId('model').textContent = model;
        selectWorkspace(!demoEnabled || (params.get('workspace') === 'private' && privateAccess) ? 'private' : 'demo');
        if (params.get('auth') === 'failed') {
            libraryMessage('GitHub 登录未完成，或该账号尚未获得访问权限。', true);
            announce(ui.libraryStatus.textContent);
        }
        if (params.has('auth') || params.has('workspace')) history.replaceState(null, '', '/');
    } catch (error) {
        libraryMessage(error.message, true);
        renderLibrary();
    }
}

function appendTurn(question) {
    const row = create('article', 'turn');
    const header = create('div', 'answer-header');
    const status = create('span', 'answer-status', '检索中');
    const mark = create('span', 'answer-mark', '知');
    mark.setAttribute('aria-hidden', 'true');
    header.append(mark, create('strong', null, '知识库回答'), status);
    const content = create('div', 'answer-content');
    const actions = create('div', 'turn-actions');
    const evidenceButton = create('button', 'button outline', '查看本轮依据');
    evidenceButton.type = 'button';
    evidenceButton.hidden = true;
    const exportButton = create('button', 'button outline', '导出本轮');
    exportButton.type = 'button';
    exportButton.hidden = true;
    actions.append(evidenceButton, exportButton);
    row.append(create('div', 'user-message', question), header, content, actions);
    ui.turns.append(row);
    const turn = { row, question, status, content, evidenceButton, exportButton, text: '', sources: [], cited: [], final: false };
    evidenceButton.addEventListener('click', () => setEvidence(turn, turn.cited[0] ?? 1, true));
    exportButton.addEventListener('click', () => exportTurn(turn));
    state.turns.push(turn);
    updateWelcome();
    row.scrollIntoView({ block: 'start' });
    return turn;
}

function showAnswer(turn) {
    if (!turn.final || !turn.cited.length) {
        turn.content.textContent = turn.text;
        return;
    }
    const nodes = [];
    let offset = 0;
    for (const match of turn.text.matchAll(/\[([1-4])\]/g)) {
        const number = Number(match[1]);
        if (!turn.cited.includes(number)) continue;
        nodes.push(document.createTextNode(turn.text.slice(offset, match.index)));
        offset = match.index + match[0].length;
        const cite = create('button', 'cite', String(number));
        cite.type = 'button';
        cite.setAttribute('aria-label', `查看引用 ${number}`);
        cite.addEventListener('click', () => setEvidence(turn, number, true));
        nodes.push(cite);
    }
    nodes.push(document.createTextNode(turn.text.slice(offset)));
    turn.content.replaceChildren(...nodes);
}

function setEvidence(turn, requestedNumber, focus = false) {
    if (!turn || focus) closeReader();
    const previous = state.sourceTurn === turn
        ? new Set([...ui.sources.querySelectorAll('details[open]')].map(detail => Number(detail.dataset.source))) : new Set();
    state.sourceTurn = turn;
    ui.sources.replaceChildren();
    const count = byId('result-count');
    const tip = byId('evidence-tip');
    const sources = turn?.sources ?? [];
    count.hidden = sources.length === 0;
    count.textContent = `${sources.length} 段`;
    byId('evidence-placeholder').hidden = !!turn;
    if (!turn) {
        tip.textContent = '提问后可以在这里查看检索到的片段，并核对回答中的引用。';
    } else if (!sources.length) {
        tip.textContent = turn.final ? '本轮没有可引用的文档片段。' : '正在检索与问题相关的文档片段。';
    } else {
        tip.textContent = '点击片段标题查看原文。编号与回答中的引用对应。';
    }
    const opened = requestedNumber ?? (previous.size ? null : turn?.cited[0] ?? sources[0]?.number);
    for (const source of sources) {
        const detail = create('details', 'source-card');
        detail.dataset.source = source.number;
        detail.open = opened === source.number || previous.has(source.number);
        const summary = create('summary');
        const description = create('span');
        const place = passageLocation(source);
        description.append(create('strong', 'source-title', source.title), create('span', 'source-place', place));
        summary.append(create('span', 'source-number', String(source.number)), description);
        const locate = create('button', 'button small source-location', '在文档中定位');
        locate.type = 'button';
        locate.addEventListener('click', () => void openReader(source.documentId, source.title, source.part, locate));
        detail.append(summary, create('p', 'source-excerpt', source.excerpt), locate);
        ui.sources.append(detail);
        if (focus && opened === source.number) {
            summary.focus({ preventScroll: true });
            detail.scrollIntoView({ block: 'nearest' });
        }
    }
}

function passageLocation(passage) {
    if (passage.page > 0) return `第 ${passage.page} 页，片段 ${passage.part}`;
    return passage.section || `片段 ${passage.part}`;
}

function closeReader(restoreFocus = false) {
    const reader = state.reader;
    if (!reader) return;
    reader.controller.abort();
    state.reader = null;
    ui.reader.hidden = true;
    ui.readerParts.replaceChildren();
    ui.references.hidden = false;
    if (restoreFocus) {
        const target = reader.origin.isConnected ? reader.origin : byId('evidence-title');
        target.focus();
    }
}

async function openReader(id, title, part, origin) {
    closeReader();
    const reader = { controller: new AbortController(), origin };
    state.reader = reader;
    ui.references.hidden = true;
    ui.reader.hidden = false;
    ui.readerTitle.textContent = title;
    ui.readerStatus.textContent = '正在读取文档片段…';
    ui.readerParts.replaceChildren();
    byId('evidence').scrollTop = 0;
    ui.readerTitle.focus({ preventScroll: true });
    ui.reader.scrollIntoView({ block: 'nearest' });
    try {
        const response = await requests(endpoint(`documents/${id}/content`), { signal: reader.controller.signal });
        const { document: loaded, passages } = await response.json();
        if (state.reader !== reader) return;
        ui.readerTitle.textContent = loaded.title;
        ui.readerStatus.textContent = `共 ${passages.length} 个索引片段`;
        let target;
        for (const passage of passages) {
            const card = create('details', 'source-card reader-passage');
            const summary = create('summary');
            summary.append(
                create('span', 'source-number', String(passage.part)),
                create('strong', 'source-title', passageLocation(passage))
            );
            if (passage.part === part) {
                card.dataset.current = '';
                target = summary;
            }
            card.open = passage.part === (part ?? passages[0].part);
            card.append(summary, create('p', 'source-excerpt', passage.text));
            ui.readerParts.append(card);
        }
        if (target) {
            target.focus({ preventScroll: true });
            target.scrollIntoView({ block: 'nearest' });
        }
    } catch (error) {
        if (state.reader === reader) ui.readerStatus.textContent = error.message;
    }
}

function exportTurn(turn) {
    const references = turn.sources.filter(source => turn.cited.includes(source.number))
        .map(source => `[${source.number}] ${source.title}（${passageLocation(source)}）\n${source.excerpt}`);
    const text = ['问题', turn.question, '', '回答', turn.text, '', '引用', ...references].join('\n');
    const url = URL.createObjectURL(new Blob([text], { type: 'text/plain;charset=utf-8' }));
    const link = create('a');
    link.href = url;
    link.download = '知库问答.txt';
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
}

async function readEvents(stream, receive) {
    if (!stream) throw new Error('未收到回答流。');
    const reader = stream.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    try {
        for (;;) {
            const { done, value } = await reader.read();
            buffer += done ? decoder.decode() : decoder.decode(value, { stream: true });
            let separator;
            while ((separator = /\r?\n\r?\n/.exec(buffer))) {
                const frame = buffer.slice(0, separator.index);
                buffer = buffer.slice(separator.index + separator[0].length);
                const lines = frame.split(/\r?\n/);
                const event = lines.find(line => line.startsWith('event:'))?.slice(6).trim();
                const data = lines.filter(line => line.startsWith('data:')).map(line => line.slice(5).replace(/^ /, '')).join('\n');
                if (event && data) receive(event, JSON.parse(data));
            }
            if (done) break;
        }
    } finally {
        await reader.cancel().catch(() => {});
        reader.releaseLock();
    }
}

function finishTurn(turn, outcome, label) {
    turn.final = true;
    turn.status.dataset.outcome = outcome;
    turn.status.textContent = label;
    turn.exportButton.hidden = !['answered', 'excerpt'].includes(outcome) || turn.cited.length === 0;
    showAnswer(turn);
    if (state.sourceTurn === turn) setEvidence(turn);
    announce(label);
}

function handleEvent(turn, event, data) {
    switch (event) {
        case 'status':
            turn.status.textContent = data.stage === 'generating' ? '正在生成' : '检索中';
            if (data.stage === 'generating' && !turn.text) turn.content.textContent = '正在整理检索到的资料…';
            break;
        case 'sources':
            turn.sources = data;
            turn.evidenceButton.hidden = data.length === 0;
            setEvidence(turn);
            break;
        case 'token':
            turn.text += data.text;
            showAnswer(turn);
            if (ui.thread.scrollHeight - ui.thread.scrollTop - ui.thread.clientHeight < 130) {
                ui.thread.scrollTop = ui.thread.scrollHeight;
            }
            break;
        case 'replace':
            turn.text = data.text;
            showAnswer(turn);
            break;
        case 'done':
            turn.cited = data.cited;
            finishTurn(turn, data.outcome, {
                answered: '回答完成', excerpt: '原文摘录', insufficient: '资料不足', unverified: '引用校验未通过'
            }[data.outcome]);
            break;
        case 'failure':
            turn.text = data.message;
            finishTurn(turn, 'failure', '问答未完成');
            break;
    }
}

async function ask(question) {
    const text = question.trim();
    if (!text || state.active || ui.question.disabled) return;
    const controller = new AbortController();
    const turn = appendTurn(text);
    const run = { controller, turn };
    state.active = run;
    const body = JSON.stringify({ question: text, documentId: state.documentId });
    ui.question.value = '';
    setEvidence(turn);
    updateComposer();
    try {
        const response = await requests(endpoint('ask'), {
            method: 'POST', body, signal: controller.signal,
            headers: { ...csrfHeaders(), 'Content-Type': 'application/json', Accept: 'text/event-stream' }
        });
        await readEvents(response.body, (event, data) => {
            if (state.active === run) handleEvent(turn, event, data);
        });
        if (!turn.final) throw new Error('回答流提前结束，请重新提问。');
    } catch (error) {
        if (state.active !== run) return;
        turn.text = controller.signal.aborted ? '本轮生成已停止。' : error.message;
        finishTurn(turn, 'failure', controller.signal.aborted ? '已停止生成' : '问答未完成');
    } finally {
        if (state.active === run) {
            state.active = null;
            updateComposer();
        }
    }
}

async function writeDocument(work) {
    if (state.writing || state.scope !== 'private' || !state.session?.privateAccess) return;
    state.writing = true;
    ui.uploadErrors.replaceChildren();
    updateComposer();
    try {
        const result = await work();
        libraryMessage(result.message, result.error);
        await loadDocuments();
    } catch (error) {
        libraryMessage(error.message, true);
    } finally {
        state.writing = false;
        updateComposer();
    }
}

function confirmDelete(doc) {
    if (state.active || state.writing) {
        libraryMessage('请等当前操作结束后再删除文档。', true);
        return;
    }
    const dialog = byId('delete-dialog');
    byId('delete-message').textContent = `将从私有空间删除「${doc.title}」及其全部索引片段。`;
    dialog.returnValue = 'cancel';
    dialog.addEventListener('close', () => {
        if (dialog.returnValue === 'delete') {
            void writeDocument(async () => {
                await requests(endpoint(`documents/${doc.id}`), { method: 'DELETE', headers: csrfHeaders() });
                clearTurns();
                return { message: '文档已从知识库删除。' };
            });
        }
    }, { once: true });
    dialog.showModal();
}

async function uploadFiles(files) {
    await writeDocument(async () => {
        let indexed = 0;
        let skipped = 0;
        let sessionExpired = false;
        for (const [index, file] of files.entries()) {
            libraryMessage(`正在处理第 ${index + 1} / ${files.length} 份文档…`);
            try {
                if (file.size > 6 * 1024 * 1024) throw new Error('单份文档最多 6 MB。');
                const form = new FormData();
                form.append('file', file);
                await requests(endpoint('documents'), { method: 'POST', headers: csrfHeaders(), body: form });
                indexed++;
            } catch (error) {
                ui.uploadErrors.append(create('li', null, `${file.name}（${error.message}）`));
                if (error.status === 401 || error.status === 403) {
                    sessionExpired = true;
                    skipped = files.length - index - 1;
                    break;
                }
            }
        }
        const failures = files.length - indexed - skipped;
        const counts = [`已收录 ${indexed} 份`];
        if (failures) counts.push(`失败 ${failures} 份`);
        if (skipped) counts.push(`未处理 ${skipped} 份`);
        return { message: counts.join('，') + (sessionExpired ? '。请重新登录后继续。' : '。'), error: failures > 0 };
    });
}

byId('demo-tab').addEventListener('click', () => selectWorkspace('demo'));
byId('private-tab').addEventListener('click', () => selectWorkspace('private'));
byId('library-toggle').addEventListener('click', event => {
    const expanded = event.currentTarget.getAttribute('aria-expanded') !== 'true';
    event.currentTarget.setAttribute('aria-expanded', String(expanded));
    event.currentTarget.closest('.library').dataset.expanded = String(expanded);
});
byId('reset-chat').addEventListener('click', () => { clearTurns(); ui.question.focus(); });
byId('reader-back').addEventListener('click', () => closeReader(true));
ui.filter.addEventListener('input', renderDocuments);
byId('logout').addEventListener('click', async () => {
    try {
        await requests('/logout', { method: 'POST', headers: csrfHeaders() });
        location.replace('/');
    } catch (error) {
        libraryMessage(error.message, true);
        announce(error.message);
    }
});
ui.upload.addEventListener('click', () => ui.file.click());
ui.file.addEventListener('change', () => {
    const files = [...ui.file.files];
    ui.file.value = '';
    if (!files.length) return;
    if (files.length > 30) {
        libraryMessage('一次最多选择 30 份文档。', true);
        return;
    }
    void uploadFiles(files);
});
ui.stop.addEventListener('click', () => state.active?.controller.abort());
ui.question.addEventListener('input', updateComposer);
ui.question.addEventListener('keydown', event => {
    if (event.key === 'Enter' && !event.shiftKey && !event.isComposing && event.keyCode !== 229) {
        event.preventDefault();
        if (!ui.send.disabled) ui.form.requestSubmit();
    }
});
ui.form.addEventListener('submit', event => { event.preventDefault(); void ask(ui.question.value); });
byId('suggestions').addEventListener('click', event => {
    const button = event.target.closest('[data-question]');
    if (button) void ask(button.dataset.question);
});

void start();
