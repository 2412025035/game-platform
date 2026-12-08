<script setup>
import { computed, onMounted, reactive, ref } from "vue";
import { ElMessage } from "element-plus";
import { elementLocale, locale, localeOptions, setLocale, t } from "./i18n.js";

const root = ref(null);
const roots = ref([]);
const out = ref(null);
const workbooks = ref([]);
const selected = ref(new Set());
const busy = ref(false);
const checkReport = ref(null);
const exportReport = ref(null);
const publishReport = ref(null);
const status = reactive({ text: t("status.notStarted"), type: "info" });
const picker = reactive({ open: false, path: null, parent: null, here: 0, dirs: [] });

const allChecked = computed(() =>
  workbooks.value.length > 0 && selected.value.size === workbooks.value.length);
const indeterminate = computed(() =>
  selected.value.size > 0 && selected.value.size < workbooks.value.length);
const canRun = computed(() => !busy.value && selected.value.size > 0);

function setStatus(text, type = "info") {
  status.text = text;
  status.type = type;
}

async function jsonOrError(response) {
  const text = await response.text();
  let data;
  try {
    data = JSON.parse(text);
  } catch (e) {
    throw new Error(t("error.notJson", { text: text.slice(0, 200) }));
  }
  if (!response.ok || data.error) {
    throw new Error(data.error || "HTTP " + response.status);
  }
  return data;
}

function toggleAll(checked) {
  selected.value = new Set(checked ? workbooks.value.map((wb) => wb.descriptor) : []);
}

function toggleOne(descriptor, checked) {
  const next = new Set(selected.value);
  if (checked) {
    next.add(descriptor);
  } else {
    next.delete(descriptor);
  }
  selected.value = next;
}

async function scan() {
  if (!root.value) {
    setStatus(t("status.chooseDir"), "warning");
    return;
  }
  busy.value = true;
  setStatus(t("status.scanning"));
  try {
    const data = await jsonOrError(await fetch("/api/scan?root=" + encodeURIComponent(root.value)));
    workbooks.value = data.workbooks || [];
    root.value = data.root;
    out.value = data.out;
    selected.value = new Set(workbooks.value.map((wb) => wb.descriptor));
    checkReport.value = null;
    exportReport.value = null;
    if (workbooks.value.length) {
      setStatus(t("status.workbooks", { n: workbooks.value.length }), "success");
    } else {
      setStatus(t("status.noDescriptors"), "error");
    }
  } catch (e) {
    setStatus(e.message, "error");
  } finally {
    busy.value = false;
  }
}

async function browse(path) {
  const data = await jsonOrError(await fetch("/api/browse?path=" + encodeURIComponent(path || "")));
  Object.assign(picker, {
    open: true,
    path: data.path,
    parent: data.parent || null,
    here: data.descriptorsHere || 0,
    dirs: data.dirs || [],
  });
}

function openPicker() {
  browse(root.value || "").catch((e) => setStatus(e.message, "error"));
}

function confirmPicker() {
  root.value = picker.path;
  picker.open = false;
  rememberRoot(root.value)
    .then(() => scan())
    .catch((e) => setStatus(e.message, "error"));
}

/**
 * 目录记忆：页面打开时取「上次用的那个」并直接扫描，用户不用每次重选。
 * 记忆在服务端（~/.config-studio/roots.json），换浏览器、清缓存都还在。
 */
async function loadRoots() {
  try {
    const data = await jsonOrError(await fetch("/api/roots"));
    roots.value = data.roots || [];
    if (!root.value) {
      root.value = data.current || null;
    }
    if (root.value) {
      await scan();
    } else {
      setStatus(t("status.chooseRoot"), "info");
    }
  } catch (e) {
    setStatus(e.message, "error");
  }
}

async function rememberRoot(path) {
  const data = await jsonOrError(await fetch("/api/roots?path=" + encodeURIComponent(path), {
    method: "POST",
  }));
  roots.value = data.roots || [];
}

