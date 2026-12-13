const byId = id => document.getElementById(id);
const ui = {
    question: byId('question'), form: byId('ask-form'), send: byId('ask'), stop: byId('stop'),
    mode: byId('lookup-mode'),
    draftOption: byId('draft-option'), draftPreview: byId('draft-preview'),
    followupContext: byId('followup-context'), followupContextText: byId('followup-context-text'),
    thread: byId('thread'), turns: byId('turns'), sources: byId('sources'), welcome: byId('welcome'),
    exportSession: byId('export-session'),
    list: byId('document-list'), file: byId('file'), count: byId('document-count'),
    upload: byId('upload'), refreshLibrary: byId('library-refresh'), selectionRequired: byId('selection-required'),
    confirmRemaining: byId('confirm-remaining'), selectionMessage: byId('selection-message'),
    reviewDocuments: byId('review-documents'), libraryToggle: byId('library-toggle'),
    uploadDestination: byId('upload-destination'), uploadArchived: byId('upload-archived'),
    uploadReextractChoice: byId('upload-reextract-choice'), uploadReextract: byId('upload-reextract'),
    libraryStatus: byId('library-status'), libraryQuota: byId('library-quota'), reachability: byId('reachability'),
    filter: byId('document-filter'), uploadErrors: byId('upload-errors'),
    uploadActions: byId('upload-actions'), resumeUploads: byId('resume-uploads'), pauseUploads: byId('pause-uploads'),
    archivePanel: byId('document-archive'), archiveList: byId('archive-list'), archiveStatus: byId('archive-status'),
    references: byId('reference-panel'), reader: byId('document-reader'),
    readerTitle: byId('reader-title'), readerStatus: byId('reader-status'), readerParts: byId('reader-parts'),
    readerNav: byId('reader-nav'), readerPrevious: byId('reader-previous'), readerNext: byId('reader-next'),
    readerJump: byId('reader-jump'), readerJumpPart: byId('reader-jump-part'),
    readerJumpButton: byId('reader-jump-button'), readerRetry: byId('reader-retry'), readerReplace: byId('reader-replace'),
    readerTools: byId('reader-tools'), readerFind: byId('reader-find'), readerPhrase: byId('reader-phrase'),
    readerOutline: byId('reader-outline'), readerToolsStatus: byId('reader-tools-status'), readerPositions: byId('reader-positions')
};
const state = {
    session: null, scope: null, documentIds: new Set(), documents: [], turns: [], active: null,
    sourceTurn: null, reader: null, loading: false, writing: false, listVersion: 0, listTag: null,
    selectionRequired: false, selectionNeedsList: false, previousQuestions: [], uploadBatch: null,
    archivedDocuments: [], libraryLimit: null, pendingPassageHash: null
};
const indexingDate = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'medium' });
const pendingPassageKey = 'kb.pending-passage';
const literalFallbackLabels = new Map([
    ['embeddingBusyLiteral', '语义检索繁忙 · 已按原词查找'],
    ['embeddingUnavailableLiteral', '语义检索暂不可用 · 已按原词查找'],
    ['semanticMissLiteral', '语义检索未命中 · 已按原词查找']
]);
let healthTimer;
let healthPending = false;
let lastReadiness = null;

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
    if (document.hidden || healthPending) return;
    healthPending = true;
    let readiness = { indexReady: false, demoReady: false };
    let healthy = false;
    try {
        const response = await fetch('/healthz', { cache: 'no-store', signal: AbortSignal.timeout(8500) });
        readiness = (await response.json()) ?? {};
        healthy = response.ok;
        if (healthy) {
            setReachability('up', '本地模型就绪');
        } else if (readiness.indexReady) {
            setReachability('index', readiness.modelsReady ? '正在收录演示文档' : '索引就绪，模型暂不可用');
        } else {
            setReachability('down', '服务未就绪');
        }
    } catch {
        setReachability('down', '服务未就绪');
    }
    const previous = lastReadiness;
    lastReadiness = readiness;
    healthPending = false;
    if (!document.hidden) healthTimer = window.setTimeout(() => void checkHealth(), healthy ? 30_000 : 8000);
    const scope = state.scope;
    if (previous && readiness.indexReady && visibleScope() && !state.writing
        && (!previous.indexReady || (scope === 'demo' && !previous.demoReady && readiness.demoReady))) {
        void loadDocuments().then(result => {
            if (result && state.scope === scope && !state.writing) libraryMessage('');
        });
    }
}

function csrfHeaders() {
    if (!state.session?.csrfToken) return {};
    return { [state.session.csrfHeader]: state.session.csrfToken };
}

