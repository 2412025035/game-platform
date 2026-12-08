'use strict';

// 页面分批渲染：一次铺 1 万行 DOM 会把页面卡死，所以先渲染 INITIAL_ROWS 行，
// 用户点「再显示」继续追加；取回的总行数由 --max-rows 决定（默认 10000）。
const INITIAL_ROWS = 200;
const CHUNK_ROWS = 500;

const state = {
    profiles: [],
    selectedId: localStorage.getItem('sql-console.profile') || '',
    report: null,
    tab: 0,
    maxRows: 1000,
};

const $ = (id) => document.getElementById(id);

// 文案统一走 sql-console-i18n.js（默认中文；data-i18n 负责静态文案，这里负责动态部分）。
const t = (key, params) => window.SqlConsoleI18n.t(key, params);

function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) {
        node.className = className;
    }
    if (text !== undefined && text !== null) {
        node.textContent = text;
    }
    return node;
}

async function api(path, options) {
    const response = await fetch(path, options);
    const text = await response.text();
    let data = null;
    if (text) {
        try {
            data = JSON.parse(text);
        } catch (ignored) {
            data = null;
        }
    }
    if (!response.ok) {
        throw new Error((data && data.error) || ('HTTP ' + response.status));
    }
    return data;
}

function selectedProfile() {
    return state.profiles.find((profile) => profile.id === state.selectedId) || null;
}

function setMessage(text, kind) {
    const message = $('message');
    message.textContent = text || '';
    message.className = 'message' + (kind === 'error' ? ' error' : (kind === 'ok' ? ' ok' : ''));
}

// ------------------------------------------------------------------ 连接配置

async function loadProfiles() {
    const data = await api('/api/profiles');
    state.maxRows = data.maxRows || state.maxRows;
    state.profiles = data.profiles || [];
    if (!state.profiles.some((profile) => profile.id === state.selectedId)) {
        state.selectedId = state.profiles.length ? state.profiles[0].id : '';
    }
    renderProfiles();
    renderProfileActions();
    renderStatus();
}

function renderProfiles() {
    const list = $('profile-list');
    list.textContent = '';
    if (!state.profiles.length) {
        list.appendChild(el('li', 'empty-item', t('profiles.empty')));
        return;
    }
    for (const profile of state.profiles) {
        const item = el('li', 'profile' + (profile.id === state.selectedId ? ' active' : ''));
        const title = el('div', 'profile-name');
        title.appendChild(el('span', 'dot' + (profile.connected ? ' on' : '')));
        title.appendChild(document.createTextNode(profile.name || profile.url));
        item.appendChild(title);
        item.appendChild(el('div', 'profile-sub',
            profile.connected
                ? t('profiles.connected', {db: profile.database || t('profiles.defaultDb')})
                : profile.url));
        item.addEventListener('click', () => selectProfile(profile.id));
        item.addEventListener('dblclick', () => openDialog(profile));
        list.appendChild(item);
    }
}

function renderProfileActions() {
    const box = $('profile-actions');
    box.textContent = '';
    const profile = selectedProfile();
    if (!profile) {
        return;
    }
    if (profile.connected) {
        box.appendChild(actionButton(t('profiles.disconnect'), () => disconnectProfile(profile.id)));
    } else {
        box.appendChild(actionButton(t('profiles.connect'), () => connectProfile(profile.id), 'primary'));
    }
    box.appendChild(actionButton(t('profiles.edit'), () => openDialog(profile)));
}

function actionButton(text, handler, className) {
    const button = el('button', className || '', text);
    button.type = 'button';
    button.addEventListener('click', handler);
    return button;
}

function selectProfile(id) {
    state.selectedId = id;
    localStorage.setItem('sql-console.profile', id);
    renderProfiles();
    renderProfileActions();
    renderStatus();
}

function renderStatus() {
    const status = $('connection-status');
    const profile = selectedProfile();
    if (!profile) {
        status.textContent = t('profiles.disconnected');
        status.className = 'status';
        return;
    }
    if (profile.connected) {
        status.textContent = t('profiles.connected', {db: profile.database || t('profiles.defaultDb')})
            + ' · ' + profile.name;
        status.className = 'status on';
    } else {
        status.textContent = t('profiles.disconnected') + ' · ' + profile.name;
        status.className = 'status';
    }
}

