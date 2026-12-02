<script setup>
import { onMounted, reactive, ref } from "vue";
import { api, describeError } from "../api.js";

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
    <template #header><span class="name">筛选</span></template>
    <div class="form-row">
      <el-input v-model="filter.operator" placeholder="操作员" clearable style="width: 160px" />
      <el-select v-model="filter.outcome" placeholder="结论" clearable style="width: 160px">
        <el-option v-for="item in OUTCOMES" :key="item" :label="item" :value="item" />
      </el-select>
      <el-date-picker v-model="filter.from" type="datetime" placeholder="起始时间" />
      <el-date-picker v-model="filter.to" type="datetime" placeholder="结束时间" />
      <el-select v-model="filter.limit" style="width: 110px">
        <el-option :value="20" label="每页 20" />
        <el-option :value="50" label="每页 50" />
        <el-option :value="100" label="每页 100" />
        <el-option :value="200" label="每页 200" />
      </el-select>
      <el-button type="primary" @click="load(0)">查询</el-button>
      <el-button @click="filter.operator = ''; filter.outcome = ''; filter.from = null; filter.to = null; load(0)">
        重置
      </el-button>
    </div>
    <div class="hint">
      默认最近 24 小时；跨度上限 31 天。被拒绝的请求也在里面 —— 连续 401 是口令爆破，
      连续 403 是越权试探。
    </div>
  </el-card>

  <el-card shadow="never" class="panel" v-loading="loading">
    <template #header>
      <div class="head">
        <span class="name">记录</span>
        <span class="muted">第 {{ page.offset + 1 }} – {{ page.offset + page.rows.length }} 条</span>
      </div>
    </template>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 12px" />

    <el-table :data="page.rows" size="small" empty-text="没有记录">
      <el-table-column label="时间" width="170">
        <template #default="{ row }">{{ when(row.occurredAtMs) }}</template>
      </el-table-column>
      <el-table-column prop="operator" label="操作员" width="130" />
      <el-table-column label="请求" min-width="260">
        <template #default="{ row }">
          <span class="mono">{{ row.method }} {{ row.path }}</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="statusType(row.status)" effect="light">{{ row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="结论" width="150">
        <template #default="{ row }">
          <el-tag size="small" :type="outcomeType(row.outcome)" effect="plain">{{ row.outcome }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="durationMs" label="耗时 ms" width="100" />
      <el-table-column prop="clientIp" label="来源" width="130" />
      <el-table-column label="说明" min-width="200">
        <template #default="{ row }">
          <span class="muted">{{ row.detail || "" }}</span>
        </template>
      </el-table-column>
    </el-table>

    <div style="margin-top: 12px; display: flex; gap: 8px">
      <el-button size="small" :disabled="page.offset === 0" @click="load(Math.max(0, page.offset - page.limit))">
        上一页
      </el-button>
      <el-button size="small" :disabled="!page.hasMore" @click="load(page.offset + page.limit)">
        下一页
      </el-button>
    </div>
  </el-card>
</template>