async function requests(path, { allowNotModified = false, ...options } = {}) {
    const privateRequest = path.startsWith('/api/workspaces/private/');
    if (privateRequest && state.session?.accountId) {
        const headers = new Headers(options.headers);
        headers.set('X-KB-Account', state.session.accountId);
        options.headers = headers;
    }
    const response = await fetch(path, { cache: 'no-store', credentials: 'same-origin', ...options });
    if (response.ok || (allowNotModified && response.status === 304)) return response;
    const authorizationFailed = response.status === 401 || response.status === 403;
    if (authorizationFailed && privateRequest && state.scope === 'private' && state.session?.privateAccess) {
        const link = parsePassageLink(location.hash);
        window.location.replace('/?workspace=private&auth=expired' + (link?.scope === 'private' ? location.hash : ''));
    }
    const body = await response.json().catch(() => ({}));
    const generic = authorizationFailed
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

function canWriteDocument() {
    return state.scope === 'private' && state.session?.privateAccess && !state.writing && !state.loading && !state.active;
}

function updateUploadControls() {
    const batch = state.scope === 'private' && state.session?.privateAccess ? state.uploadBatch : null;
    ui.resumeUploads.hidden = !batch || batch.running || !batch.items.some(item => item.file);
    ui.resumeUploads.disabled = !canWriteDocument();
    ui.pauseUploads.hidden = !batch?.running || batch.remaining === 0;
    ui.pauseUploads.disabled = !!batch?.pauseRequested;
    ui.uploadActions.hidden = ui.resumeUploads.hidden && ui.pauseUploads.hidden;
}

function renderUploadErrors() {
    const entries = state.scope === 'private' && state.session?.privateAccess ? state.uploadBatch?.items ?? [] : [];
    ui.uploadErrors.replaceChildren(...entries.filter(item => item.status === 'failed')
        .map(item => create('li', null, `${item.name}（${item.error}）`)));
}

function updateComposer() {
    const ready = visibleScope() && state.documents.length > 0 && !state.loading && !state.writing && !state.selectionRequired;
    const mode = ui.mode.value;
    const searching = mode !== 'answer';
    const hints = {
        answer: '输入你想核对的问题…',
        search: '输入原文线索或故障编号…',
        exact: '输入原文词句或编号，例如 P1…'
    };
    ui.question.disabled = !ready;
    ui.question.placeholder = state.selectionRequired ? '请先重新选择检索范围' : ready ? hints[mode] : '文档就绪后可开始检索';
    ui.send.disabled = !ready || !ui.question.value.trim() || !!state.active;
    ui.send.hidden = !!state.active;
    ui.stop.hidden = !state.active;
    ui.stop.textContent = state.active?.pageRequest ? '停止翻页' : searching ? '停止检索' : '停止生成';
    ui.mode.disabled = !ready || !!state.active;
    ui.draftOption.hidden = searching;
    ui.draftPreview.disabled = !ready || !!state.active || searching;
    byId('send-label').textContent = searching ? '检索' : '发送';
    byId('model').classList.toggle('mode-hidden', searching);
    byId('character-count').textContent = `${ui.question.value.length} / 500`;
    byId('reset-chat').disabled = state.turns.length === 0;
    ui.exportSession.hidden = !state.turns.some(turn => !turn.exportButton.hidden);
    ui.upload.disabled = !canWriteDocument();
    ui.uploadArchived.disabled = ui.upload.disabled;
    ui.uploadReextract.disabled = ui.upload.disabled;
    ui.uploadReextractChoice.hidden = ui.uploadDestination.hidden || !ui.uploadArchived.checked;
    ui.refreshLibrary.disabled = !visibleScope() || state.loading || state.writing || !!state.active;
    ui.selectionRequired.hidden = !state.selectionRequired;
    ui.selectionMessage.textContent = state.selectionNeedsList ? '所选文档范围已变化，请先刷新列表。'
        : state.documentIds.size ? '所选文档范围已变化，请重新确认。' : '所选文档已移出，请重新选择检索范围。';
    ui.confirmRemaining.hidden = !state.documentIds.size || state.selectionNeedsList;
    ui.confirmRemaining.disabled = state.loading || state.writing || !!state.active;
    ui.reviewDocuments.disabled = ui.confirmRemaining.disabled;
    updateUploadControls();
    if (state.reader) updateReplacementControl(state.reader);
}

function setFollowup(previousQuestions) {
    state.previousQuestions = previousQuestions;
    ui.followupContext.hidden = previousQuestions.length === 0;
    ui.followupContextText.textContent = previousQuestions.join(' / ');
    ui.followupContextText.title = previousQuestions.join('\n');
}

function updateWelcome() {
    const isPrivate = state.scope === 'private';
    const signedIn = state.session?.privateAccess;
    byId('active-scope').textContent = isPrivate ? '私有空间' : state.scope === 'demo' ? '公开演示' : '知识库问答';
    const selected = state.documentIds.size;
    const onlyTitle = state.documents.find(doc => state.documentIds.has(doc.id))?.title;
    byId('active-document').textContent = state.selectionRequired ? '待选择检索范围'
        : selected > 1 ? '已选 ' + selected + ' 份文档' : onlyTitle ?? '全部文档';
    byId('context-label').textContent = isPrivate ? '仅当前账号可访问' : '发布与应急运维';
    byId('welcome-title').textContent = isPrivate && !signedIn ? '进入私有知识空间' : '从资料中找到答案';
    if (!state.session) {
        byId('welcome-description').textContent = '暂时无法连接知识库。请刷新页面重试。';
    } else if (!isPrivate) {
        byId('welcome-description').textContent = '查询版本发布、生产值班和故障处理流程。回答会附上引用，右侧可以核对文档原文。';
    } else if (signedIn && state.documents.length > 0) {
        byId('welcome-description').textContent = '可在多份文档中提问或直接检索原文。点开引用可核对对应页码或小节。';
    } else if (signedIn) {
        byId('welcome-description').textContent = '从左侧上传第一份 Markdown、TXT、Word DOCX 或含文本层的 PDF。索引完成后即可提问。';
    } else {
        byId('welcome-description').textContent = state.session.githubLogin
            ? '请用已获授权的 GitHub 账号登录，然后上传文档并提问。' : '此部署尚未配置 GitHub 登录。';
    }
    byId('welcome-login').hidden = !isPrivate || signedIn || !state.session?.githubLogin;
    byId('suggestions').hidden = state.scope !== 'demo' || state.documents.length === 0 || selected > 0 || state.selectionRequired;
    ui.welcome.hidden = state.turns.length > 0;
    ui.turns.hidden = state.turns.length === 0;
}

function renderLibrary(redrawDocuments = true) {
    byId('demo-tab').hidden = !state.session?.demoEnabled;
    byId('demo-tab').setAttribute('aria-pressed', String(state.scope === 'demo'));
    byId('private-tab').setAttribute('aria-pressed', String(state.scope === 'private'));
    ui.upload.hidden = state.scope !== 'private' || !state.session?.privateAccess;
    ui.uploadDestination.hidden = ui.upload.hidden;
    ui.archivePanel.hidden = ui.upload.hidden;
    ui.refreshLibrary.hidden = !visibleScope();
    ui.count.textContent = visibleScope() && !state.loading ? String(state.documents.length) : '';
    const hint = byId('library-hint');
    hint.textContent = state.loading ? '正在读取文档列表。'
        : !visibleScope() ? '登录后可访问私有文档。'
        : state.scope === 'demo' ? '示例资料为虚构的团队手册。'
        : '可批量上传 Markdown、TXT、Word DOCX 和 PDF，单份最多 6 MiB。';
    ui.libraryQuota.hidden = state.scope !== 'private' || state.libraryLimit === null;
    ui.libraryQuota.textContent = ui.libraryQuota.hidden ? ''
        : `已收录 ${state.documents.length + state.archivedDocuments.length} / ${state.libraryLimit} 份（含归档）`;
    ui.filter.hidden = state.documents.length < 2;
    byId('document-scope-hint').hidden = state.documents.length < 2;
    if (redrawDocuments) {
        renderDocuments();
        ui.archiveList.replaceChildren(...state.archivedDocuments.map(doc => documentRow(doc, { archived: true })));
        ui.archiveStatus.textContent = state.archivedDocuments.length ? ''
            : state.libraryLimit === null ? '等待加载文档列表。' : '暂无归档文档。';
    } else updateComposer();
    renderUploadErrors();
}

function renderDocuments() {
    const query = ui.filter.hidden ? '' : ui.filter.value.trim().toLocaleLowerCase();
    const filtered = state.documents.filter(doc => doc.title.toLocaleLowerCase().includes(query));
    ui.list.replaceChildren();
    if (state.documents.length) {
        const all = create('li', 'document-item');
        const reset = create('button', 'document-select document-all', '检索全部文档');
        reset.type = 'button';
        reset.addEventListener('click', () => {
            state.documentIds.clear();
            state.selectionRequired = false;
            state.selectionNeedsList = false;
            renderSelection();
        });
        all.append(reset);
        ui.list.append(all);
    }
    const names = new Map();
    for (const doc of state.documents) names.set(doc.title, (names.get(doc.title) ?? 0) + 1);
    for (const doc of filtered) ui.list.append(documentRow(doc, { distinguishVersion: names.get(doc.title) > 1 }));
    byId('document-empty').hidden = !query || filtered.length > 0;
    renderSelection();
}

function renderSelection() {
    const reset = ui.list.querySelector('.document-all');
    if (reset) {
        const allSelected = state.documentIds.size === 0 && !state.selectionRequired;
        reset.setAttribute('aria-pressed', String(allSelected));
        reset.parentElement.classList.toggle('active', allSelected);
    }
    for (const checkbox of ui.list.querySelectorAll('.document-checkbox')) {
        checkbox.checked = state.documentIds.has(checkbox.value);
        checkbox.closest('.document-item').classList.toggle('active', checkbox.checked);
    }
    updateWelcome();
    updateComposer();
}

function indexedAtLabel(doc, distinguishVersion) {
    const timestamp = new Date(doc.indexedAt);
    const date = Number.isFinite(timestamp.getTime()) ? indexingDate.format(timestamp) : '';
    if (!distinguishVersion) return date;
    return [date, doc.id.slice(0, 8)].filter(Boolean).join(' · ');
}

function documentRow(doc, { archived = false, distinguishVersion = false } = {}) {
    const row = create('li', 'document-item');
    const label = create(archived ? 'span' : 'label', 'document-select');
    if (!archived) {
        const checkbox = create('input', 'document-checkbox');
        checkbox.type = 'checkbox';
        checkbox.value = doc.id;
        checkbox.addEventListener('change', () => {
            if (checkbox.checked) state.documentIds.add(doc.id);
            else state.documentIds.delete(doc.id);
            if (state.documentIds.size && !state.selectionNeedsList) state.selectionRequired = false;
            renderSelection();
        });
        label.append(checkbox);
    }
    const caption = create('span', 'document-caption');
    caption.append(create('span', 'file-name', doc.title));
    if (archived || distinguishVersion) {
        const label = indexedAtLabel(doc, distinguishVersion);
        if (label) caption.append(create('span', 'document-indexed-at', label));
    }
    label.title = `${doc.title}（${doc.chunks} 段）`;
    label.append(caption);
    const preview = create('button', 'document-preview', '≡');
    preview.type = 'button';
    preview.setAttribute('aria-label', `${archived ? '查看归档' : '查看文档'} ${doc.title}`);
    preview.title = '查看文档';
    preview.addEventListener('click', () => void openReader(doc.id, doc.title, null, preview, { archived }));
    row.append(label, preview);
    if (state.scope === 'private') {
        const actionLabel = archived ? '恢复' : '归档';
        const action = create('button', 'document-preview document-lifecycle', actionLabel);
        action.type = 'button';
        action.setAttribute('aria-label', `${actionLabel} ${doc.title}`);
        action.addEventListener('click', () => void changeArchive(doc, !archived));
        const remove = create('button', 'document-delete', '×');
        remove.type = 'button';
        remove.setAttribute('aria-label', `${archived ? '删除归档' : '删除'} ${doc.title}`);
        remove.addEventListener('click', () => confirmDelete(doc));
        row.append(action, remove);
    }
    return row;
}

function applyDocumentList(documents) {
    const ids = new Set(documents.map(doc => doc.id));
    const kept = new Set([...state.documentIds].filter(id => ids.has(id)));
    if (kept.size < state.documentIds.size) state.selectionRequired = true;
    state.documentIds = kept;
    state.documents = documents;
    const reader = state.reader;
    if (reader) {
        const active = ids.has(reader.id);
        const archived = state.archivedDocuments.some(doc => doc.id === reader.id);
        if (active || archived) {
            reader.archived = !active;
            updateReplacementControl(reader);
        } else closeReader();
    }
}

function clearArchive() {
    state.archivedDocuments = [];
    state.libraryLimit = null;
    ui.archivePanel.open = false;
    ui.archiveStatus.textContent = '';
    ui.archiveList.replaceChildren();
}

function applyInventory(active, archived) {
    state.archivedDocuments = archived;
    applyDocumentList(active);
}

function updateInventory(active, archived) {
    state.listTag = null;
    applyInventory(active, archived);
    renderLibrary();
}

async function loadDocuments() {
    const version = ++state.listVersion;
    if (!visibleScope()) {
        state.loading = false;
        renderLibrary();
        return false;
    }
    state.loading = true;
    renderLibrary(false);
    let redraw = false;
    try {
        const isPrivate = state.scope === 'private';
        const tag = state.listTag;
        const response = await requests(endpoint(isPrivate ? 'library' : 'documents'), {
            headers: tag ? { 'If-None-Match': tag } : {}, allowNotModified: Boolean(tag)
        });
        if (response.status === 304) {
            if (version !== state.listVersion) return false;
            state.selectionNeedsList = false;
            return 'unchanged';
        }
        const documents = await response.json();
        if (version !== state.listVersion) return false;
        state.listTag = response.headers.get('ETag');
        if (isPrivate) {
            state.libraryLimit = documents.limit;
            applyInventory(documents.active, documents.archived);
        } else {
            applyDocumentList(documents);
        }
        state.selectionNeedsList = false;
        redraw = true;
        return 'updated';
    } catch (error) {
        if (version === state.listVersion) {
            if (state.scope === 'private' && [401, 403].includes(error.status)) {
                clearArchive();
                applyDocumentList([]);
                state.listTag = null;
                state.selectionRequired = false;
                state.selectionNeedsList = false;
                state.uploadBatch = null;
                clearTurns();
                redraw = true;
            }
            libraryMessage(error.message, true);
        }
        return false;
    } finally {
        if (version === state.listVersion) {
            state.loading = false;
            renderLibrary(redraw);
        }
    }
}

function clearTurns() {
    const active = state.active;
    state.active = null;
    active?.controller.abort();
    for (const turn of state.turns) clearDraftRender(turn);
    state.turns = [];
    setFollowup([]);
    ui.turns.replaceChildren();
    setEvidence(null);
    updateWelcome();
    updateComposer();
}

function selectWorkspace(scope) {
    if (state.scope === scope || state.writing) return;
    state.scope = scope;
    state.listTag = null;
    state.selectionRequired = false;
    state.selectionNeedsList = false;
    state.documentIds.clear();
    state.documents = [];
    clearArchive();
    ui.question.value = '';
    ui.filter.value = '';
    clearTurns();
    const uploadSummary = scope === 'private' ? state.uploadBatch?.summary : null;
    libraryMessage(uploadSummary?.message ?? '', uploadSummary?.error ?? false);
    renderLibrary();
    return loadDocuments();
}

function parsePassageLink(hash) {
    const match = /^#(demo|private)\/([a-f0-9]{64})\/([1-9][0-9]{0,2})$/.exec(hash);
    if (!match || Number(match[3]) > 180) return null;
    return { scope: match[1], id: match[2], part: Number(match[3]), hash: match[0] };
}

function passageLink(scope, id, part) {
    return new URL(`/#${scope}/${id}/${part}`, location.origin).href;
}

function rememberPassageForLogin() {
    try {
        const link = parsePassageLink(location.hash);
        if (link?.scope === 'private' && state.scope === 'private') {
            sessionStorage.setItem(pendingPassageKey, location.hash);
        } else {
            sessionStorage.removeItem(pendingPassageKey);
        }
    } catch {
        // The original link still works when storage is unavailable.
    }
}

function pendingPassage() {
    try {
        const hash = sessionStorage.getItem(pendingPassageKey);
        sessionStorage.removeItem(pendingPassageKey);
        return parsePassageLink(hash);
    } catch {
        return null;
    }
}

async function followPassageLink(link, listing) {
    if (link.scope === 'demo' && !state.session.demoEnabled) {
        libraryMessage('此部署未开启公开演示。', true);
        return;
    }
    if (state.writing && state.scope !== link.scope) {
        state.pendingPassageHash = link.hash;
        return;
    }
    await (listing ?? selectWorkspace(link.scope));
    if (state.scope !== link.scope || !visibleScope() || location.hash !== link.hash) return;
    const reader = state.reader;
    if (reader?.id === link.id && reader.scope === link.scope) {
        reader.fromLink = true;
        await loadReaderPage(reader, link.part, true, null);
        return;
    }
    const archived = state.archivedDocuments.some(doc => doc.id === link.id);
    await openReader(link.id, '文档片段', link.part, byId('evidence-title'), { archived, fromLink: true });
}

function followCurrentPassageLink() {
    if (!state.session) return;
    state.pendingPassageHash = null;
    const link = parsePassageLink(location.hash);
    if (link) void followPassageLink(link);
    else if (state.reader?.fromLink) closeReader();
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
        const auth = params.get('auth');
        const returning = params.has('auth') || params.get('workspace') === 'private';
        const pending = returning ? pendingPassage() : null;
        const link = parsePassageLink(location.hash) ?? pending;
        const selected = !demoEnabled ? 'private' : link?.scope ?? (params.get('workspace') === 'private' ? 'private' : 'demo');
        const listing = selectWorkspace(selected);
        if (auth === 'failed' || auth === 'expired') {
            const message = auth === 'failed' ? 'GitHub 登录未完成，或该账号尚未获得访问权限。'
                : privateAccess ? '登录状态已刷新，请重试上一操作。' : '私有空间的登录已失效，请重新登录。';
            libraryMessage(message, !privateAccess);
            announce(message);
        }
        if (link) {
            history.replaceState(null, '', passageLink(link.scope, link.id, link.part));
            await followPassageLink(link, listing);
        } else if (params.has('auth') || params.has('workspace')) {
            history.replaceState(null, '', '/');
        }
    } catch (error) {
        libraryMessage(error.message, true);
        renderLibrary();
    }
}