function openDialog(profile) {
    const dialog = $('profile-dialog');
    $('dialog-title').textContent = profile ? t('profile.dialogEdit') : t('profile.dialogNew');
    $('f-name').value = profile ? profile.name : '';
    $('f-url').value = profile ? profile.url : 'jdbc:mariadb://127.0.0.1:3306/';
    $('f-user').value = profile ? profile.user : '';
    $('f-password').value = '';
    $('f-password').placeholder = profile ? t('profile.passwordKeep') : t('profile.passwordPlaceholder');
    $('f-driver').value = profile ? profile.driverClass : '';
    $('f-remember').checked = profile ? profile.rememberPassword : true;
    dialog.dataset.id = profile ? profile.id : '';
    $('delete-profile').classList.toggle('hidden', !profile);
    dialog.showModal();
    $('f-name').focus();
}

async function saveProfile(event) {
    event.preventDefault();
    const dialog = $('profile-dialog');
    const payload = {
        id: dialog.dataset.id || '',
        name: $('f-name').value.trim(),
        url: $('f-url').value.trim(),
        user: $('f-user').value.trim(),
        password: $('f-password').value,
        driverClass: $('f-driver').value.trim(),
        rememberPassword: $('f-remember').checked,
    };
    try {
        const data = await api('/api/profiles', {
            method: 'POST',
            headers: {'Content-Type': 'application/json; charset=utf-8'},
            body: JSON.stringify(payload),
        });
        dialog.close();
        state.selectedId = data.profile.id;
        localStorage.setItem('sql-console.profile', state.selectedId);
        await loadProfiles();
        setMessage(t('profiles.saved', {name: data.profile.name || data.profile.url}), 'ok');
    } catch (error) {
        setMessage(error.message, 'error');
    }
}

async function deleteProfile() {
    const dialog = $('profile-dialog');
    const id = dialog.dataset.id;
    if (!id) {
        return;
    }
    const profile = state.profiles.find((item) => item.id === id);
    if (!confirm(t('profiles.deleteConfirm', {name: profile ? profile.name : id}))) {
        return;
    }
    try {
        await api('/api/profiles?id=' + encodeURIComponent(id), {method: 'DELETE'});
        dialog.close();
        if (state.selectedId === id) {
            state.selectedId = '';
        }
        await loadProfiles();
        setMessage(t('profiles.deleted'), 'ok');
    } catch (error) {
        setMessage(error.message, 'error');
    }
}

async function connectProfile(id) {
    setMessage(t('profiles.connecting'), '');
    try {
        const data = await api('/api/connect?id=' + encodeURIComponent(id), {method: 'POST'});
        setMessage(t('profiles.connectedMessage', {
            db: data.database || t('profiles.defaultDb'),
            server: data.server ? ' · ' + data.server : '',
        }), 'ok');
        await loadProfiles();
    } catch (error) {
        setMessage(error.message, 'error');
    }
}

async function disconnectProfile(id) {
    try {
        await api('/api/disconnect?id=' + encodeURIComponent(id), {method: 'POST'});
        await loadProfiles();
        setMessage(t('profiles.disconnected'), 'ok');
    } catch (error) {
        setMessage(error.message, 'error');
    }
}

// ------------------------------------------------------------------ 执行

async function execute(selectionOnly) {
    const profile = selectedProfile();
    if (!profile) {
        setMessage(t('profiles.needProfile'), 'error');
        return;
    }
    const editor = $('editor');
    let sql = editor.value;
    if (selectionOnly) {
        const start = editor.selectionStart;
        const end = editor.selectionEnd;
        if (end > start) {
            sql = sql.slice(start, end);
        }
    }
    if (!sql.trim()) {
        setMessage(t('exec.empty'), 'error');
        return;
    }

    $('run').disabled = true;
    $('run-selection').disabled = true;
    setMessage(t('exec.running'), '');
    try {
        const report = await api('/api/execute?id=' + encodeURIComponent(profile.id), {
            method: 'POST',
            headers: {'Content-Type': 'text/plain; charset=utf-8'},
            body: sql,
        });
        state.report = report;
        state.tab = 0;
        renderReport(report);
        await loadHistory();
        await loadProfiles();
    } catch (error) {
        setMessage(error.message, 'error');
    } finally {
        $('run').disabled = false;
        $('run-selection').disabled = false;
    }
}

