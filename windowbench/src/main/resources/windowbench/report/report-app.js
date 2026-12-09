/*
 * windowbench 报告应用（Vue 3 全局构建，内联到 report.html）。
 *
 * 为什么用 Vue：报告的区块多、条件多（卡片/表/词典/趋势），用组件表达比字符串拼接清楚。
 * 为什么不引 Element Plus：报告只需要卡片、表格、目录这几块，组件库会带进几百 KB 与
 * 一整套与报告无关的交互；这里的组件都是几十行的模板。
 *
 * 数据来源：HTML 里 <script type="application/json" id="wb-data"> 的内联 JSON（由 Java 生成）。
 * 语言：zh / en，切换只改响应式状态；选择存 localStorage。
 * 主题：auto / light / dark；auto 在加载时按 prefers-color-scheme 解析成具体值。
 */
(function () {
    'use strict';

    var DATA = JSON.parse(document.getElementById('wb-data').textContent);
    var LANG_KEY = 'windowbench.report.lang';
    var THEME_KEY = 'windowbench.report.theme';

    function read(key, allowed, fallback) {
        try {
            var value = localStorage.getItem(key);
            return allowed.indexOf(value) >= 0 ? value : fallback;
        } catch (e) {
            return fallback;
        }
    }

    function write(key, value) {
        try {
            localStorage.setItem(key, value);
        } catch (e) {
            // 隐私模式：只影响下次打开。
        }
    }

    function initialLang() {
        // ?lang=en 用于分享 / 截图：不依赖浏览器里的历史选择。
        try {
            var fromQuery = new URLSearchParams(window.location.search).get('lang');
            if (fromQuery === 'en' || fromQuery === 'zh') {
                return fromQuery;
            }
        } catch (e) {
            // 老浏览器没有 URLSearchParams：退回本地选择。
        }
        return read(LANG_KEY, ['zh', 'en'], 'zh');
    }

    var lang = Vue.ref(initialLang());
    var themeMode = Vue.ref(read(THEME_KEY, ['auto', 'light', 'dark'], 'auto'));

    var UI = {
        zh: {
            title: 'windowbench 压测报告',
            command: '命令', started: '开始于', generated: '生成于',
            overview: '概览', meta: '运行元信息', actor: '逐档位结果', detailed: '详细结果',
            conclusion: '结论', preconditions: '适用前提与已知局限', steps: '流程事件',
            glossary: '指标词典', trend: '跨运行趋势',
            metaHint: '元信息回答了“这份数字是在哪台机器、什么参数、什么版本、什么日志设施下拿到的” —— 脱离它，跨运行对比没有意义。',
            actorHint: '列名可点，跳到文末指标词典。表格按“提交顺序”排列；同一档位在 results.tsv 里各占一行，便于排序与画曲线。',
            detailedHint: '下面几段是压测端与服务端给出的原始排版结果（保留原样），字段含义见文末词典。',
            conclusionHint: '这一节与结论同等重要：数字脱离前提就会被误用（例如“推荐窗口 N”只在“下游能承接同等在途请求”时才成立）。',
            stepsHint: '来自 steps.tsv：阶段、停顿、每次 run 的开始与断言结果。它的用途是复盘“第 3 步停顿了 10 秒之后数字才好”这类因果关系。',
            glossaryHint: '每个指标三件事：是什么（怎么测出来的）、怎么读、以及最容易误读的地方。表头的列名链接都指到这里。',
            trendHint: '只统计与本次运行同档位、同负载的行 —— 换负载（模拟↔真实业务）或换档位之后的数字不可与本次直接比较。峰值直接取自 history.tsv 的原值（两位小数），不做二次四舍五入。',
            trendActor: '同档位 + 同负载：每次运行的峰值',
            trendRecent: '最近 {n} 行',
            colTime: '时间', colKind: '类型', colLabel: '标签', colDetail: '详情',
            colMetric: '指标', colName: '中文名', colMeaning: '是什么', colHow: '怎么读 / 易误读',
            footer1: '由 windowbench 生成 · 命令 {cmd} · 同目录还有 meta.txt（运行元信息）、report.txt（完整控制台输出）、results.tsv / steps.tsv（机器可读留底）、conclusion.txt（结论）。',
            footer2: '本文件自包含（内联样式、内联脚本、无外部资源），可直接归档或拷给别人查看。',
            backTop: '回到顶部',
            langLabel: '语言',
            themeLabel: '主题',
            themeAuto: '跟随系统', themeLight: '浅色', themeDark: '深色'
        },
        en: {
            title: 'windowbench Benchmark Report',
            command: 'Command', started: 'started at', generated: 'generated at',
            overview: 'Overview', meta: 'Run Metadata', actor: 'Per-profile Results', detailed: 'Detailed Results',
            conclusion: 'Conclusion', preconditions: 'Preconditions and Known Limitations', steps: 'Process Events',
            glossary: 'Metric Glossary', trend: 'Cross-run Trend',
            metaHint: 'Metadata answers which machine, which parameters, which build and which logging setup produced these numbers — without it, cross-run comparisons are meaningless.',
            actorHint: 'Column names link to the metric glossary at the end. Rows keep submission order; each profile occupies its own row in results.tsv for sorting and charting.',
            detailedHint: 'The blocks below are the raw, layout-preserving results produced by the benchmark and the server. Field meanings are in the glossary at the end.',
            conclusionHint: 'This section matters as much as the conclusion: numbers without their preconditions get misused (e.g. a recommended window only holds when downstream can absorb the same in-flight requests).',
            stepsHint: 'From steps.tsv: phases, pauses, the start of each run and assertion results. It is for reconstructing causality such as “numbers only improved after the 10s pause in step 3”.',
            glossaryHint: 'Every metric answers three things: what it is (how it is measured), how to read it, and where it is most often misread. Column headers link here.',
            trendHint: 'Only rows with the same profile and same load as this run are counted — numbers after switching load (simulated vs. real) or profile are not comparable. Peaks come straight from history.tsv (two decimals) without re-rounding.',
            trendActor: 'Same profile + same load: peak per run',
            trendRecent: 'last {n} rows',
            colTime: 'Time', colKind: 'Kind', colLabel: 'Label', colDetail: 'Detail',
            colMetric: 'Metric', colName: 'Name', colMeaning: 'What it is', colHow: 'How to read / common misreads',
            footer1: 'Generated by windowbench · command {cmd} · the same directory also holds meta.txt (run metadata), report.txt (full console output), results.tsv / steps.tsv (machine-readable records) and conclusion.txt (conclusion).',
            footer2: 'This file is self-contained (inline styles, inline script, no external resources) and can be archived or handed to others as-is.',
            backTop: 'Back to top',
            langLabel: 'Language',
            themeLabel: 'Theme',
            themeAuto: 'Follow system', themeLight: 'Light', themeDark: 'Dark'
        }
    };

    function t(obj) {
        if (obj === null || obj === undefined) {
            return '';
        }
        if (typeof obj === 'string') {
            return obj;
        }
        return obj[lang.value] || obj.zh || '';
    }

    function uiText(key, params) {
        var dict = UI[lang.value] || UI.zh;
        var text = Object.prototype.hasOwnProperty.call(dict, key) ? dict[key] : key;
        if (params) {
            Object.keys(params).forEach(function (name) {
                text = text.split('{' + name + '}').join(String(params[name]));
            });
        }
        return text;
    }

    function resolveTheme(mode) {
        if (mode === 'light' || mode === 'dark') {
            return mode;
        }
        return window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches
            ? 'dark' : 'light';
    }

    function applyTheme(mode) {
        themeMode.value = mode;
        document.documentElement.setAttribute('data-theme', resolveTheme(mode));
        write(THEME_KEY, mode);
    }

    function applyLang(next) {
        lang.value = next === 'en' ? 'en' : 'zh';
        document.documentElement.setAttribute('data-lang', lang.value);
        document.documentElement.setAttribute('lang', lang.value === 'en' ? 'en' : 'zh-CN');
        document.title = (lang.value === 'en' ? 'windowbench report' : 'windowbench 压测报告')
            + ' - ' + DATA.command;
        write(LANG_KEY, lang.value);
    }

    var StatCard = {
        props: ['card'],
        template: '<div class="wb-card" :class="card.tone">'
            + '<div class="k">{{ $t(card.title) }}</div>'
            + '<div class="v">{{ $t(card.value) }}</div>'
            + '<div class="n">{{ $t(card.note) }}</div>'
            + '</div>'
    };

    var DataTable = {
        props: ['columns', 'rows'],
        template: '<div class="wb-table-wrap"><table>'
            + '<thead><tr>'
            + '<th v-for="(c, i) in columns" :key="i" :class="c.numeric ? \'num\' : \'\'" :title="c.tip ? $t(c.tip) : \'\'">'
            + '<a v-if="c.anchor" :href="\'#\' + c.anchor">{{ $t(c.label) }}</a>'
            + '<span v-else>{{ $t(c.label) }}</span>'
            + '</th>'
            + '</tr></thead>'
            + '<tbody><tr v-for="(row, ri) in rows" :key="ri">'
            + '<td v-for="(cell, ci) in row" :key="ci" :class="columns[ci] && columns[ci].numeric ? \'num\' : \'\'">{{ $t(cell) }}</td>'
            + '</tr></tbody>'
            + '</table></div>'
    };

    var App = {
        components: {StatCard: StatCard, DataTable: DataTable},
        data: function () {
            return {
                data: DATA,
                lang: lang,
                themeMode: themeMode,
                showTop: false
            };
        },
        computed: {
            sections: function () {
                var u = UI[lang.value] || UI.zh;
                var d = this.data;
                var out = [];
                if (d.cards && d.cards.length) { out.push({id: 'overview', title: u.overview}); }
                if (d.meta && d.meta.length) { out.push({id: 'meta', title: u.meta}); }
                if (d.actor) { out.push({id: 'actor', title: u.actor}); }
                if (d.texts && d.texts.length) { out.push({id: 'texts', title: u.detailed}); }
                if (d.conclusion || (d.preconditions && d.preconditions.length)) { out.push({id: 'conclusion', title: u.conclusion}); }
                if (d.steps && d.steps.length) { out.push({id: 'steps', title: u.steps}); }
                if (d.glossary && d.glossary.length) { out.push({id: 'glossary', title: u.glossary}); }
                if (d.trend) { out.push({id: 'trend', title: u.trend}); }
                return out;
            },
            themeIcon: function () {
                return this.themeMode === 'dark' ? '🌙' : (this.themeMode === 'light' ? '☀️' : '◐');
            },
            themeTitle: function () {
                return uiText('themeLabel') + ': ' + uiText(this.themeMode === 'auto' ? 'themeAuto'
                    : (this.themeMode === 'light' ? 'themeLight' : 'themeDark'));
            }
        },
        methods: {
            setLang: function (next) {
                applyLang(next);
            },
            cycleTheme: function () {
                var next = this.themeMode === 'auto' ? 'light' : (this.themeMode === 'light' ? 'dark' : 'auto');
                applyTheme(next);
            },
            scrollTop: function () {
                window.scrollTo({top: 0, behavior: 'smooth'});
            },
            onScroll: function () {
                this.showTop = window.scrollY > 360;
            }
        },
        mounted: function () {
            var self = this;
            window.addEventListener('scroll', function () { self.onScroll(); }, {passive: true});
            this.onScroll();
            if (window.matchMedia) {
                var query = window.matchMedia('(prefers-color-scheme: dark)');
                var onChange = function () {
                    if (themeMode.value === 'auto') {
                        document.documentElement.setAttribute('data-theme', resolveTheme('auto'));
                    }
                };
                if (query.addEventListener) {
                    query.addEventListener('change', onChange);
                } else if (query.addListener) {
                    query.addListener(onChange);
                }
            }
        },
        template: '<div>'
            + '<header class="wb-topbar"><div class="wb-topbar-inner">'
            + '<a class="wb-brand" href="#top"><span class="dot"></span>windowbench</a>'
            + '<span class="wb-crumb">{{ data.command }}</span>'
            + '<span class="wb-spacer"></span>'
            + '<div class="wb-seg" role="group" :aria-label="$ui(\'langLabel\')">'
            + '<button type="button" data-lang-btn="zh" :aria-pressed="String(lang === \'zh\')" @click="setLang(\'zh\')">中文</button>'
            + '<button type="button" data-lang-btn="en" :aria-pressed="String(lang === \'en\')" @click="setLang(\'en\')">EN</button>'
            + '</div>'
            + '<button type="button" class="wb-icon-btn" :title="themeTitle" :aria-label="themeTitle" @click="cycleTheme">{{ themeIcon }}</button>'
            + '</div></header>'

            + '<main class="wb-container" id="top">'
            + '<section class="wb-hero">'
            + '<h1>{{ $ui(\'title\') }}</h1>'
            + '<p class="sub">{{ $ui(\'command\') }} <code>{{ data.command }}</code> · {{ $ui(\'started\') }} {{ data.startedAt }} · {{ $ui(\'generated\') }} {{ data.generatedAt }}</p>'
            + '</section>'

            + '<nav class="wb-toc" v-if="sections.length">'
            + '<a v-for="s in sections" :key="s.id" :href="\'#\' + s.id">{{ s.title }}</a>'
            + '</nav>'

            + '<section class="wb-section" id="overview" v-if="data.cards && data.cards.length">'
            + '<h2>{{ $ui(\'overview\') }}</h2>'
            + '<div class="wb-cards"><stat-card v-for="(c, i) in data.cards" :key="i" :card="c"></stat-card></div>'
            + '</section>'

            + '<section class="wb-section" id="meta" v-if="data.meta && data.meta.length">'
            + '<h2>{{ $ui(\'meta\') }}</h2>'
            + '<pre>{{ data.meta.join(\'\\n\') }}</pre>'
            + '<p class="wb-hint">{{ $ui(\'metaHint\') }}</p>'
            + '</section>'

            + '<section class="wb-section" id="actor" v-if="data.actor">'
            + '<h2>{{ $ui(\'actor\') }}</h2>'
            + '<data-table :columns="data.actor.columns" :rows="data.actor.rows"></data-table>'
            + '<p class="wb-hint">{{ $ui(\'actorHint\') }}</p>'
            + '</section>'

            + '<template v-if="data.tables && data.tables.length">'
            + '<section class="wb-section" v-for="t in data.tables" :key="t.name" :id="\'table-\' + t.name">'
            + '<h2>{{ $t(t.title) }} <span class="wb-tag">{{ t.name }}</span></h2>'
            + '<data-table :columns="t.columns" :rows="t.rows"></data-table>'
            + '</section>'
            + '</template>'

            + '<section class="wb-section" id="texts" v-if="data.texts && data.texts.length">'
            + '<h2>{{ $ui(\'detailed\') }}</h2>'
            + '<p class="wb-hint">{{ $ui(\'detailedHint\') }}</p>'
            + '<details v-for="(x, i) in data.texts" :key="i" open>'
            + '<summary>{{ x.title }}</summary><pre>{{ x.text }}</pre>'
            + '</details>'
            + '</section>'

            + '<section class="wb-section" id="conclusion" v-if="data.conclusion || (data.preconditions && data.preconditions.length)">'
            + '<h2>{{ $ui(\'conclusion\') }}</h2>'
            + '<pre class="conclusion" v-if="data.conclusion">{{ data.conclusion }}</pre>'
            + '<template v-if="data.preconditions && data.preconditions.length">'
            + '<h3>{{ $ui(\'preconditions\') }}</h3>'
            + '<ul class="preconditions"><li v-for="(p, i) in data.preconditions" :key="i">{{ p }}</li></ul>'
            + '<p class="wb-hint">{{ $ui(\'conclusionHint\') }}</p>'
            + '</template>'
            + '</section>'

            + '<section class="wb-section" id="steps" v-if="data.steps && data.steps.length">'
            + '<h2>{{ $ui(\'steps\') }}</h2>'
            + '<p class="wb-hint">{{ $ui(\'stepsHint\') }}</p>'
            + '<div class="wb-table-wrap"><table>'
            + '<thead><tr><th>{{ $ui(\'colTime\') }}</th><th>{{ $ui(\'colKind\') }}</th><th>{{ $ui(\'colLabel\') }}</th><th>{{ $ui(\'colDetail\') }}</th></tr></thead>'
            + '<tbody><tr v-for="(s, i) in data.steps" :key="i">'
            + '<td class="nowrap">{{ s.time }}</td><td>{{ s.kind }}</td><td>{{ s.label }}</td><td>{{ s.detail }}</td>'
            + '</tr></tbody></table></div>'
            + '</section>'

            + '<section class="wb-section" id="glossary" v-if="data.glossary && data.glossary.length">'
            + '<h2>{{ $ui(\'glossary\') }}</h2>'
            + '<p class="wb-hint">{{ $ui(\'glossaryHint\') }}</p>'
            + '<div class="wb-table-wrap"><table class="glossary">'
            + '<thead><tr><th>{{ $ui(\'colMetric\') }}</th><th>{{ $ui(\'colName\') }}</th><th>{{ $ui(\'colMeaning\') }}</th><th>{{ $ui(\'colHow\') }}</th></tr></thead>'
            + '<tbody><tr v-for="g in data.glossary" :key="g.name" :id="g.anchor">'
            + '<td class="nowrap"><code>{{ g.name }}</code></td>'
            + '<td class="nowrap">{{ $t(g.title) }}</td>'
            + '<td>{{ $t(g.meaning) }}</td>'
            + '<td>{{ $t(g.howToRead) }}</td>'
            + '</tr></tbody></table></div>'
            + '</section>'

            + '<section class="wb-section" id="trend" v-if="data.trend">'
            + '<h2>{{ $ui(\'trend\') }}</h2>'
            + '<template v-if="data.trend.actor">'
            + '<h3>{{ $ui(\'trendActor\') }}</h3>'
            + '<p class="wb-hint">{{ $ui(\'trendHint\') }}</p>'
            + '<data-table :columns="data.trend.actor.columns" :rows="data.trend.actor.rows"></data-table>'
            + '</template>'
            + '<template v-for="t in data.trend.tables" :key="t.key">'
            + '<h3>{{ $t(t.title) }} — {{ $ui(\'trendRecent\', {n: t.rows.length}) }}</h3>'
            + '<data-table :columns="t.columns" :rows="t.rows"></data-table>'
            + '</template>'
            + '</section>'

            + '</main>'

            + '<footer class="wb-footer">'
            + '<p>{{ $ui(\'footer1\', {cmd: data.command}) }}</p>'
            + '<p>{{ $ui(\'footer2\') }}</p>'
            + '</footer>'

            + '<button type="button" class="wb-top" :class="{show: showTop}" :title="$ui(\'backTop\')" @click="scrollTop">↑</button>'
            + '</div>'
    };

    applyLang(lang.value);
    applyTheme(themeMode.value);

    var app = Vue.createApp(App);
    app.config.globalProperties.$t = t;
    app.config.globalProperties.$ui = uiText;
    app.mount('#wb-app');
})();