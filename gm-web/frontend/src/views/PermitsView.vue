<script setup>
import { onMounted, reactive, ref } from "vue";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

/**
 * actor 模块额度的扩容记录（只读）。
 *
 * <p>数据来自 GM 后端 {@code GET /api/gm/actor-permits/expansions}，源头是游戏服写的
 * {@code platform_gm.actor_permit_expansion_log}。这一页没有任何写入口 ——
 * 扩容由游戏服按运行观测（本周期被额度挡回去的次数 > 0）自动执行，
 * GM 改额度会让「人工值」与「自动值」互相覆盖（见 {@code docs/reference/database-schema.md} §4.6d）。
 *
 * <p>{@code deniedInWindow} 是这张表最该看的一列：它说明「为什么扩」。
 * 没有它，只能看到一个数字变大，事后无法区分「因为被拒而扩」与「因为配置改而变」。
 */
const filter = reactive({ module: "", from: null, to: null, limit: 50 });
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
    const data = await api.permitExpansions({
      module: filter.module || undefined,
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

function reset() {
  filter.module = "";
  filter.from = null;
  filter.to = null;
  load(0);
}

onMounted(() => load(0));
</script>

<template>
  <el-card shadow="never" class="panel">
    <template #header><span class="name">{{ t("permits.filter") }}</span></template>
    <div class="form-row">
      <el-input v-model="filter.module" :placeholder="t('permits.module')" clearable style="width: 180px" />
      <el-date-picker v-model="filter.from" type="datetime" :placeholder="t('permits.from')" />
      <el-date-picker v-model="filter.to" type="datetime" :placeholder="t('permits.to')" />
      <el-select v-model="filter.limit" style="width: 110px">
        <el-option v-for="size in [20, 50, 100, 200]" :key="size"
                   :value="size" :label="t('permits.pageSize', { n: size })" />
      </el-select>
      <el-button type="primary" @click="load(0)">{{ t("common.query") }}</el-button>
      <el-button @click="reset">{{ t("common.reset") }}</el-button>
    </div>
    <div class="hint">{{ t("permits.hint") }}</div>
  </el-card>

  <el-card shadow="never" class="panel" v-loading="loading">
    <template #header>
      <div class="head">
        <span class="name">{{ t("permits.records") }}</span>
        <span class="muted">{{ t("permits.range", { from: page.offset + 1, to: page.offset + page.rows.length }) }}</span>
      </div>
    </template>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 12px" />

    <el-table :data="page.rows" size="small" :empty-text="t('permits.empty')">
      <el-table-column :label="t('permits.col.time')" width="170">
        <template #default="{ row }">{{ when(row.occurredAtMs) }}</template>
      </el-table-column>
      <el-table-column prop="nodeId" :label="t('permits.col.node')" width="120" />
      <el-table-column prop="module" :label="t('permits.col.module')" width="150" />
      <el-table-column prop="profile" :label="t('permits.col.profile')" width="100" />
      <el-table-column :label="t('permits.col.permit')" width="140">
        <template #default="{ row }">
          <span class="mono">{{ row.fromPermit }} → {{ row.toPermit }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="deniedInWindow" :label="t('permits.col.denied')" width="130" />
      <el-table-column prop="maxPermits" :label="t('permits.col.max')" width="120" />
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