function appendTurn(question, mode, previousQuestions, streamDraft) {
    const row = create('article', 'turn');
    const header = create('div', 'answer-header');
    const status = create('span', 'answer-status', '检索中');
    const mark = create('span', 'answer-mark', '知');
    mark.setAttribute('aria-hidden', 'true');
    const title = { answer: '知识库回答', search: '原文检索', exact: '精确查找' }[mode];
    header.append(mark, create('strong', null, title), status);
    const content = create('div', 'answer-content');
    const actions = create('div', 'turn-actions');
    const evidenceButton = create('button', 'button outline', mode === 'answer' ? '查看本轮依据' : '查看命中原文');
    evidenceButton.type = 'button';
    evidenceButton.hidden = true;
    const exportButton = create('button', 'button outline', '导出本轮');
    exportButton.type = 'button';
    exportButton.hidden = true;
    actions.append(evidenceButton, exportButton);
    let followupButton;
    if (mode === 'answer') {
        followupButton = create('button', 'button outline', '追问');
        followupButton.type = 'button';
        followupButton.hidden = true;
        actions.append(followupButton);
    }
    row.append(create('div', 'user-message', question));
    if (previousQuestions.length) {
        const previous = create('p', 'turn-context', '接续前文 ' + previousQuestions.join(' / '));
        previous.title = previousQuestions.join('\n');
        row.append(previous);
    }
    row.append(header, content, actions);
    ui.turns.append(row);
    const turn = {
        row, question, mode, status, content, evidenceButton, exportButton, followupButton,
        workspace: state.scope, documentIds: [...state.documentIds], previousQuestions, streamDraft,
        documentTitles: state.documents.filter(doc => state.documentIds.has(doc.id)).map(doc => doc.title),
        text: '', sources: [], cited: [], citationSpans: [], missingCodes: [], final: false,
        draftFrame: null, draftNode: null, pendingDraft: ''
    };
    evidenceButton.addEventListener('click', () => setEvidence(turn, turn.cited[0] ?? 1, true));
    exportButton.addEventListener('click', () => exportTurn(turn));
    followupButton?.addEventListener('click', () => {
        ui.mode.value = 'answer';
        setFollowup([...turn.previousQuestions, turn.question].slice(-2));
        updateComposer();
        ui.question.focus();
    });
    if (mode === 'exact') addLookupPager(turn);
    state.turns.push(turn);
    updateWelcome();
    row.scrollIntoView({ block: 'start' });
    return turn;
}

