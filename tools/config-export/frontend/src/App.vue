<script setup>
import { computed, onMounted, reactive, ref } from "vue";
import { ElMessage } from "element-plus";

const root = ref(null);
const roots = ref([]);
const out = ref(null);
const workbooks = ref([]);
const selected = ref(new Set());
const busy = ref(false);
const checkReport = ref(null);
const exportReport = ref(null);
const status = reactive({ text: "未开始", type: "info" });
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
    throw new Error("服务端返回的不是 JSON：" + text.slice(0, 200));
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
    setStatus("先选目录", "warning");
    return;
  }
  busy.value = true;
  setStatus("扫描中…");
  try {
    const data = await jsonOrError(await fetch("/api/scan?root=" + encodeURIComponent(root.value)));
    workbooks.value = data.workbooks || [];
    root.value = data.root;
    out.value = data.out;
    selected.value = new Set(workbooks.value.map((wb) => wb.descriptor));
    checkReport.value = null;
    exportReport.value = null;
    if (workbooks.value.length) {
      setStatus(workbooks.value.length + " 个工作簿", "success");
    } else {
      setStatus("没有描述符", "error");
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
      setStatus("先选一个描述符目录", "info");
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
      setStatus("已移除，选一个目录继续", "info");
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
    throw new Error("先勾选至少一个工作簿");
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
  setStatus("校验中…");
  try {
    checkReport.value = await postDescriptors("/api/check");
    exportReport.value = null;
    const report = checkReport.value;
    setStatus(report.ok ? "校验通过" : report.errorCount + " 条错误", report.ok ? "success" : "error");
  } catch (e) {
    setStatus(e.message, "error");
  } finally {
    busy.value = false;
  }
}

async function runExport() {
  busy.value = true;
  setStatus("导出中…");
  try {
    exportReport.value = await postDescriptors("/api/export?root=" + encodeURIComponent(root.value));
    checkReport.value = null;
    setStatus("导出完成", "success");
  } catch (e) {
    setStatus(e.message, "error");
  } finally {
    busy.value = false;
  }
}

function where(problem) {
  return [
    problem.sheet ? "Sheet「" + problem.sheet + "」" : "整表",
    problem.row > 0 ? "第 " + problem.row + " 行" : "",
    problem.column ? "列「" + problem.column + "」" : "",
  ].filter(Boolean).join(" ");
}

/** Excel 的「定位」(Ctrl+G) 只能按单元格跳，所以复制的是「Sheet 名 + 行号」。 */
function copyText(problem) {
  return (problem.sheet ? problem.sheet + "!" : "") + (problem.row > 0 ? "第" + problem.row + "行" : "");
}

function copyLocation(row) {
  const text = copyText(row);
  navigator.clipboard.writeText(text).then(
    () => ElMessage.success("已复制：" + text),
    () => ElMessage.warning("复制失败，请手动记下：" + text),
  );
}

function workbookBadge(wb) {
  if (wb.errors.length) {
    return { text: wb.errors.length + " 条错误", type: "danger" };
  }
  return wb.warnings.length
    ? { text: "通过（有警告）", type: "warning" }
    : { text: "通过", type: "success" };
}
</script>

<template>
  <el-container class="app">
    <el-header class="app-header" height="56px">
      <div class="brand"><span class="logo">CS</span><span>config-studio</span></div>
      <div class="subtitle">导表校验与导出</div>
      <div class="spacer"></div>
      <el-tag :type="status.type" effect="light" round>{{ status.text }}</el-tag>
    </el-header>

    <el-main class="app-main">
      <el-row :gutter="16">
        <el-col :xs="24" :lg="9" :xl="8">
          <el-card shadow="never" class="panel">
            <template #header><span class="panel-title">数据源</span></template>
            <el-form label-position="top">
              <el-form-item label="描述符目录">
                <div class="root-row">
                  <el-select v-model="root" class="root-select" placeholder="选一个记住的目录"
                             @change="scan">
                    <el-option v-for="item in roots" :key="item" :label="item" :value="item" />
                  </el-select>
                  <el-button @click="openPicker">选择…</el-button>
                  <el-button :disabled="!root || busy" @click="forgetRoot">移除</el-button>
                </div>
                <div class="hint">记住最近用过的目录（存在用户目录，不用每次重选）；放 <code>*.table.xml</code> 的目录，例如 <code>platform/export</code></div>
              </el-form-item>
              <el-form-item label="产物目录（自动推导）">
                <el-input :model-value="out || ''" readonly placeholder="随描述符目录自动推导" />
                <div class="hint">规则：与 <code>export</code> 同级的 <code>common_conf</code>（<code>platform/common_conf</code>）</div>
              </el-form-item>
            </el-form>
            <div class="actions">
              <el-button :disabled="!root || busy" @click="scan">重新扫描</el-button>
              <el-button type="primary" plain :disabled="!canRun" @click="runCheck">校验</el-button>
              <el-button type="primary" :disabled="!canRun" @click="runExport">导出</el-button>
            </div>
          </el-card>

          <el-card shadow="never" class="panel">
            <template #header>
              <div class="panel-head">
                <span class="panel-title">工作簿</span>
                <span class="muted" v-if="workbooks.length">{{ selected.size }} / {{ workbooks.length }} 已选</span>
              </div>
            </template>
            <el-empty v-if="!workbooks.length" description="还没有扫描" :image-size="56" />
            <template v-else>
              <el-checkbox :model-value="allChecked" :indeterminate="indeterminate" @change="toggleAll">
                全选
              </el-checkbox>
              <el-divider style="margin: 8px 0" />
              <div class="wb" v-for="wb in workbooks" :key="wb.descriptor">
                <el-checkbox :model-value="selected.has(wb.descriptor)"
                             @change="(value) => toggleOne(wb.descriptor, value)" />
                <div class="wb-body">
                  <div class="wb-line">
                    <span class="wb-name" :title="wb.table">{{ wb.table }}</span>
                    <el-tag size="small" effect="plain">{{ wb.products.length }} 张表</el-tag>
                  </div>
                  <div class="wb-sub" :title="wb.descriptor">{{ wb.descriptor }}</div>
                  <div class="wb-sub" :title="wb.products.join('、')">产物：{{ wb.products.join("、") }}</div>
                </div>
              </div>
            </template>
          </el-card>
        </el-col>

        <el-col :xs="24" :lg="15" :xl="16">
          <el-card shadow="never" class="panel" v-if="!checkReport && !exportReport">
            <el-empty description="先选一个描述符目录">
              <p class="hint" style="max-width: 30rem; text-align: center">
                一个 xlsx 一个导出单元；勾选多个工作簿可以一次校验、一次导出。
                产物按规则写进与 <code>export</code> 同级的 <code>common_conf</code>。
              </p>
              <el-button type="primary" @click="openPicker">选择描述符目录…</el-button>
            </el-empty>
          </el-card>

          <template v-if="checkReport">
            <div class="stats">
              <div class="stat">
                <span class="value" :class="checkReport.errorCount ? 'delta-minus' : 'muted'">
                  {{ checkReport.errorCount }}
                </span>
                <span class="label">错误</span>
              </div>
              <div class="stat">
                <span class="value" :style="checkReport.warningCount ? 'color: var(--el-color-warning)' : ''">
                  {{ checkReport.warningCount }}
                </span>
                <span class="label">警告</span>
              </div>
              <div class="stat">
                <span class="value">{{ checkReport.workbooks.length }}</span>
                <span class="label">工作簿</span>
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
                <el-table-column label="位置" width="260">
                  <template #default="{ row }">
                    <span class="delta-minus">●</span> {{ where(row) }}
                  </template>
                </el-table-column>
                <el-table-column label="值" width="120">
                  <template #default="{ row }">
                    <span class="cell-sub">{{ row.value != null ? row.value : "" }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="message" label="说明" />
              </el-table>

              <el-table v-if="wb.warnings.length" :data="wb.warnings" size="small" class="row-clickable"
                        @row-click="copyLocation" style="margin-top: 8px">
                <el-table-column label="位置" width="260">
                  <template #default="{ row }">
                    <span style="color: var(--el-color-warning)">●</span> {{ where(row) }}
                  </template>
                </el-table-column>
                <el-table-column label="值" width="120">
                  <template #default="{ row }">
                    <span class="cell-sub">{{ row.value != null ? row.value : "" }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="message" label="说明" />
              </el-table>

              <div class="hint" v-if="!wb.errors.length && !wb.warnings.length">没有发现问题。</div>
              <div class="hint" v-if="wb.skipped.length">跳过（没有声明）：{{ wb.skipped.join("、") }}</div>
            </el-card>
          </template>

          <template v-if="exportReport">
            <div class="stats">
              <div class="stat">
                <span class="value" :style="exportReport.changed.length ? 'color: var(--el-color-warning)' : ''">
                  {{ exportReport.changed.length }}
                </span>
                <span class="label">张表有变化</span>
              </div>
              <div class="stat">
                <span class="value">{{ exportReport.deltas.length }}</span>
                <span class="label">张表已导出</span>
              </div>
            </div>

            <el-card shadow="never" class="panel">
              <template #header>
                <div class="panel-head">
                  <span class="panel-title">差异摘要</span>
                  <span class="cell-sub mono" :title="exportReport.outDir">{{ exportReport.outDir }}</span>
                </div>
              </template>
              <el-table :data="exportReport.deltas" size="small">
                <el-table-column prop="table" label="产物" width="160">
                  <template #default="{ row }"><span class="mono">{{ row.table }}</span></template>
                </el-table-column>
                <el-table-column label="行数" width="140">
                  <template #default="{ row }">
                    {{ row.oldRows }} → <strong>{{ row.newRows }}</strong>
                  </template>
                </el-table-column>
                <el-table-column label="增 / 删" width="120">
                  <template #default="{ row }">
                    <span :class="row.added ? 'delta-plus' : 'cell-sub'">+{{ row.added }}</span>
                    /
                    <span :class="row.removed ? 'delta-minus' : 'cell-sub'">−{{ row.removed }}</span>
                  </template>
                </el-table-column>
                <el-table-column label="内容" width="100">
                  <template #default="{ row }">
                    <el-tag :type="row.changed ? 'warning' : 'info'" effect="light" size="small">
                      {{ row.changed ? "已变" : "未变" }}
                    </el-tag>
                  </template>
                </el-table-column>
              </el-table>
              <div class="hint">
                清单（manifest.jsonl）会列出目录里所有存在的产物：本次没重导、但仍在目录里的也会保留条目。
              </div>
            </el-card>

            <el-card shadow="never" class="panel">
              <template #header><span class="panel-title">清单条目</span></template>
              <el-table :data="exportReport.entries" size="small">
                <el-table-column prop="file" label="文件" width="180">
                  <template #default="{ row }"><span class="mono">{{ row.file }}</span></template>
                </el-table-column>
                <el-table-column prop="rows" label="行数" width="100" />
                <el-table-column label="sha256">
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

  <el-dialog v-model="picker.open" title="选择描述符目录" width="640px" append-to-body>
    <div class="picker-path">
      <el-button size="small" :disabled="!picker.parent" @click="browse(picker.parent)">上级</el-button>
      <el-input :model-value="picker.path || ''" readonly size="small" />
    </div>
    <el-alert v-if="picker.here > 0" :closable="false" show-icon type="info"
              :title="'这个目录下有 ' + picker.here + ' 个 *.table.xml，可以直接用'" style="margin-bottom: 8px" />
    <div class="hint" style="margin-bottom: 4px">点目录进入；带数字的表示该目录里有几个 *.table.xml。</div>
    <el-scrollbar height="320px">
      <div class="dir" v-for="dir in picker.dirs" :key="dir.path" @click="browse(dir.path)">
        <span>{{ dir.name }}/</span>
        <el-tag v-if="dir.descriptors" size="small" type="info">{{ dir.descriptors }} 个描述符</el-tag>
        <span v-else class="cell-sub">—</span>
      </div>
      <el-empty v-if="!picker.dirs.length" description="没有子目录" :image-size="50" />
    </el-scrollbar>
    <template #footer>
      <el-button @click="picker.open = false">取消</el-button>
      <el-button type="primary" :disabled="!picker.path" @click="confirmPicker">用这个目录</el-button>
    </template>
  </el-dialog>
</template>