function renderReport(report) {
    const results = $('results');
    results.textContent = '';

    if (!report.statements || !report.statements.length) {
        results.appendChild(el('div', 'empty', t('exec.noResult')));
        return;
    }

    const summary = t('exec.summary', {count: report.statements.length, ms: report.elapsedMs})
        + (report.database ? t('exec.database', {db: report.database}) : '');
    if (report.ok) {
        setMessage(summary, 'ok');
    } else {
        setMessage(t('exec.failed', {n: report.failedIndex + 1, error: report.error}), 'error');
    }

    const tabs = el('div', 'tabs');
    report.statements.forEach((statement, position) => {
        const tab = el('div', 'tab' + (position === state.tab ? ' active' : '')
            + (statement.error ? ' failed' : ''), tabTitle(statement, position));
        tab.addEventListener('click', () => {
            state.tab = position;
            renderReport(report);
        });
        tabs.appendChild(tab);
    });
    results.appendChild(tabs);

    const body = el('div', 'table-wrap');
    results.appendChild(body);
    renderStatement(body, report, state.tab);
}

function tabTitle(statement, position) {
    const index = position + 1;
    if (statement.error) {
        return t('exec.tabFailed', {index});
    }
    if (statement.columns) {
        return t('exec.tabRows', {index, count: statement.rows.length});
    }
    return t('exec.tabUpdated', {index, count: statement.updateCount});
}

function renderStatement(container, report, position) {
    const statement = report.statements[position];
    if (statement.error) {
        container.appendChild(el('div', 'error-box',
            t('exec.failed', {n: statement.index + 1, error: statement.error})));
        return;
    }
    if (!statement.columns) {
        container.appendChild(el('div', 'info-box', t('exec.affected', {n: statement.updateCount})));
        return;
    }

    const bar = el('div', 'result-bar');
    bar.appendChild(el('span', '', t('exec.rows', {n: statement.rows.length})
        + (statement.truncated ? t('exec.truncated', {max: state.maxRows}) : '')));
    bar.appendChild(el('div', 'spacer'));
    const exportButton = el('button', '', t('exec.exportCsv'));
    exportButton.type = 'button';
    exportButton.title = t('exec.exportTitle');
    exportButton.addEventListener('click', () => {
        // 下载不会离开页面：响应带 Content-Disposition: attachment。
        window.location.href = '/api/export?resultId=' + encodeURIComponent(report.resultId)
            + '&index=' + position;
    });
    bar.appendChild(exportButton);
    container.appendChild(bar);

    const table = el('table');
    const head = el('thead');
    const headRow = el('tr');
    for (const column of statement.columns) {
        headRow.appendChild(el('th', '', column));
    }
    head.appendChild(headRow);
    table.appendChild(head);

    const body = el('tbody');
    table.appendChild(body);
    container.appendChild(table);

    const note = el('div', 'note');
    const noteText = el('span', '');
    note.appendChild(noteText);
    const more = el('button', 'link', '');
    more.type = 'button';
    more.addEventListener('click', () => renderChunk(CHUNK_ROWS));
    note.appendChild(more);
    container.appendChild(note);

    let shown = 0;

    function renderChunk(count) {
        const end = Math.min(statement.rows.length, shown + count);
        for (let rowIndex = shown; rowIndex < end; rowIndex++) {
            const row = el('tr');
            for (const cell of statement.rows[rowIndex]) {
                if (cell === null) {
                    row.appendChild(el('td', 'null', 'NULL'));
                } else {
                    row.appendChild(el('td', '', cell));
                }
            }
            body.appendChild(row);
        }
        shown = end;
        updateNote();
    }

    function updateNote() {
        const parts = [t('exec.shown', {shown, total: statement.rows.length})];
        if (statement.truncated) {
            parts.push(t('exec.previewLimit', {max: state.maxRows}));
        }
        parts.push(t('exec.exportNote'));
        noteText.textContent = parts.join(' · ');
        if (shown < statement.rows.length) {
            more.textContent = t('exec.more', {n: Math.min(CHUNK_ROWS, statement.rows.length - shown)});
            more.classList.remove('hidden');
        } else {
            more.classList.add('hidden');
        }
    }

    renderChunk(INITIAL_ROWS);
}