function addLookupPager(turn) {
    const nav = create('nav', 'lookup-pager');
    nav.hidden = true;
    nav.setAttribute('aria-label', '精确查找结果翻页');
    const button = label => {
        const element = create('button', 'button small outline', label);
        element.type = 'button';
        return element;
    };
    const previous = button('上一页');
    const next = button('下一页');
    const reload = button('重新查找');
    const label = create('span', 'lookup-page-number');
    const notice = create('span', 'lookup-page-notice');
    notice.setAttribute('role', 'status');
    nav.append(previous, label, next, reload, notice);
    turn.row.append(nav);
    const pager = { nav, previous, next, reload, label, notice, index: 0,
        previousCursor: null, nextCursor: null, invalid: false, busy: false };
    turn.pager = pager;
    previous.addEventListener('click', () => void loadLookupPage(turn, pager.index - 1, pager.previousCursor));
    next.addEventListener('click', () => void loadLookupPage(turn, pager.index + 1, pager.nextCursor));
    reload.addEventListener('click', () => void loadLookupPage(turn, 0, null));
}

function updateLookupPager(turn) {
    const pager = turn.pager;
    if (!pager) return;
    pager.nav.hidden = !pager.previousCursor && !pager.nextCursor && !pager.invalid;
    pager.previous.hidden = pager.invalid;
    pager.next.hidden = pager.invalid;
    pager.label.hidden = pager.invalid;
    pager.reload.hidden = !pager.invalid;
    pager.previous.disabled = pager.busy || !pager.previousCursor;
    pager.next.disabled = pager.busy || !pager.nextCursor;
    pager.reload.disabled = pager.busy;
    pager.label.textContent = `第 ${pager.index + 1} 页`;
    turn.exportButton.textContent = pager.nav.hidden ? '导出本轮' : '导出本页';
}

async function loadLookupPage(turn, index, cursor) {
    const pager = turn.pager;
    if (state.active || state.writing || state.loading || state.scope !== turn.workspace || !turn.row.isConnected || index < 0) return;
    if (!cursor && (index !== 0 || !pager.invalid)) return;
    const run = { controller: new AbortController(), turn, pageRequest: true };
    state.active = run;
    pager.busy = true;
    pager.notice.textContent = '正在翻页…';
    updateLookupPager(turn);
    updateComposer();
    try {
        const response = await requestTurn(turn, cursor, run.controller.signal);
        let sources;
        let completion;
        let text = '';
        await readEvents(response.body, (event, data) => {
            if (event === 'sources') sources = data;
            if (event === 'replace') text = data.text;
            if (event === 'failure') throw Object.assign(new Error(data.message), { status: data.status, code: data.code });
            if (event === 'done') {
                completion = data;
                return true;
            }
            return false;
        });
        if (state.active !== run) return;
        if (!completion || !sources) throw new Error('连接提前结束，请重试。');
        pager.index = index;
        pager.previousCursor = completion.previousCursor ?? null;
        pager.nextCursor = completion.nextCursor ?? null;
        pager.invalid = false;
        pager.notice.textContent = '';
        turn.sources = sources;
        turn.cited = completion.cited;
        turn.text = text;
        closeReader();
        state.sourceTurn = null;
        finishTurn(turn, completion.outcome, turnLabel(turn, completion.outcome));
        setEvidence(turn);
    } catch (error) {
        if (state.active !== run) return;
        if (error.status === 409) {
            if (state.sourceTurn === turn) closeReader();
            pager.invalid = error.code !== 'documentScopeChanged';
            pager.previousCursor = null;
            pager.nextCursor = null;
            pager.notice.textContent = '';
            turn.sources = [];
            turn.cited = [];
            turn.text = error.message;
            finishTurn(turn, 'failure', '查找范围已更新');
            if (error.code === 'documentScopeChanged') refreshAfterScopeChange(turn);
        } else {
            pager.notice.textContent = run.controller.signal.aborted ? '已停止翻页' : error.message;
        }
    } finally {
        if (state.active === run) {
            state.active = null;
            pager.busy = false;
            updateLookupPager(turn);
            updateComposer();
        }
    }
}

function renderCitedText(turn, reference) {
    const parts = [];
    let offset = 0;
    for (const { number, start, end } of turn.citationSpans) {
        if (!turn.cited.includes(number) || !Number.isInteger(start) || !Number.isInteger(end)
            || start < offset || end > turn.text.length || turn.text.slice(start, end) !== `[${number}]`) continue;
        parts.push(turn.text.slice(offset, start), reference(number));
        offset = end;
    }
    parts.push(turn.text.slice(offset));
    return parts;
}

function showAnswer(turn) {
    if (turn.status.dataset.outcome === 'matched') {
        const matches = create('ul', 'lookup-matches');
        for (const source of turn.sources) {
            const item = create('li', 'lookup-result');
            const link = create('button', 'lookup-location', source.title);
            link.type = 'button';
            link.addEventListener('click', () => void openReader(source.documentId, source.title, source.part, link, { source }));
            item.append(link, create('span', 'source-place', passageLocation(source)), sourceExcerpt(source));
            matches.append(item);
        }
        const missing = turn.missingCodes.length ? create('p', 'lookup-coverage', missingLookupText(turn)) : null;
        turn.content.replaceChildren(...(missing ? [missing, matches] : [matches]));
        return;
    }
    if (!turn.final || !turn.cited.length) {
        turn.content.textContent = turn.text;
        return;
    }
    turn.content.replaceChildren(...renderCitedText(turn, number => {
        const cite = create('button', 'cite', String(number));
        cite.type = 'button';
        cite.setAttribute('aria-label', `查看引用 ${number}`);
        cite.addEventListener('click', () => setEvidence(turn, number, true));
        return cite;
    }));
}

function missingLookupText(turn) {
    return `未找到编号 ${turn.missingCodes.map(code => code.toUpperCase()).join('、')} 的依据。`;
}

function setEvidence(turn, requestedNumber, focus = false) {
    if (!turn || focus || state.sourceTurn !== turn) closeReader();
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
    } else if (turn.mode !== 'answer') {
        tip.textContent = '展开命中片段，或跳转到文档中的对应位置。';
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
        locate.addEventListener('click', () => void openReader(source.documentId, source.title, source.part, locate, { source }));
        detail.append(summary, sourceExcerpt(source), locate);
        ui.sources.append(detail);
        if (focus && opened === source.number) {
            summary.focus({ preventScroll: true });
            detail.scrollIntoView({ block: 'nearest' });
        }
    }
}

