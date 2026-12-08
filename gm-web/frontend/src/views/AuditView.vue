<script setup>
import { onMounted, reactive, ref } from "vue";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const OUTCOMES = ["OK", "UNAUTHENTICATED", "FORBIDDEN", "CLIENT_ERROR", "SERVER_ERROR", "UNKNOWN"];

const filter = reactive({ operator: "", outcome: "", from: null, to: null, limit: 50 });
const page = reactive({ rows: [], offset: 0, limit: 50, hasMore: false });
const error = ref(null);
const loading = ref(false);

function toMs(value) {
  return value ? new Date(value).getTime() : undefined;
}

async function load(offset = 0) {
  loading.value = true;
  error.value = null;
  try {
    const data = await api.audit({
      operator: filter.operator || undefined,
      outcome: filter.outcome || undefined,
      fromMs: toMs(filter.from),
      toMs: toMs(filter.to),
      limit: filter.limit,
      offset,
    });
    page.rows = data.rows || [];
    page.offset = data.offset;
    page.limit = data.limit;
    page.hasMore = data.hasMore;
  } catch (e) {
    error.value = describeError(e);
  } finally {
    loading.value = false;
  }
}

function when(ms) {
  return ms ? new Date(ms).toLocaleString() : "—";
}

function outcomeType(outcome) {
  return {
    OK: "success",
    UNAUTHENTICATED: "warning",
    FORBIDDEN: "danger",
    CLIENT_ERROR: "warning",
    SERVER_ERROR: "danger",
    UNKNOWN: "info",
  }[outcome] || "info";
}

function statusType(status) {
  if (status >= 500) return "danger";
  if (status >= 400) return "warning";
  return "success";
}

onMounted(() => load(0));
</script>

<template>
  <el-card shadow="never" class="panel">
    <template #header><span class="name">{{ t("audit.filter") }}</span></template>
    <div class="form-row">
      <el-input v-model="filter.operator" :placeholder="t('audit.operator')" clearable style="width: 160px" />
      <el-select v-model="filter.outcome" :placeholder="t('audit.outcome')" clearable style="width: 160px">
        <el-option v-for="item in OUTCOMES" :key="item" :label="item" :value="item" />
      </el-select>
      <el-date-picker v-model="filter.from" type="datetime" :placeholder="t('audit.from')" />
      <el-date-picker v-model="filter.to" type="datetime" :placeholder="t('audit.to')" />
      <el-select v-model="filter.limit" style="width: 110px">
        <el-option v-for="size in [20, 50, 100, 200]" :key="size"
                   :value="size" :label="t('audit.pageSize', { n: size })" />
      </el-select>
      <el-button type="primary" @click="load(0)">{{ t("common.query") }}</el-button>
      <el-button @click="filter.operator = ''; filter.outcome = ''; filter.from = null; filter.to = null; load(0)">
        {{ t("common.reset") }}
      </el-button>
    </div>
    <div class="hint">{{ t("audit.hint") }}</div>
  </el-card>

  <el-card shadow="never" class="panel" v-loading="loading">
    <template #header>
      <div class="head">
        <span class="name">{{ t("audit.records") }}</span>
        <span class="muted">{{ t("audit.range", { from: page.offset + 1, to: page.offset + page.rows.length }) }}</span>
      </div>
    </template>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 12px" />

    <el-table :data="page.rows" size="small" :empty-text="t('audit.empty')">
      <el-table-column :label="t('audit.col.time')" width="170">
        <template #default="{ row }">{{ when(row.occurredAtMs) }}</template>
      </el-table-column>
      <el-table-column prop="operator" :label="t('audit.col.operator')" width="130" />
      <el-table-column :label="t('audit.col.request')" min-width="260">
        <template #default="{ row }">
          <span class="mono">{{ row.method }} {{ row.path }}</span>
        </template>
      </el-table-column>
      <el-table-column :label="t('audit.col.status')" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="statusType(row.status)" effect="light">{{ row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column :label="t('audit.col.outcome')" width="150">
        <template #default="{ row }">
          <el-tag size="small" :type="outcomeType(row.outcome)" effect="plain">{{ row.outcome }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="durationMs" :label="t('audit.col.duration')" width="100" />
      <el-table-column prop="clientIp" :label="t('audit.col.client')" width="130" />
      <el-table-column :label="t('audit.col.detail')" min-width="200">
        <template #default="{ row }">
          <span class="muted">{{ row.detail || "" }}</span>
        </template>
      </el-table-column>
    </el-table>

    <div style="margin-top: 12px; display: flex; gap: 8px">
      <el-button size="small" :disabled="page.offset === 0" @click="load(Math.max(0, page.offset - page.limit))">
        {{ t("common.prev") }}
      </el-button>
      <el-button size="small" :disabled="!page.hasMore" @click="load(page.offset + page.limit)">
        {{ t("common.next") }}
      </el-button>
    </div>
  </el-card>
</template>