async function forgetRoot() {
  if (!root.value) {
    return;
  }
  busy.value = true;
  try {
    const data = await jsonOrError(await fetch("/api/roots?path=" + encodeURIComponent(root.value), {
      method: "DELETE",
    }));
    roots.value = data.roots || [];
    // 删到空时不要回落到「启动参数给的目录」—— 用户刚把它移除了，再显示出来会让人以为没删掉。
    root.value = roots.value.length ? data.current || null : null;
    workbooks.value = [];
    selected.value = new Set();
    checkReport.value = null;
    exportReport.value = null;
    out.value = null;
    if (root.value) {
      await scan();
    } else {
      setStatus(t("status.removed"), "info");
    }
  } catch (e) {
    setStatus(e.message, "error");
  } finally {
    busy.value = false;
  }
}

onMounted(loadRoots);

async function postDescriptors(url) {
  const list = Array.from(selected.value);
  if (!list.length) {
    throw new Error(t("error.selectWorkbook"));
  }
  const response = await fetch(url, {
    method: "POST",
    headers: { "Content-Type": "text/plain; charset=utf-8" },
    body: list.join("\n"),
  });
  return jsonOrError(response);
}

async function runCheck() {
  busy.value = true;
  setStatus(t("status.checking"));
  try {
    checkReport.value = await postDescriptors("/api/check");
    exportReport.value = null;
    const report = checkReport.value;
    setStatus(report.ok ? t("status.checkPassed") : t("status.errorCount", { n: report.errorCount }),
      report.ok ? "success" : "error");
  } catch (e) {
    setStatus(e.message, "error");
  } finally {
    busy.value = false;
  }
}

async function runExport() {
  busy.value = true;
  setStatus(t("status.exporting"));
  try {
    exportReport.value = await postDescriptors("/api/export?root=" + encodeURIComponent(root.value));
    checkReport.value = null;
    publishReport.value = null;
    setStatus(t("status.exportDone"), "success");
  } catch (e) {
    setStatus(e.message, "error");
  } finally {
    busy.value = false;
  }
}

/** 导出后整体发布到开发环境目录（发布目录由服务端 --publish-dir / 环境变量决定）。 */
async function runPublish() {
  busy.value = true;
  setStatus(t("status.publishing"));
  try {
    publishReport.value = await postDescriptors("/api/publish?root=" + encodeURIComponent(root.value));
    exportReport.value = null;
    checkReport.value = null;
    setStatus(t("status.published", { id: publishReport.value.snapshotId }), "success");
    ElMessage.success(t("publish.message", { dir: publishReport.value.publishDir }));
  } catch (e) {
    setStatus(e.message, "error");
  } finally {
    busy.value = false;
  }
}

function where(problem) {
  return [
    problem.sheet ? t("check.sheet", { sheet: problem.sheet }) : t("check.wholeTable"),
    problem.row > 0 ? t("check.row", { n: problem.row }) : "",
    problem.column ? t("check.column", { col: problem.column }) : "",
  ].filter(Boolean).join(" ");
}

/** Excel 的「定位」(Ctrl+G) 只能按单元格跳，所以复制的是「Sheet 名 + 行号」。 */
function copyText(problem) {
  return (problem.sheet ? problem.sheet + "!" : "")
    + (problem.row > 0 ? t("check.copyRow", { n: problem.row }) : "");
}

function copyLocation(row) {
  const text = copyText(row);
  navigator.clipboard.writeText(text).then(
    () => ElMessage.success(t("check.copied", { text })),
    () => ElMessage.warning(t("check.copyFailed", { text })),
  );
}

function workbookBadge(wb) {
  if (wb.errors.length) {
    return { text: t("wb.badgeErrors", { n: wb.errors.length }), type: "danger" };
  }
  return wb.warnings.length
    ? { text: t("wb.badgeWarnings"), type: "warning" }
    : { text: t("wb.badgePassed"), type: "success" };
}
</script>