function sourceExcerpt(source) {
    const { excerpt, match } = source;
    const paragraph = create('p', 'source-excerpt');
    markText(paragraph, excerpt, match);
    return paragraph;
}

function markText(node, text, match) {
    if (match && Number.isInteger(match.start) && Number.isInteger(match.end)
        && match.start >= 0 && match.start < match.end && match.end <= text.length) {
        node.replaceChildren(text.slice(0, match.start), create('mark', 'phrase-match', text.slice(match.start, match.end)),
            text.slice(match.end));
    } else {
        node.textContent = text;
    }
}

function passageLocation(passage) {
    if (passage.page > 0) return `第 ${passage.page} 页，片段 ${passage.part}`;
    return passage.section || `片段 ${passage.part}`;
}

function closeReader(restoreFocus = false) {
    const reader = state.reader;
    if (!reader) return;
    reader.controller?.abort();
    reader.navigationController?.abort();
    state.reader = null;
    ui.reader.hidden = true;
    ui.readerParts.replaceChildren();
    ui.references.hidden = false;
    if (restoreFocus) {
        const target = reader.origin.isConnected ? reader.origin : byId('evidence-title');
        target.focus();
    }
}

function openReader(id, title, part, origin, { source = null, archived = false, fromLink = false } = {}) {
    closeReader();
    const reader = {
        id, origin, scope: state.scope, archived, fromLink, controller: null,
        highlight: source?.match ? { part: source.part, textMatch: source.match, excerpt: source.excerpt } : null,
        previous: null, next: null, chunks: 0, summary: '', retry: null, document: null,
        outline: null, navigationController: null
    };
    state.reader = reader;
    ui.readerTools.open = false;
    ui.readerPhrase.value = '';
    ui.readerOutline.hidden = true;
    ui.readerToolsStatus.textContent = '';
    ui.readerPositions.replaceChildren();
    ui.references.hidden = true;
    ui.reader.hidden = false;
    ui.readerTitle.textContent = title;
    ui.readerTitle.focus({ preventScroll: true });
    ui.reader.scrollIntoView({ block: 'nearest' });
    return loadReaderPage(reader, part ?? 1, part != null);
}

function updateReaderControls(reader) {
    const busy = reader.controller !== null;
    ui.readerNav.hidden = reader.previous === null && reader.next === null;
    ui.readerPrevious.disabled = busy || reader.previous === null;
    ui.readerNext.disabled = busy || reader.next === null;
    ui.readerJump.hidden = reader.chunks < 2;
    ui.readerJumpPart.max = reader.chunks;
    ui.readerJumpPart.disabled = busy;
    ui.readerJumpButton.disabled = busy;
    ui.readerRetry.hidden = reader.retry === null;
    ui.readerRetry.disabled = busy;
    ui.readerTools.hidden = !reader.document;
    updateReplacementControl(reader);
}

function replacementCandidates(reader) {
    if (!reader?.archived || !reader.document || state.scope !== 'private') return [];
    return state.documents.filter(doc => doc.id !== reader.id && doc.title === reader.document.title);
}

function updateReplacementControl(reader) {
    ui.readerReplace.hidden = replacementCandidates(reader).length === 0;
    ui.readerReplace.disabled = !!reader.controller || !canWriteDocument();
}

function focusReaderPart(part) {
    const card = ui.readerParts.querySelector(`[data-part="${part}"]`);
    if (!card) return false;
    const oldTarget = ui.readerParts.querySelector('[data-current]');
    if (oldTarget) delete oldTarget.dataset.current;
    card.dataset.current = '';
    card.open = true;
    const caption = card.firstElementChild;
    caption.focus({ preventScroll: true });
    caption.scrollIntoView({ block: 'nearest' });
    return true;
}

async function readFromReader(reader, path, options) {
    const inventory = state.documents;
    const read = archived => {
        const collection = archived ? 'documents/archived' : 'documents';
        return requests(`/api/workspaces/${reader.scope}/${collection}/${reader.id}/${path}`, options);
    };
    let archived = reader.archived;
    let response;
    try {
        response = await read(archived);
    } catch (error) {
        if (error.status !== 404 || reader.scope !== 'private' || state.reader !== reader || options.signal.aborted) throw error;
        archived = !archived;
        response = await read(archived);
    }
    const data = await response.json();
    return { data, archived: inventory === state.documents ? archived : reader.archived };
}

function clearReaderContent(reader) {
    reader.previous = null;
    reader.next = null;
    reader.chunks = 0;
    reader.document = null;
    reader.highlight = null;
    reader.outline = null;
    reader.navigationController?.abort();
    reader.navigationController = null;
    ui.readerTools.open = false;
    ui.readerPositions.replaceChildren();
    ui.readerParts.replaceChildren();
}

function readerMatch(highlight, part, text) {
    return highlight?.part === part && (highlight.excerpt === undefined || highlight.excerpt === text)
        ? highlight : null;
}

function updateReaderHighlight(reader, highlight) {
    if (reader.highlight === highlight) return;
    for (const part of new Set([reader.highlight?.part, highlight?.part])) {
        const card = ui.readerParts.querySelector(`[data-part="${part}"]`);
        if (!card) continue;
        const heading = card.querySelector('.source-title');
        const excerpt = card.querySelector('.source-excerpt');
        const match = readerMatch(highlight, part, excerpt.textContent);
        markText(heading, heading.textContent, match?.sectionMatch);
        markText(excerpt, excerpt.textContent, match?.textMatch);
    }
    reader.highlight = highlight;
}

async function loadReaderPage(reader, part, locate = false, highlight = reader.highlight) {
    if (state.reader !== reader || (reader.controller && !locate)) return;
    reader.controller?.abort();
    reader.controller = null;
    reader.retry = null;
    if (locate && focusReaderPart(part)) {
        updateReaderHighlight(reader, highlight);
        ui.readerJumpPart.value = part;
        ui.readerStatus.textContent = reader.summary;
        updateReaderControls(reader);
        return true;
    }
    const controller = new AbortController();
    reader.controller = controller;
    updateReaderControls(reader);
    ui.readerStatus.textContent = '正在读取文档片段…';
    try {
        const { data: { document: loaded, passages }, archived } = await readFromReader(reader,
            `content?part=${part}`, { signal: controller.signal });
        if (state.reader !== reader || reader.controller !== controller) return;
        reader.archived = archived;
        reader.document = loaded;
        reader.highlight = highlight;
        const first = passages[0].part;
        const last = passages.at(-1).part;
        reader.chunks = loaded.chunks;
        reader.previous = first > 1 ? first - 1 : null;
        reader.next = last < loaded.chunks ? last + 1 : null;
        ui.readerTitle.textContent = loaded.title;
        reader.summary = first === 1 && last === loaded.chunks ? `共 ${loaded.chunks} 个索引片段`
            : `第 ${first}–${last} 段，共 ${loaded.chunks} 段`;
        ui.readerStatus.textContent = reader.summary;
        ui.readerJumpPart.value = locate ? part : first;
        const cards = document.createDocumentFragment();
        for (const passage of passages) {
            const card = create('details', 'source-card reader-passage');
            card.dataset.part = passage.part;
            const summary = create('summary');
            const heading = create('strong', 'source-title');
            const match = readerMatch(highlight, passage.part, passage.text);
            markText(heading, passageLocation(passage), match?.sectionMatch);
            summary.append(
                create('span', 'source-number', String(passage.part)),
                heading
            );
            card.open = passage.part === (locate ? part : first);
            const link = create('a', 'button small outline passage-link', '打开片段链接');
            link.href = passageLink(reader.scope, loaded.id, passage.part);
            link.target = '_blank';
            link.rel = 'noopener';
            card.append(summary, sourceExcerpt({ excerpt: passage.text, match: match?.textMatch }), link);
            cards.append(card);
        }
        byId('evidence').scrollTop = 0;
        ui.readerParts.replaceChildren(cards);
        if (locate) focusReaderPart(part);
        return true;
    } catch (error) {
        if (state.reader === reader && reader.controller === controller) {
            if ([401, 403, 404].includes(error.status)) clearReaderContent(reader);
            if (retryableRequest(error.status)) reader.retry = { part, locate, highlight };
            ui.readerStatus.textContent = error.status ? error.message : '暂时无法读取文档，请稍后重试。';
        }
    } finally {
        if (state.reader === reader && reader.controller === controller) {
            reader.controller = null;
            updateReaderControls(reader);
        }
    }
}

