'use strict';

/**
 * SQL 控制台的多语言（zh / en）。
 *
 * <p>定位：静态文案由 index.html 上的 data-i18n 属性驱动，动态文案由 sql-console.js
 * 通过 {@code SqlConsoleI18n.t(key, params)} 取。默认中文，选择存 localStorage。
 *
 * <p>为什么是普通脚本而不是 ES module：这个页面由本地 HTTP 服务按固定路径直出，
 * sql-console.js 也是普通脚本；多一个 module 会引入加载顺序与 MIME 的额外约束。
 * 读取顺序：本文件必须在 sql-console.js 之前加载（index.html 已按此顺序）。
 *
 * <p>默认文案仍是中文：服务端用例 SqlConsoleServerTest 断言首页含「SQL 控制台」，
 * 并且禁用 JS 时页面也要可读，所以 HTML 里的原文就是中文，apply() 只是把它换成
 * 当前语言（中文时是同一个串）。
 */
(function () {
    var STORAGE_KEY = 'sql-console.locale';

    var zh = {
        'app.brand': 'SQL 控制台',
        'app.shortcutHint': 'Ctrl+Enter 执行',
        'app.language': '语言',

        'profiles.title': '连接',
        'profiles.new': '+ 新建',
        'profiles.empty': '还没有连接配置，点「+ 新建」。',
        'profiles.connected': '已连接 · {db}',
        'profiles.defaultDb': '(默认库)',
        'profiles.disconnect': '断开',
        'profiles.connect': '连接',
        'profiles.edit': '编辑',
        'profiles.connectedMessage': '已连接：{db}{server}',
        'profiles.disconnected': '已断开',
        'profiles.saved': '已保存：{name}',
        'profiles.deleted': '已删除',
        'profiles.deleteConfirm': '删除连接「{name}」？',
        'profiles.connecting': '连接中…',
        'profiles.needProfile': '先在左侧选择或新建一个连接',

        'history.title': '历史',
        'history.clear': '清空',
        'history.empty': '还没有执行历史。',
        'history.replaceConfirm': '用这条历史替换当前编辑内容？',
        'history.loaded': '已载入历史（{time}）',
        'history.clearConfirm': '清空全部执行历史？',
        'history.cleared': '历史已清空',

        'editor.placeholder': '在这里输入 SQL；Ctrl+Enter 执行（有选中内容时只执行选中的部分）。',

        'toolbar.run': '执行',
        'toolbar.runSelection': '执行选中',
        'toolbar.ddl': '批量 DDL…',
        'results.empty': '执行结果会显示在这里。',

        'profile.dialogNew': '新建连接',
        'profile.dialogEdit': '编辑连接',
        'profile.name': '名称',
        'profile.namePlaceholder': '留空则用 host:port/db',
        'profile.url': 'URL',
        'profile.user': '账号',
        'profile.password': '口令',
        'profile.passwordPlaceholder': '（可空）',
        'profile.passwordKeep': '留空 = 保持原口令',
        'profile.driver': '驱动类名（可选）',
        'profile.driverPlaceholder': '留空 = 按 URL 自动选；MySQL 原生驱动填 com.mysql.cj.jdbc.Driver',
        'profile.remember': '记住口令（明文保存在本机状态目录）',
        'profile.delete': '删除',
        'profile.cancel': '取消',
        'profile.save': '保存',

        'exec.empty': 'SQL 为空',
        'exec.running': '执行中…',
        'exec.noResult': '没有结果。',
        'exec.summary': '{count} 条语句 · {ms} ms',
        'exec.database': ' · 库 {db}',
        'exec.failed': '第 {n} 条失败：{error}',
        'exec.tabFailed': '语句 {index} · 失败',
        'exec.tabRows': '结果 {index} · {count} 行',
        'exec.tabUpdated': '语句 {index} · 影响 {count} 行',
        'exec.affected': '影响行数：{n}',
        'exec.rows': '{n} 行',
        'exec.truncated': '（预览上限 {max} 行，已截断）',
        'exec.exportCsv': '导出全部 CSV',
        'exec.exportTitle': '重新执行这条查询，把全部行流式写成 CSV（不受预览上限限制）',
        'exec.shown': '已显示 {shown} / 共 {total} 行',
        'exec.previewLimit': '预览只取回前 {max} 行',
        'exec.exportNote': '「导出全部 CSV」会重新执行该查询，写入全部行',
        'exec.more': '再显示 {n} 行',

        'ddl.title': '批量改结构（DDL）',
        'ddl.hint': '分片范围（user / zone / all）的连接必须指向<b>资源库</b>；单库范围指向目标实例。DDL 隐式提交、<b>无法回滚</b>；单库失败即停，修好后整批重跑（脚本必须幂等）。',
        'ddl.scope': '作用范围',
        'ddl.appScopes': 'AppScopes（可选）',
        'ddl.appScopesPlaceholder': 'a/b 或 a,b；只对分片范围生效',
        'ddl.preview': '预览计划',
        'ddl.fromEditor': '从编辑器带入脚本',
        'ddl.close': '关闭',
        'ddl.script': '脚本（幂等 DDL；分片范围不能写 USE）',
        'ddl.run': '执行到计划中的全部库',
        'ddl.needProfile': '先在左侧选择一个连接',
        'ddl.target': '目标连接：{name} · {url}',
        'ddl.scopeSharded': '（分片）',
        'ddl.scopeSingle': '（单库：{dbs}）',
        'ddl.previewFailed': '预览失败：{error}',
        'ddl.emptyScript': '脚本为空',
        'ddl.confirm': '将对 {n} 个库执行 DDL，DDL 无法回滚。继续？',
        'ddl.running': '执行中…',
        'ddl.failed': '执行失败：{error}',
    };

    var en = {
        'app.brand': 'SQL Console',
        'app.shortcutHint': 'Ctrl+Enter to run',
        'app.language': 'Language',

        'profiles.title': 'Connections',
        'profiles.new': '+ New',
        'profiles.empty': 'No connection profiles yet; click "+ New".',
        'profiles.connected': 'Connected · {db}',
        'profiles.defaultDb': '(default database)',
        'profiles.disconnect': 'Disconnect',
        'profiles.connect': 'Connect',
        'profiles.edit': 'Edit',
        'profiles.connectedMessage': 'Connected: {db}{server}',
        'profiles.disconnected': 'Disconnected',
        'profiles.saved': 'Saved: {name}',
        'profiles.deleted': 'Deleted',
        'profiles.deleteConfirm': 'Delete connection "{name}"?',
        'profiles.connecting': 'Connecting…',
        'profiles.needProfile': 'Select or create a connection on the left first',

        'history.title': 'History',
        'history.clear': 'Clear',
        'history.empty': 'No execution history yet.',
        'history.replaceConfirm': 'Replace the current editor content with this history entry?',
        'history.loaded': 'History loaded ({time})',
        'history.clearConfirm': 'Clear all execution history?',
        'history.cleared': 'History cleared',

        'editor.placeholder': 'Type SQL here; Ctrl+Enter to run (runs only the selection when text is selected).',

        'toolbar.run': 'Run',
        'toolbar.runSelection': 'Run Selection',
        'toolbar.ddl': 'Batch DDL…',
        'results.empty': 'Results will be shown here.',

        'profile.dialogNew': 'New Connection',
        'profile.dialogEdit': 'Edit Connection',
        'profile.name': 'Name',
        'profile.namePlaceholder': 'Empty means host:port/db',
        'profile.url': 'URL',
        'profile.user': 'User',
        'profile.password': 'Password',
        'profile.passwordPlaceholder': '(optional)',
        'profile.passwordKeep': 'Empty keeps the current password',
        'profile.driver': 'Driver class (optional)',
        'profile.driverPlaceholder': 'Empty = chosen from the URL; for the native MySQL driver use com.mysql.cj.jdbc.Driver',
        'profile.remember': 'Remember password (stored in plain text in the local state directory)',
        'profile.delete': 'Delete',
        'profile.cancel': 'Cancel',
        'profile.save': 'Save',

        'exec.empty': 'SQL is empty',
        'exec.running': 'Running…',
        'exec.noResult': 'No results.',
        'exec.summary': '{count} statements · {ms} ms',
        'exec.database': ' · database {db}',
        'exec.failed': 'Statement {n} failed: {error}',
        'exec.tabFailed': 'Statement {index} · failed',
        'exec.tabRows': 'Result {index} · {count} rows',
        'exec.tabUpdated': 'Statement {index} · {count} rows affected',
        'exec.affected': 'Rows affected: {n}',
        'exec.rows': '{n} rows',
        'exec.truncated': ' (preview limited to {max} rows, truncated)',
        'exec.exportCsv': 'Export all as CSV',
        'exec.exportTitle': 'Re-run this query and stream all rows to CSV (not limited by the preview cap)',
        'exec.shown': 'Showing {shown} of {total} rows',
        'exec.previewLimit': 'Preview fetched only the first {max} rows',
        'exec.exportNote': '"Export all as CSV" re-runs the query and writes all rows',
        'exec.more': 'Show {n} more rows',

        'ddl.title': 'Batch Schema Changes (DDL)',
        'ddl.hint': 'Connections in a sharded scope (user / zone / all) must point to the <b>resource database</b>; single-database scope points to the target instance. DDL commits implicitly and <b>cannot be rolled back</b>; it stops at the first failing database, so fix it and rerun the whole batch (the script must be idempotent).',
        'ddl.scope': 'Scope',
        'ddl.appScopes': 'AppScopes (optional)',
        'ddl.appScopesPlaceholder': 'a/b or a,b; only applies to sharded scopes',
        'ddl.preview': 'Preview Plan',
        'ddl.fromEditor': 'Load Script from Editor',
        'ddl.close': 'Close',
        'ddl.script': 'Script (idempotent DDL; USE is not allowed in a sharded scope)',
        'ddl.run': 'Run on All Databases in the Plan',
        'ddl.needProfile': 'Select a connection on the left first',
        'ddl.target': 'Target connection: {name} · {url}',
        'ddl.scopeSharded': ' (sharded)',
        'ddl.scopeSingle': ' (single: {dbs})',
        'ddl.previewFailed': 'Preview failed: {error}',
        'ddl.emptyScript': 'Script is empty',
        'ddl.confirm': 'DDL will run on {n} databases and cannot be rolled back. Continue?',
        'ddl.running': 'Running…',
        'ddl.failed': 'Execution failed: {error}',
    };

    var messages = {zh: zh, en: en};

    function readStored() {
        try {
            return localStorage.getItem(STORAGE_KEY) === 'en' ? 'en' : 'zh';
        } catch (e) {
            return 'zh';
        }
    }

    var locale = readStored();

    function t(key, params) {
        var dict = messages[locale] || zh;
        var text = Object.prototype.hasOwnProperty.call(dict, key) ? dict[key] : (zh[key] || key);
        if (params) {
            Object.keys(params).forEach(function (name) {
                text = text.split('{' + name + '}').join(String(params[name]));
            });
        }
        return text;
    }

    /** 把当前语言应用到带 data-i18n / data-i18n-html / data-i18n-placeholder / data-i18n-title 的节点。 */
    function apply(root) {
        var scope = root || document;
        scope.querySelectorAll('[data-i18n]').forEach(function (node) {
            node.textContent = t(node.getAttribute('data-i18n'));
        });
        scope.querySelectorAll('[data-i18n-html]').forEach(function (node) {
            node.innerHTML = t(node.getAttribute('data-i18n-html'));
        });
        scope.querySelectorAll('[data-i18n-placeholder]').forEach(function (node) {
            node.placeholder = t(node.getAttribute('data-i18n-placeholder'));
        });
        scope.querySelectorAll('[data-i18n-title]').forEach(function (node) {
            node.title = t(node.getAttribute('data-i18n-title'));
        });
        if (document.documentElement) {
            document.documentElement.lang = locale === 'en' ? 'en' : 'zh-CN';
        }
    }

    function getLocale() {
        return locale;
    }

    function setLocale(value) {
        locale = value === 'en' ? 'en' : 'zh';
        try {
            localStorage.setItem(STORAGE_KEY, locale);
        } catch (e) {
            // 隐私模式：只影响下次打开。
        }
        apply();
        // 动态区域（列表、结果、状态）由 sql-console.js 监听这个事件重绘。
        document.dispatchEvent(new CustomEvent('sql-console:locale', {detail: locale}));
    }

    window.SqlConsoleI18n = {
        t: t,
        apply: apply,
        setLocale: setLocale,
        getLocale: getLocale,
    };
})();