<template>
  <el-config-provider :locale="elementLocale">
  <el-container class="app">
    <el-header class="app-header" height="56px">
      <div class="brand"><span class="logo">CS</span><span>{{ t("app.brand") }}</span></div>
      <div class="subtitle">{{ t("app.subtitle") }}</div>
      <div class="spacer"></div>
      <el-select :model-value="locale" size="small" style="width: 104px" @change="setLocale">
        <el-option v-for="option in localeOptions" :key="option.value"
                   :label="option.label" :value="option.value" />
      </el-select>
      <el-tag :type="status.type" effect="light" round>{{ status.text }}</el-tag>
    </el-header>

    <el-main class="app-main">
      <el-row :gutter="16">
        <el-col :xs="24" :lg="9" :xl="8">
          <el-card shadow="never" class="panel">
            <template #header><span class="panel-title">{{ t("source.title") }}</span></template>
            <el-form label-position="top">
              <el-form-item :label="t('source.descriptorDir')">
                <div class="root-row">
                  <el-select v-model="root" class="root-select" :placeholder="t('source.selectPlaceholder')"
                             @change="scan">
                    <el-option v-for="item in roots" :key="item" :label="item" :value="item" />
                  </el-select>
                  <el-button @click="openPicker">{{ t("source.choose") }}</el-button>
                  <el-button :disabled="!root || busy" @click="forgetRoot">{{ t("source.remove") }}</el-button>
                </div>
                <div class="hint">{{ t("source.rememberHint") }}</div>
              </el-form-item>
              <el-form-item :label="t('source.outDir')">
                <el-input :model-value="out || ''" readonly :placeholder="t('source.outPlaceholder')" />
                <div class="hint">{{ t("source.outHint") }}</div>
              </el-form-item>
            </el-form>
            <div class="actions">
              <el-button :disabled="!root || busy" @click="scan">{{ t("source.rescan") }}</el-button>
              <el-button type="primary" plain :disabled="!canRun" @click="runCheck">{{ t("source.check") }}</el-button>
              <el-button type="primary" :disabled="!canRun" @click="runExport">{{ t("source.export") }}</el-button>
              <el-button type="success" :disabled="!canRun" @click="runPublish">{{ t("source.publish") }}</el-button>
            </div>
          </el-card>

          <el-card shadow="never" class="panel">
            <template #header>
              <div class="panel-head">
                <span class="panel-title">{{ t("wb.title") }}</span>
                <span class="muted" v-if="workbooks.length">
                  {{ t("wb.selected", { selected: selected.size, total: workbooks.length }) }}
                </span>
              </div>
            </template>
            <el-empty v-if="!workbooks.length" :description="t('wb.empty')" :image-size="56" />
            <template v-else>
              <el-checkbox :model-value="allChecked" :indeterminate="indeterminate" @change="toggleAll">
                {{ t("wb.selectAll") }}
              </el-checkbox>
              <el-divider style="margin: 8px 0" />
              <div class="wb" v-for="wb in workbooks" :key="wb.descriptor">
                <el-checkbox :model-value="selected.has(wb.descriptor)"
                             @change="(value) => toggleOne(wb.descriptor, value)" />
                <div class="wb-body">
                  <div class="wb-line">
                    <span class="wb-name" :title="wb.table">{{ wb.table }}</span>
                    <el-tag size="small" effect="plain">{{ t("wb.tableCount", { n: wb.products.length }) }}</el-tag>
                  </div>
                  <div class="wb-sub" :title="wb.descriptor">{{ wb.descriptor }}</div>
                  <div class="wb-sub" :title="wb.products.join(t('wb.listSeparator'))">
                    {{ t("wb.products", { list: wb.products.join(t("wb.listSeparator")) }) }}
                  </div>
                </div>
              </div>
            </template>
          </el-card>
        </el-col>

        <el-col :xs="24" :lg="15" :xl="16">
          <el-card shadow="never" class="panel" v-if="!checkReport && !exportReport && !publishReport">
            <el-empty :description="t('empty.title')">
              <p class="hint" style="max-width: 30rem; text-align: center">{{ t("empty.body") }}</p>
              <el-button type="primary" @click="openPicker">{{ t("empty.choose") }}</el-button>
            </el-empty>
          </el-card>

          <template v-if="checkReport">
            <div class="stats">
              <div class="stat">
                <span class="value" :class="checkReport.errorCount ? 'delta-minus' : 'muted'">
                  {{ checkReport.errorCount }}
                </span>
                <span class="label">{{ t("check.errors") }}</span>
              </div>
              <div class="stat">
                <span class="value" :style="checkReport.warningCount ? 'color: var(--el-color-warning)' : ''">
                  {{ checkReport.warningCount }}
                </span>
                <span class="label">{{ t("check.warnings") }}</span>
              </div>
              <div class="stat">
                <span class="value">{{ checkReport.workbooks.length }}</span>
                <span class="label">{{ t("check.workbooks") }}</span>
              </div>
            </div>

            <el-card shadow="never" class="panel" v-for="wb in checkReport.workbooks" :key="wb.descriptor">
              <template #header>
                <div class="panel-head">
                  <span class="panel-title mono">{{ wb.table }}</span>
                  <el-tag :type="workbookBadge(wb).type" effect="light">{{ workbookBadge(wb).text }}</el-tag>
                </div>
              </template>

              <el-table v-if="wb.errors.length" :data="wb.errors" size="small" class="row-clickable"
                        @row-click="copyLocation">
                <el-table-column :label="t('check.col.location')" width="260">
                  <template #default="{ row }">
                    <span class="delta-minus">●</span> {{ where(row) }}
                  </template>
                </el-table-column>
                <el-table-column :label="t('check.col.value')" width="120">
                  <template #default="{ row }">
                    <span class="cell-sub">{{ row.value != null ? row.value : "" }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="message" :label="t('check.col.message')" />
              </el-table>

              <el-table v-if="wb.warnings.length" :data="wb.warnings" size="small" class="row-clickable"
                        @row-click="copyLocation" style="margin-top: 8px">
                <el-table-column :label="t('check.col.location')" width="260">
                  <template #default="{ row }">
                    <span style="color: var(--el-color-warning)">●</span> {{ where(row) }}
                  </template>
                </el-table-column>
                <el-table-column :label="t('check.col.value')" width="120">
                  <template #default="{ row }">
                    <span class="cell-sub">{{ row.value != null ? row.value : "" }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="message" :label="t('check.col.message')" />
              </el-table>

              <div class="hint" v-if="!wb.errors.length && !wb.warnings.length">{{ t("check.noProblems") }}</div>
              <div class="hint" v-if="wb.skipped.length">
                {{ t("check.skipped", { list: wb.skipped.join(t("wb.listSeparator")) }) }}
              </div>
            </el-card>
          </template>

          <template v-if="publishReport">
            <div class="stats">
              <div class="stat">
                <span class="value">{{ publishReport.entries.length }}</span>
                <span class="label">{{ t("publish.tablesPublished") }}</span>
              </div>
            </div>

            <el-card shadow="never" class="panel">
              <template #header>
                <div class="panel-head">
                  <span class="panel-title">{{ t("publish.title") }}</span>
                  <span class="cell-sub mono" :title="publishReport.publishDir">{{ publishReport.publishDir }}</span>
                </div>
              </template>
              <el-table :data="publishReport.entries" size="small">
                <el-table-column prop="table" :label="t('publish.col.table')" width="160"></el-table-column>
                <el-table-column prop="file" :label="t('publish.col.file')"></el-table-column>
                <el-table-column prop="bytes" :label="t('publish.col.bytes')" width="120"></el-table-column>
              </el-table>
              <div class="hint">{{ t("publish.hint", { id: publishReport.snapshotId }) }}</div>
            </el-card>
          </template>

          <template v-if="exportReport">
            <div class="stats">
              <div class="stat">
                <span class="value" :style="exportReport.changed.length ? 'color: var(--el-color-warning)' : ''">
                  {{ exportReport.changed.length }}
                </span>
                <span class="label">{{ t("export.changed") }}</span>
              </div>
              <div class="stat">
                <span class="value">{{ exportReport.deltas.length }}</span>
                <span class="label">{{ t("export.exported") }}</span>
              </div>
            </div>

            <el-card shadow="never" class="panel">
              <template #header>
                <div class="panel-head">
                  <span class="panel-title">{{ t("export.diffTitle") }}</span>
                  <span class="cell-sub mono" :title="exportReport.outDir">{{ exportReport.outDir }}</span>
                </div>
              </template>
              <el-table :data="exportReport.deltas" size="small">
                <el-table-column prop="table" :label="t('export.col.table')" width="160">
                  <template #default="{ row }"><span class="mono">{{ row.table }}</span></template>
                </el-table-column>
                <el-table-column :label="t('export.col.rows')" width="140">
                  <template #default="{ row }">
                    {{ row.oldRows }} → <strong>{{ row.newRows }}</strong>
                  </template>
                </el-table-column>
                <el-table-column :label="t('export.col.addRemove')" width="120">
                  <template #default="{ row }">
                    <span :class="row.added ? 'delta-plus' : 'cell-sub'">+{{ row.added }}</span>
                    /
                    <span :class="row.removed ? 'delta-minus' : 'cell-sub'">−{{ row.removed }}</span>
                  </template>
                </el-table-column>
                <el-table-column :label="t('export.col.content')" width="100">
                  <template #default="{ row }">
                    <el-tag :type="row.changed ? 'warning' : 'info'" effect="light" size="small">
                      {{ row.changed ? t("export.changedYes") : t("export.changedNo") }}
                    </el-tag>
                  </template>
                </el-table-column>
              </el-table>
              <div class="hint">{{ t("export.diffHint") }}</div>
            </el-card>

            <el-card shadow="never" class="panel">
              <template #header><span class="panel-title">{{ t("export.manifestTitle") }}</span></template>
              <el-table :data="exportReport.entries" size="small">
                <el-table-column prop="file" :label="t('export.col.file')" width="180">
                  <template #default="{ row }"><span class="mono">{{ row.file }}</span></template>
                </el-table-column>
                <el-table-column prop="rows" :label="t('export.col.rows')" width="100" />
                <el-table-column :label="t('export.col.sha')">
                  <template #default="{ row }">
                    <span class="cell-sub mono">{{ row.sha256.slice(0, 16) }}…</span>
                  </template>
                </el-table-column>
              </el-table>
            </el-card>
          </template>
        </el-col>
      </el-row>
    </el-main>
  </el-container>

  <el-dialog v-model="picker.open" :title="t('picker.title')" width="640px" append-to-body>
    <div class="picker-path">
      <el-button size="small" :disabled="!picker.parent" @click="browse(picker.parent)">{{ t("picker.up") }}</el-button>
      <el-input :model-value="picker.path || ''" readonly size="small" />
    </div>
    <el-alert v-if="picker.here > 0" :closable="false" show-icon type="info"
              :title="t('picker.hasDescriptors', { n: picker.here })" style="margin-bottom: 8px" />
    <div class="hint" style="margin-bottom: 4px">{{ t("picker.hint") }}</div>
    <el-scrollbar height="320px">
      <div class="dir" v-for="dir in picker.dirs" :key="dir.path" @click="browse(dir.path)">
        <span>{{ dir.name }}/</span>
        <el-tag v-if="dir.descriptors" size="small" type="info">
          {{ t("picker.descriptorCount", { n: dir.descriptors }) }}
        </el-tag>
        <span v-else class="cell-sub">—</span>
      </div>
      <el-empty v-if="!picker.dirs.length" :description="t('picker.noSubdirs')" :image-size="50" />
    </el-scrollbar>
    <template #footer>
      <el-button @click="picker.open = false">{{ t("picker.cancel") }}</el-button>
      <el-button type="primary" :disabled="!picker.path" @click="confirmPicker">{{ t("picker.use") }}</el-button>
    </template>
  </el-dialog>
  </el-config-provider>
</template>