function readerPositionRow(reader, entry) {
    const row = create('li');
    const button = create('button', 'button small');
    button.type = 'button';
    button.dataset.part = entry.part;
    const title = create('span');
    const label = entry.page > 0 ? `第 ${entry.page} 页` : entry.section || '正文';
    markText(title, label, entry.sectionMatch);
    button.append(title, create('small', null, `片段 ${entry.part}`));
    button.addEventListener('click', () => {
        const highlight = entry.sectionMatch || entry.textMatch ? entry : null;
        void loadReaderPage(reader, entry.part, true, highlight);
    });
    row.append(button);
    return row;
}

async function loadReaderNavigation(reader, phrase = '') {
    reader.navigationController?.abort();
    const controller = new AbortController();
    reader.navigationController = controller;
    const searching = phrase.length > 0;
    ui.readerOutline.hidden = !searching;
    ui.readerOutline.textContent = '返回目录';
    ui.readerPositions.replaceChildren();
    ui.readerToolsStatus.dataset.error = 'false';
    ui.readerToolsStatus.textContent = searching ? '正在查找文档…' : '正在读取目录…';
    try {
        let entries = searching ? null : reader.outline;
        if (!entries) {
            const options = { signal: controller.signal };
            if (searching) {
                options.method = 'POST';
                options.headers = { ...csrfHeaders(), 'Content-Type': 'application/json' };
                options.body = JSON.stringify({ phrase });
            }
            const { data, archived } = await readFromReader(reader, searching ? 'find' : 'outline', options);
            if (state.reader !== reader || reader.navigationController !== controller) return;
            reader.archived = archived;
            entries = data;
            if (!searching) reader.outline = entries;
            updateReplacementControl(reader);
        }
        ui.readerPositions.replaceChildren(...entries.map(entry => readerPositionRow(reader, entry)));
        ui.readerToolsStatus.textContent = searching
            ? (entries.length ? `找到 ${entries.length} 个匹配片段` : '未找到匹配的小节或原句。')
            : '';
    } catch (error) {
        if (state.reader !== reader || reader.navigationController !== controller) return;
        if ([401, 403, 404].includes(error.status)) {
            reader.controller?.abort();
            reader.controller = null;
            clearReaderContent(reader);
            ui.readerStatus.textContent = error.message;
            updateReaderControls(reader);
            return;
        }
        if (!searching) {
            ui.readerOutline.hidden = false;
            ui.readerOutline.textContent = '重试目录';
        }
        ui.readerToolsStatus.dataset.error = 'true';
        ui.readerToolsStatus.textContent = error.status ? error.message : '暂时无法读取，请稍后重试。';
    } finally {
        if (reader.navigationController === controller) reader.navigationController = null;
    }
}

function turnText(turn) {
    const searching = turn.mode !== 'answer';
    const scope = '检索范围　' + (turn.documentTitles.length ? turn.documentTitles.join('、') : '全部文档');
    const reference = number => searching ? `[${number}]` : `[引用 ${number}]`;
    const references = turn.sources.filter(source => searching || turn.cited.includes(source.number))
        .map(source => `${reference(source.number)} ${source.title}（${passageLocation(source)}）\n${source.excerpt}\n${passageLink(turn.workspace, source.documentId, source.part)}`);
    const heading = turn.pager && !turn.pager.nav.hidden ? `命中原文（第 ${turn.pager.index + 1} 页）` : '命中原文';
    const history = turn.previousQuestions.length ? ['前文问题', ...turn.previousQuestions, ''] : [];
    const answerHeading = turn.status.dataset.outcome === 'excerpt' ? '原文摘录' : '回答';
    const coverage = searching && turn.missingCodes.length ? [missingLookupText(turn), ''] : [];
    const fallback = literalFallbackLabels.get(turn.fallback);
    const searchDetails = fallback ? [fallback, ''] : [];
    return (searching ? ['检索词', turn.question, scope, '', ...searchDetails, ...coverage, heading, ...references]
        : [...history, '问题', turn.question, scope, '', answerHeading, renderCitedText(turn, reference).join(''), '', '引用', ...references]).join('\n');
}

function downloadText(filename, text) {
    const url = URL.createObjectURL(new Blob([text], { type: 'text/plain;charset=utf-8' }));
    const link = create('a');
    link.href = url;
    link.download = filename;
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function exportTurn(turn) {
    downloadText(turn.mode === 'answer' ? '知库问答.txt' : '知库原文检索.txt', turnText(turn));
}

function exportSession() {
    const completed = state.turns.filter(turn => !turn.exportButton.hidden);
    if (!completed.length) return;
    const workspace = state.scope === 'private' ? '私有空间' : '公开演示';
    const rounds = completed.map((turn, index) => `第 ${index + 1} 轮\n\n${turnText(turn)}`);
    downloadText('知库会话.txt', ['知库会话', workspace, '', rounds.join('\n\n────────\n\n')].join('\n'));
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
                if (event && data && receive(event, JSON.parse(data))) return;
            }
            if (done) break;
        }
    } finally {
        await reader.cancel().catch(() => {});
        reader.releaseLock();
    }
}

function appendDraft(turn, fragment) {
    if (!turn.streamDraft) return;
    turn.pendingDraft += fragment;
    if (!('draft' in turn.status.dataset)) {
        turn.status.dataset.draft = '';
        turn.status.textContent = '草稿待校验';
    }
    if (turn.draftFrame !== null) return;
    turn.draftFrame = requestAnimationFrame(() => {
        turn.draftFrame = null;
        if (turn.final || !turn.row.isConnected) return;
        const followThread = ui.thread.scrollHeight - ui.thread.scrollTop - ui.thread.clientHeight < 130;
        if (turn.draftNode) {
            turn.draftNode.appendData(turn.pendingDraft);
        } else {
            turn.draftNode = document.createTextNode(turn.pendingDraft);
            turn.content.replaceChildren(turn.draftNode);
        }
        turn.pendingDraft = '';
        if (followThread) ui.thread.scrollTop = ui.thread.scrollHeight;
    });
}

function clearDraftRender(turn) {
    if (turn.draftFrame !== null) cancelAnimationFrame(turn.draftFrame);
    turn.draftFrame = null;
    turn.pendingDraft = '';
    turn.draftNode = null;
    delete turn.status.dataset.draft;
}

function finishTurn(turn, outcome, label) {
    clearDraftRender(turn);
    turn.final = true;
    turn.status.dataset.outcome = outcome;
    turn.status.textContent = label;
    turn.evidenceButton.hidden = turn.sources.length === 0;
    if (turn.followupButton) turn.followupButton.hidden = !['answered', 'excerpt'].includes(outcome);
    turn.exportButton.hidden = outcome !== 'matched'
        && (!['answered', 'excerpt'].includes(outcome) || turn.cited.length === 0);
    showAnswer(turn);
    updateLookupPager(turn);
    if (state.sourceTurn === turn) setEvidence(turn);
    announce(label);
}