// ------------------------------------------------------------------ 历史

async function loadHistory() {
    const data = await api('/api/history');
    const list = $('history-list');
    list.textContent = '';
    if (!data.entries.length) {
        list.appendChild(el('li', 'empty-item', t('history.empty')));
        return;
    }
    for (const entry of data.entries) {
        const item = el('li', 'history-item' + (entry.ok ? '' : ' failed'));
        item.appendChild(el('div', 'history-head',
            formatTime(entry.at) + ' · ' + (entry.profileName || '')));
        item.appendChild(el('div', 'history-sql', firstLine(entry.sql)));
        item.appendChild(el('div', 'history-foot',
            (entry.ok ? entry.summary : entry.error) + ' · ' + entry.elapsedMs + ' ms'));
        item.title = entry.sql;
        item.addEventListener('click', () => loadHistorySql(entry));
        list.appendChild(item);
    }
}

function loadHistorySql(entry) {
    const editor = $('editor');
    if (editor.value.trim() && editor.value !== entry.sql) {
        if (!confirm(t('history.replaceConfirm'))) {
            return;
        }
    }
    editor.value = entry.sql || '';
    editor.focus();
    setMessage(t('history.loaded', {time: formatTime(entry.at)}), 'ok');
}

async function clearHistory() {
    if (!confirm(t('history.clearConfirm'))) {
        return;
    }
    try {
        await api('/api/history', {method: 'DELETE'});
        await loadHistory();
        setMessage(t('history.cleared'), 'ok');
    } catch (error) {
        setMessage(error.message, 'error');
    }
}

function firstLine(sql) {
    if (!sql) {
        return '';
    }
    const lines = sql.split(/\r?\n/);
    for (const line of lines) {
        const text = line.trim();
        if (text) {
            return text.length > 120 ? text.slice(0, 120) + '…' : text;
        }
    }
    return '';
}

function formatTime(at) {
    if (!at) {
        return '';
    }
    const date = new Date(at);
    const pad = (value) => String(value).padStart(2, '0');
    const time = pad(date.getHours()) + ':' + pad(date.getMinutes()) + ':' + pad(date.getSeconds());
    const today = new Date();
    if (date.toDateString() === today.toDateString()) {
        return time;
    }
    return (date.getMonth() + 1) + '-' + date.getDate() + ' ' + time;
}

// ------------------------------------------------------------------ 批量 DDL

let ddlScopes = null;

function renderDdlScopes() {
    const select = $('ddl-scope');
    const previous = select.value;
    select.textContent = '';
    for (const scope of ddlScopes || []) {
        const option = el('option', '',
            scope.value + (scope.sharded
                ? t('ddl.scopeSharded')
                : t('ddl.scopeSingle', {dbs: scope.databases.join('/')})));
        option.value = scope.value;
        select.appendChild(option);
    }
    if (previous) {
        select.value = previous;
    }
}

function renderDdlTarget() {
    const profile = selectedProfile();
    $('ddl-target').textContent = profile
        ? t('ddl.target', {name: profile.name, url: profile.url})
        : '';
}

async function openDdlDialog() {
    const profile = selectedProfile();
    if (!profile) {
        setMessage(t('ddl.needProfile'), 'error');
        return;
    }
    renderDdlTarget();
    $('ddl-plan-out').textContent = '';
    $('ddl-result').textContent = '';
    if (!ddlScopes) {
        try {
            const data = await api('/api/ddl/scopes');
            ddlScopes = data.scopes || [];
            renderDdlScopes();
        } catch (error) {
            setMessage(error.message, 'error');
            return;
        }
    }
    $('ddl-dialog').showModal();
}

