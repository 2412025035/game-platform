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
        list.appendChild(el('li', 'empty-item', '还没有连接配置，点「+ 新建」。'));
        return;
    }
    for (const profile of state.profiles) {
        const item = el('li', 'profile' + (profile.id === state.selectedId ? ' active' : ''));
        const title = el('div', 'profile-name');
        title.appendChild(el('span', 'dot' + (profile.connected ? ' on' : '')));
        title.appendChild(document.createTextNode(profile.name || profile.url));
        item.appendChild(title);
        item.appendChild(el('div', 'profile-sub',
            profile.connected ? ('已连接 · ' + (profile.database || '(默认库)')) : profile.url));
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
        box.appendChild(actionButton('断开', () => disconnectProfile(profile.id)));
    } else {
        box.appendChild(actionButton('连接', () => connectProfile(profile.id), 'primary'));
    }
    box.appendChild(actionButton('编辑', () => openDialog(profile)));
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
        status.textContent = '未连接';
        status.className = 'status';
        return;
    }
    if (profile.connected) {
        status.textContent = '已连接 · ' + (profile.database || '(默认库)') + ' · ' + profile.name;
        status.className = 'status on';
    } else {
        status.textContent = '未连接 · ' + profile.name;
        status.className = 'status';
    }
}

function openDialog(profile) {
    const dialog = $('profile-dialog');
    $('dialog-title').textContent = profile ? '编辑连接' : '新建连接';
    $('f-name').value = profile ? profile.name : '';
    $('f-url').value = profile ? profile.url : 'jdbc:mariadb://127.0.0.1:3306/';
    $('f-user').value = profile ? profile.user : '';
    $('f-password').value = '';
    $('f-password').placeholder = profile ? '留空 = 保持原口令' : '（可空）';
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
        setMessage('已保存：' + (data.profile.name || data.profile.url), 'ok');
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
    if (!confirm('删除连接「' + (profile ? profile.name : id) + '」？')) {
        return;
    }
    try {
        await api('/api/profiles?id=' + encodeURIComponent(id), {method: 'DELETE'});
        dialog.close();
        if (state.selectedId === id) {
            state.selectedId = '';
        }
        await loadProfiles();
        setMessage('已删除', 'ok');
    } catch (error) {
        setMessage(error.message, 'error');
    }
}

async function connectProfile(id) {
    setMessage('连接中…', '');
    try {
        const data = await api('/api/connect?id=' + encodeURIComponent(id), {method: 'POST'});
        setMessage('已连接：' + (data.database || '(默认库)') + (data.server ? ' · ' + data.server : ''), 'ok');
        await loadProfiles();
    } catch (error) {
        setMessage(error.message, 'error');
    }
}

async function disconnectProfile(id) {
    try {
        await api('/api/disconnect?id=' + encodeURIComponent(id), {method: 'POST'});
        await loadProfiles();
        setMessage('已断开', 'ok');
    } catch (error) {
        setMessage(error.message, 'error');
    }
}

// ------------------------------------------------------------------ 执行

async function execute(selectionOnly) {
    const profile = selectedProfile();
    if (!profile) {
        setMessage('先在左侧选择或新建一个连接', 'error');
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
        setMessage('SQL 为空', 'error');
        return;
    }

    $('run').disabled = true;
    $('run-selection').disabled = true;
    setMessage('执行中…', '');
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
        results.appendChild(el('div', 'empty', '没有结果。'));
        return;
    }

    const summary = report.statements.length + ' 条语句 · ' + report.elapsedMs + ' ms'
        + (report.database ? ' · 库 ' + report.database : '');
    if (report.ok) {
        setMessage(summary, 'ok');
    } else {
        setMessage('第 ' + (report.failedIndex + 1) + ' 条失败：' + report.error, 'error');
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
    const number = position + 1;
    if (statement.error) {
        return '语句 ' + number + ' · 失败';
    }
    if (statement.columns) {
        return '结果 ' + number + ' · ' + statement.rows.length + ' 行';
    }
    return '语句 ' + number + ' · 影响 ' + statement.updateCount + ' 行';
}