function turnLabel(turn, outcome, fallback) {
    if (literalFallbackLabels.has(fallback)) return literalFallbackLabels.get(fallback);
    if (fallback === 'embeddingBusy' || fallback === 'embeddingUnavailable') {
        const status = fallback === 'embeddingBusy' ? '语义检索繁忙' : '语义检索暂不可用';
        const label = { excerpt: '原文摘录', matched: '已按编号检索', insufficient: '编号资料不足' }[outcome];
        return `${status} · ${label}`;
    }
    if (fallback === 'modelBusy') return '模型繁忙 · 原文摘录';
    if (fallback === 'generationUnavailable') return '生成暂不可用 · 原文摘录';
    if (fallback === 'quantityMismatch') return '数值核对未通过 · 原文摘录';
    if (fallback === 'citationMismatch') return '编号与引用不一致 · 原文摘录';
    return {
        answered: '回答完成', excerpt: '原文摘录', insufficient: turn.mode === 'answer' ? '资料不足' : '未找到原文',
        unverified: '引用校验未通过', matched: `命中 ${turn.sources.length} 段`
    }[outcome];
}

function restoreQuestion(turn) {
    if (!ui.question.value.trim() && ui.mode.value === turn.mode && !state.previousQuestions.length) {
        ui.question.value = turn.question;
        setFollowup(turn.previousQuestions);
    }
}

function refreshAfterScopeChange(turn) {
    if (state.documentIds.size === turn.documentIds.length && turn.documentIds.every(id => state.documentIds.has(id))) {
        state.selectionRequired = true;
        state.selectionNeedsList = true;
    }
    restoreQuestion(turn);
    void loadDocuments();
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
            appendDraft(turn, data.text);
            break;
        case 'replace':
            if ('draft' in turn.status.dataset) turn.status.textContent = '正在核对';
            clearDraftRender(turn);
            turn.text = data.text;
            turn.citationSpans = Array.isArray(data.citationSpans) ? data.citationSpans : [];
            showAnswer(turn);
            break;
        case 'done':
            if (turn.mode === 'answer' && !turn.text) {
                turn.text = '连接结束前未收到校验结果，请重试。';
                finishTurn(turn, 'failure', '问答未完成');
                break;
            }
            turn.cited = data.cited;
            turn.fallback = data.fallback;
            turn.missingCodes = data.missingCodes ?? [];
            if (turn.pager) {
                turn.pager.previousCursor = data.previousCursor ?? null;
                turn.pager.nextCursor = data.nextCursor ?? null;
            }
            finishTurn(turn, data.outcome, turnLabel(turn, data.outcome, data.fallback));
            break;
        case 'failure':
            if (turn.pager && data.status === 409 && data.code !== 'documentScopeChanged') turn.pager.invalid = true;
            turn.text = data.message;
            finishTurn(turn, 'failure', turn.mode === 'answer' ? '问答未完成' : '检索未完成');
            if (data.code === 'documentScopeChanged') refreshAfterScopeChange(turn);
            break;
    }
}

function requestTurn(turn, cursor, signal) {
    const body = JSON.stringify({
        question: turn.question, documentIds: turn.documentIds, mode: turn.mode, cursor,
        previousQuestions: turn.previousQuestions.length ? turn.previousQuestions : undefined,
        streamDraft: turn.mode === 'answer' ? turn.streamDraft : undefined
    });
    return requests(`/api/workspaces/${turn.workspace}/ask`, {
        method: 'POST', body, signal,
        headers: { ...csrfHeaders(), 'Content-Type': 'application/json', Accept: 'text/event-stream' }
    });
}

async function ask(question) {
    const text = question.trim();
    if (!text || state.active || ui.question.disabled) return;
    const controller = new AbortController();
    const mode = ui.mode.value;
    const history = mode === 'answer' ? state.previousQuestions : [];
    const turn = appendTurn(text, mode, history, mode === 'answer' && ui.draftPreview.checked);
    const run = { controller, turn };
    state.active = run;
    setFollowup([]);
    ui.question.value = '';
    setEvidence(turn);
    updateComposer();
    try {
        const response = await requestTurn(turn, undefined, controller.signal);
        await readEvents(response.body, (event, data) => {
            if (state.active === run) handleEvent(turn, event, data);
            return turn.final;
        });
        if (!turn.final) throw new Error('连接提前结束，请重试。');
    } catch (error) {
        if (state.active !== run) return;
        const task = mode === 'answer' ? '问答' : '检索';
        turn.text = controller.signal.aborted ? `本轮${task}已停止。` : error.message;
        finishTurn(turn, 'failure', controller.signal.aborted ? `已停止${task}` : `${task}未完成`);
    } finally {
        if (state.active === run) {
            if (!controller.signal.aborted && turn.status.dataset.outcome === 'failure') restoreQuestion(turn);
            state.active = null;
            updateComposer();
        }
    }
}

async function writeDocument(work) {
    if (!canWriteDocument()) return;
    state.writing = true;
    updateComposer();
    try {
        const result = await work();
        const refreshed = result.refresh === false || await loadDocuments();
        libraryMessage(refreshed ? result.message : result.message + '列表刷新失败，请点击刷新重试。', result.error || !refreshed);
    } catch (error) {
        libraryMessage(error.message, true);
    } finally {
        state.writing = false;
        updateComposer();
        const pending = state.pendingPassageHash;
        state.pendingPassageHash = null;
        if (pending === location.hash) followCurrentPassageLink();
    }
}

async function changeArchive(doc, archived) {
    if (!canWriteDocument()) {
        libraryMessage('请等当前操作结束后再调整归档。', true);
        return;
    }
    await writeDocument(async () => {
        await requests(endpoint(`documents/${doc.id}/archive`), {
            method: archived ? 'PUT' : 'DELETE', headers: csrfHeaders()
        });
        const active = state.documents.filter(document => document.id !== doc.id);
        const archive = state.archivedDocuments.filter(document => document.id !== doc.id);
        (archived ? archive : active).push(doc);
        if (archived) clearTurns();
        updateInventory(active, archive);
        return { message: archived ? '文档已归档。' : '文档已恢复到检索范围。' };
    });
}

function confirmReplacement() {
    const reader = state.reader;
    const candidates = replacementCandidates(reader);
    if (!canWriteDocument() || !candidates.length || reader.controller) return;
    const dialog = byId('replacement-dialog');
    const select = byId('replacement-target');
    byId('replacement-message').textContent = `启用归档的「${reader.document.title}」。所选在用版本将归档。`;
    select.replaceChildren(...candidates.map(doc =>
        new Option(indexedAtLabel(doc, candidates.length > 1) || '收录时间未知', doc.id)));
    if (candidates.length > 1) {
        const placeholder = new Option('选择一个版本', '', true, true);
        placeholder.disabled = true;
        select.prepend(placeholder);
        select.value = '';
    }
    dialog.returnValue = 'cancel';
    dialog.addEventListener('close', () => {
        if (dialog.returnValue !== 'replace' || state.reader !== reader || !select.value) return;
        void replaceDocumentVersion(select.value, reader.document);
    }, { once: true });
    dialog.showModal();
}

async function replaceDocumentVersion(currentId, replacement) {
    await writeDocument(async () => {
        await requests(endpoint(`documents/${currentId}/replacement/${replacement.id}`), { method: 'PUT', headers: csrfHeaders() });
        const current = state.documents.find(doc => doc.id === currentId);
        const archive = state.archivedDocuments.filter(doc => doc.id !== replacement.id && doc.id !== currentId);
        if (current) archive.push(current);
        if (state.documentIds.delete(currentId)) state.documentIds.add(replacement.id);
        clearTurns();
        updateInventory([...state.documents.filter(doc => doc.id !== currentId && doc.id !== replacement.id), replacement], archive);
        return { message: '版本已替换，原版本已归档。' };
    });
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
                updateInventory(state.documents.filter(document => document.id !== doc.id),
                    state.archivedDocuments.filter(document => document.id !== doc.id));
                return { message: '文档已从知识库删除。' };
            });
        }
    }, { once: true });
    dialog.showModal();
}