function ddlQuery(profile) {
    return '?id=' + encodeURIComponent(profile.id)
        + '&scope=' + encodeURIComponent($('ddl-scope').value)
        + '&appScopes=' + encodeURIComponent($('ddl-app-scopes').value.trim());
}

async function previewDdlPlan() {
    const profile = selectedProfile();
    try {
        const plan = await api('/api/ddl/plan' + ddlQuery(profile), {method: 'POST'});
        $('ddl-plan-out').textContent = plan.lines.join('\n');
        return plan;
    } catch (error) {
        $('ddl-plan-out').textContent = t('ddl.previewFailed', {error: error.message});
        return null;
    }
}

async function runDdl() {
    const profile = selectedProfile();
    const sql = $('ddl-sql').value;
    if (!sql.trim()) {
        $('ddl-result').textContent = t('ddl.emptyScript');
        return;
    }
    const plan = await previewDdlPlan();
    if (!plan) {
        return;
    }
    if (!confirm(t('ddl.confirm', {n: plan.databases}))) {
        return;
    }
    $('ddl-run').disabled = true;
    $('ddl-result').textContent = t('ddl.running');
    try {
        const report = await api('/api/ddl/run' + ddlQuery(profile), {
            method: 'POST',
            headers: {'Content-Type': 'text/plain; charset=utf-8'},
            body: sql,
        });
        $('ddl-result').textContent = report.lines.join('\n');
        setMessage(report.summary, report.ok ? 'ok' : 'error');
    } catch (error) {
        $('ddl-result').textContent = t('ddl.failed', {error: error.message});
        setMessage(error.message, 'error');
    } finally {
        $('ddl-run').disabled = false;
    }
}

// ------------------------------------------------------------------ 事件绑定

function bindLocale() {
    const select = $('locale-select');
    select.value = window.SqlConsoleI18n.getLocale();
    select.addEventListener('change', () => window.SqlConsoleI18n.setLocale(select.value));
    // 静态文案由 apply() 处理；这里重绘动态区域（列表、状态、结果、DDL 计划范围）。
    document.addEventListener('sql-console:locale', () => {
        renderProfiles();
        renderProfileActions();
        renderStatus();
        if (ddlScopes) {
            renderDdlScopes();
        }
        if ($('ddl-dialog').open) {
            renderDdlTarget();
        }
        if (state.report) {
            renderReport(state.report);
        }
        loadHistory().catch(() => {
            // 历史列表只是辅助信息：语言切换时拉不到就保持现状。
        });
    });
}

function bindEvents() {
    $('new-profile').addEventListener('click', () => openDialog(null));
    $('profile-form').addEventListener('submit', saveProfile);
    $('cancel-profile').addEventListener('click', () => $('profile-dialog').close());
    $('delete-profile').addEventListener('click', deleteProfile);
    $('run').addEventListener('click', () => execute(false));
    $('run-selection').addEventListener('click', () => execute(true));
    $('clear-history').addEventListener('click', clearHistory);
    $('open-ddl').addEventListener('click', openDdlDialog);
    $('ddl-plan').addEventListener('click', previewDdlPlan);
    $('ddl-run').addEventListener('click', runDdl);
    $('ddl-close').addEventListener('click', () => $('ddl-dialog').close());
    $('ddl-from-editor').addEventListener('click', () => {
        $('ddl-sql').value = $('editor').value;
    });

    const editor = $('editor');
    editor.addEventListener('keydown', (event) => {
        if ((event.ctrlKey || event.metaKey) && event.key === 'Enter') {
            event.preventDefault();
            execute(true);
            return;
        }
        if (event.key === 'Tab') {
            event.preventDefault();
            const start = editor.selectionStart;
            const end = editor.selectionEnd;
            editor.value = editor.value.slice(0, start) + '  ' + editor.value.slice(end);
            editor.selectionStart = editor.selectionEnd = start + 2;
        }
    });
}

async function init() {
    window.SqlConsoleI18n.apply();
    bindLocale();
    bindEvents();
    try {
        await loadProfiles();
        await loadHistory();
    } catch (error) {
        setMessage(error.message, 'error');
    }
}

init();