function renderStatement(container, report, position) {
    const statement = report.statements[position];
    if (statement.error) {
        container.appendChild(el('div', 'error-box',
            '第 ' + (statement.index + 1) + ' 条失败：' + statement.error));
        return;
    }
    if (!statement.columns) {
        container.appendChild(el('div', 'info-box', '影响行数：' + statement.updateCount));
        return;
    }

    const bar = el('div', 'result-bar');
    bar.appendChild(el('span', '', statement.rows.length + ' 行'
        + (statement.truncated ? '（预览上限 ' + state.maxRows + ' 行，已截断）' : '')));
    bar.appendChild(el('div', 'spacer'));
    const exportButton = el('button', '', '导出全部 CSV');
    exportButton.type = 'button';
    exportButton.title = '重新执行这条查询，把全部行流式写成 CSV（不受预览上限限制）';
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
        const parts = ['已显示 ' + shown + ' / 共 ' + statement.rows.length + ' 行'];
        if (statement.truncated) {
            parts.push('预览只取回前 ' + state.maxRows + ' 行');
        }
        parts.push('「导出全部 CSV」会重新执行该查询，写入全部行');
        noteText.textContent = parts.join(' · ');
        if (shown < statement.rows.length) {
            more.textContent = '再显示 ' + Math.min(CHUNK_ROWS, statement.rows.length - shown) + ' 行';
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
        list.appendChild(el('li', 'empty-item', '还没有执行历史。'));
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
        if (!confirm('用这条历史替换当前编辑内容？')) {
            return;
        }
    }
    editor.value = entry.sql || '';
    editor.focus();
    setMessage('已载入历史（' + formatTime(entry.at) + '）', 'ok');
}

async function clearHistory() {
    if (!confirm('清空全部执行历史？')) {
        return;
    }
    try {
        await api('/api/history', {method: 'DELETE'});
        await loadHistory();
        setMessage('历史已清空', 'ok');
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

let ddlScopesLoaded = false;

async function openDdlDialog() {
    const profile = selectedProfile();
    if (!profile) {
        setMessage('先在左侧选择一个连接', 'error');
        return;
    }
    $('ddl-target').textContent = '目标连接：' + profile.name + ' · ' + profile.url;
    $('ddl-plan-out').textContent = '';
    $('ddl-result').textContent = '';
    if (!ddlScopesLoaded) {
        try {
            const data = await api('/api/ddl/scopes');
            const select = $('ddl-scope');
            select.textContent = '';
            for (const scope of data.scopes) {
                const option = el('option', '',
                    scope.value + (scope.sharded
                        ? '（分片）'
                        : '（单库：' + scope.databases.join('/') + '）'));
                option.value = scope.value;
                select.appendChild(option);
            }
            ddlScopesLoaded = true;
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
        $('ddl-plan-out').textContent = '预览失败：' + error.message;
        return null;
    }
}

async function runDdl() {
    const profile = selectedProfile();
    const sql = $('ddl-sql').value;
    if (!sql.trim()) {
        $('ddl-result').textContent = '脚本为空';
        return;
    }
    const plan = await previewDdlPlan();
    if (!plan) {
        return;
    }
    if (!confirm('将对 ' + plan.databases + ' 个库执行 DDL，DDL 无法回滚。继续？')) {
        return;
    }
    $('ddl-run').disabled = true;
    $('ddl-result').textContent = '执行中…';
    try {
        const report = await api('/api/ddl/run' + ddlQuery(profile), {
            method: 'POST',
            headers: {'Content-Type': 'text/plain; charset=utf-8'},
            body: sql,
        });
        $('ddl-result').textContent = report.lines.join('\n');
        setMessage(report.summary, report.ok ? 'ok' : 'error');
    } catch (error) {
        $('ddl-result').textContent = '执行失败：' + error.message;
        setMessage(error.message, 'error');
    } finally {
        $('ddl-run').disabled = false;
    }
}

// ------------------------------------------------------------------ 事件绑定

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
    bindEvents();
    try {
        await loadProfiles();
        await loadHistory();
    } catch (error) {
        setMessage(error.message, 'error');
    }
}

init();