async function runUploadBatch(batch) {
    await writeDocument(async () => {
        const queue = batch.items.filter(item => item.file);
        const collection = batch.archived ? 'documents/archived' : 'documents';
        batch.running = true;
        batch.pauseRequested = false;
        let sessionExpired = false;
        try {
            for (const [index, item] of queue.entries()) {
                if (batch.pauseRequested) break;
                batch.remaining = queue.length - index - 1;
                updateUploadControls();
                libraryMessage(`正在处理第 ${index + 1} / ${queue.length} 份文档…`);
                try {
                    if (item.file.size > 6 * 1024 * 1024) {
                        throw Object.assign(new Error('单份文档最多 6 MiB。'), { status: 413 });
                    }
                    const form = new FormData();
                    form.append('file', item.file);
                    const reextract = batch.reextract && /\.(?:docx|md)$/i.test(item.file.name);
                    const path = reextract ? collection + '?reextract=true' : collection;
                    const response = await requests(endpoint(path), { method: 'POST', headers: csrfHeaders(), body: form });
                    const confirmation = await response.json();
                    if (!confirmation?.id) throw new Error('缺少文档收录记录');
                    item.status = 'indexed';
                    item.error = null;
                    item.file = null;
                } catch (error) {
                    item.status = 'failed';
                    item.error = error.status ? error.message : '未收到完整的收录回执，可重试此文件。';
                    if (error.status === 401 || error.status === 403) {
                        sessionExpired = true;
                        for (const entry of batch.items) entry.file = null;
                        break;
                    }
                    if (!retryableRequest(error.status)) item.file = null;
                } finally {
                    renderUploadErrors();
                }
            }
        } finally {
            batch.running = false;
            batch.remaining = 0;
            updateUploadControls();
        }
        const indexed = batch.items.filter(item => item.status === 'indexed').length;
        const failures = batch.items.filter(item => item.status === 'failed').length;
        const pending = batch.items.length - indexed - failures;
        const counts = [`${batch.archived ? '已归档' : '已收录'} ${indexed} 份`];
        if (failures) counts.push(`失败 ${failures} 份`);
        if (pending) counts.push(`未处理 ${pending} 份`);
        const action = sessionExpired ? '请重新登录后选取未收录文件。' : batch.pauseRequested && pending ? '已暂停。' : '';
        batch.summary = {
            message: counts.join('，') + '。' + action, error: failures > 0, refresh: !sessionExpired
        };
        return batch.summary;
    });
}

function retryableRequest(status) {
    return !status || status === 408 || status === 409 || status === 429 || status >= 500;
}

byId('demo-tab').addEventListener('click', () => selectWorkspace('demo'));
byId('private-tab').addEventListener('click', () => selectWorkspace('private'));
for (const id of ['login', 'welcome-login']) byId(id).addEventListener('click', rememberPassageForLogin);
window.addEventListener('hashchange', followCurrentPassageLink);
ui.libraryToggle.addEventListener('click', () => {
    const expanded = ui.libraryToggle.getAttribute('aria-expanded') !== 'true';
    ui.libraryToggle.setAttribute('aria-expanded', String(expanded));
    ui.libraryToggle.closest('.library').dataset.expanded = String(expanded);
});
byId('reset-chat').addEventListener('click', () => { clearTurns(); ui.question.focus(); });
ui.exportSession.addEventListener('click', exportSession);
byId('reader-back').addEventListener('click', () => closeReader(true));
ui.readerPrevious.addEventListener('click', () => {
    const reader = state.reader;
    if (reader?.previous) void loadReaderPage(reader, reader.previous);
});
ui.readerNext.addEventListener('click', () => {
    const reader = state.reader;
    if (reader?.next) void loadReaderPage(reader, reader.next);
});
ui.readerJump.addEventListener('submit', event => {
    event.preventDefault();
    const part = ui.readerJumpPart.valueAsNumber;
    const reader = state.reader;
    if (reader && Number.isInteger(part) && part >= 1 && part <= reader.chunks) void loadReaderPage(reader, part, true);
});
ui.readerRetry.addEventListener('click', () => {
    const reader = state.reader;
    if (reader?.retry) void loadReaderPage(reader, reader.retry.part, reader.retry.locate, reader.retry.highlight);
});
ui.readerReplace.addEventListener('click', confirmReplacement);
ui.readerTools.addEventListener('toggle', () => {
    const reader = state.reader;
    if (reader?.document && ui.readerTools.open && !reader.outline && !reader.navigationController) {
        void loadReaderNavigation(reader);
    }
});
ui.readerFind.addEventListener('submit', event => {
    event.preventDefault();
    const phrase = ui.readerPhrase.value.trim();
    if (state.reader?.document && phrase) void loadReaderNavigation(state.reader, phrase);
});
ui.readerOutline.addEventListener('click', () => {
    ui.readerPhrase.value = '';
    if (state.reader?.document) void loadReaderNavigation(state.reader);
});
ui.filter.addEventListener('input', renderDocuments);
ui.reviewDocuments.addEventListener('click', () => {
    if (ui.libraryToggle.getAttribute('aria-expanded') !== 'true') ui.libraryToggle.click();
    const target = state.selectionNeedsList ? ui.refreshLibrary : ui.list.querySelector('.document-checkbox') ?? ui.refreshLibrary;
    target.focus();
});
ui.confirmRemaining.addEventListener('click', () => {
    if (ui.confirmRemaining.disabled || ui.confirmRemaining.hidden) return;
    state.selectionRequired = false;
    renderSelection();
    ui.question.focus();
});
ui.archivePanel.addEventListener('toggle', () => {
    if (ui.archivePanel.open && !ui.refreshLibrary.disabled) void loadDocuments();
});
ui.refreshLibrary.addEventListener('click', async () => {
    if (ui.refreshLibrary.disabled) return;
    libraryMessage('');
    const result = await loadDocuments();
    if (result) libraryMessage(result === 'unchanged' ? '文档列表已是最新。' : '文档列表已刷新。');
});
byId('logout').addEventListener('click', async () => {
    if (state.uploadBatch?.running) state.uploadBatch.pauseRequested = true;
    try {
        await requests('/logout', { method: 'POST', headers: csrfHeaders() });
        location.replace('/');
    } catch (error) {
        libraryMessage(error.message, true);
        announce(error.message);
    }
});
ui.uploadArchived.addEventListener('change', () => {
    if (!ui.uploadArchived.checked) ui.uploadReextract.checked = false;
    updateComposer();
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
    if (!canWriteDocument()) {
        libraryMessage('请等当前操作结束后再选取文件。', true);
        return;
    }
    const batch = {
        items: files.map(file => ({ name: file.name, file, status: 'pending', error: null })),
        archived: ui.uploadArchived.checked,
        reextract: ui.uploadArchived.checked && ui.uploadReextract.checked,
        running: false, remaining: 0, pauseRequested: false, summary: null
    };
    state.uploadBatch = batch;
    renderUploadErrors();
    void runUploadBatch(batch);
});
ui.resumeUploads.addEventListener('click', () => {
    if (state.uploadBatch) void runUploadBatch(state.uploadBatch);
});
ui.pauseUploads.addEventListener('click', () => {
    const batch = state.uploadBatch;
    if (!batch?.running || batch.remaining === 0) return;
    batch.pauseRequested = true;
    libraryMessage('当前文件处理完成后将暂停。');
    updateUploadControls();
});
ui.stop.addEventListener('click', () => state.active?.controller.abort());
ui.mode.addEventListener('change', () => {
    if (ui.mode.value !== 'answer') setFollowup([]);
    updateComposer();
});
byId('clear-followup').addEventListener('click', () => {
    setFollowup([]);
    ui.question.focus();
});
ui.question.addEventListener('input', updateComposer);
ui.question.addEventListener('keydown', event => {
    if (event.key === 'Enter' && !event.shiftKey && !event.isComposing && event.keyCode !== 229) {
        event.preventDefault();
        if (!ui.send.disabled) ui.form.requestSubmit();
    }
});
ui.form.addEventListener('submit', event => { event.preventDefault(); void ask(ui.question.value); });
document.addEventListener('visibilitychange', () => {
    window.clearTimeout(healthTimer);
    if (!document.hidden) void checkHealth();
});
byId('suggestions').addEventListener('click', event => {
    const button = event.target.closest('[data-question]');
    if (button) void ask(button.dataset.question);
});

void start();
