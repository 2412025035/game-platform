<script setup>
import { onMounted, ref } from "vue";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

/**
 * 跨服匹配队列只读查询（A6-3a）。
 *
 * 只做两件事：列当前队列摘要（人数 / 队首等待），点开看某个队列的成员明细。
 * 没有任何写操作 —— 强制解散 / 踢队列属 A6-3b，需先定管理面与产品语义。
 */

const disabled = ref(false);
const loading = ref(false);
const error = ref(null);
const board = ref(null);

const detailVisible = ref(false);
const detailLoading = ref(false);
const detailError = ref(null);
const detail = ref(null);

function formatMs(ms) {
  if (ms === null || ms === undefined || ms < 0) {
    return "—";
  }
  const date = new Date(ms);
  const pad = (n) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}

function formatWait(ms) {
  if (ms === null || ms === undefined || ms < 0) {
    return "—";
  }
  if (ms < 1000) {
    return `${ms} ms`;
  }
  const seconds = ms / 1000;
  if (seconds < 60) {
    return `${seconds.toFixed(1)} s`;
  }
  const minutes = Math.floor(seconds / 60);
  const rest = Math.round(seconds % 60);
  return `${minutes}m ${rest}s`;
}

function bucketOf(value) {
  return value === null || value === undefined ? "—" : value;
}

async function loadQueues() {
  error.value = null;
  loading.value = true;
  try {
    board.value = await api.crossServerQueues();
    disabled.value = false;
  } catch (e) {
    // 404 = 这个部署没开跨服队列查询（gm.crossserver.enabled=false），不是路径写错。
    if (e.status === 404) {
      disabled.value = true;
      board.value = null;
    } else {
      error.value = describeError(e);
    }
  } finally {
    loading.value = false;
  }
}

async function openEntries(row) {
  detailVisible.value = true;
  detailLoading.value = true;
  detailError.value = null;
  detail.value = null;
  try {
    detail.value = await api.crossServerQueueEntries(row.key);
  } catch (e) {
    if (e.status === 404) {
      detailError.value = t("crossserver.entriesEmpty");
    } else {
      detailError.value = describeError(e);
    }
  } finally {
    detailLoading.value = false;
  }
}

onMounted(loadQueues);
</script>

<template>
  <div>
    <el-alert
      v-if="disabled"
      :title="t('crossserver.disabledTitle')"
      type="info"
      show-icon
      :closable="false"
      :description="t('crossserver.disabledDescription')"
      style="margin-bottom: 16px"
    />
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 16px" />

    <div class="toolbar">
      <el-button type="primary" :loading="loading" @click="loadQueues">{{ t("crossserver.refresh") }}</el-button>
      <span class="muted">{{ t("crossserver.hint") }}</span>
      <span style="flex: 1"></span>
      <span v-if="board" class="muted">
        {{ t("crossserver.serverNow", { time: formatMs(board.nowMs) }) }}
        · {{ t("crossserver.totalWaiting", { count: board.totalWaiting }) }}
      </span>
    </div>

    <el-alert
      v-if="board && board.truncated"
      :title="t('crossserver.truncatedScan', { max: board.maxQueues })"
      type="warning"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />

    <el-card shadow="never">
      <template #header>{{ t("crossserver.queues") }}</template>
      <el-table :data="board ? board.queues : []" v-loading="loading" border stripe
                :empty-text="t('crossserver.empty')">
        <el-table-column prop="key" :label="t('crossserver.col.key')" min-width="260">
          <template #default="{ row }"><span class="mono">{{ row.key }}</span></template>
        </el-table-column>
        <el-table-column :label="t('crossserver.col.scope')" width="110">
          <template #default="{ row }">{{ row.scope || "—" }}</template>
        </el-table-column>
        <el-table-column :label="t('crossserver.col.roomType')" width="130">
          <template #default="{ row }">{{ row.roomType || "—" }}</template>
        </el-table-column>
        <el-table-column :label="t('crossserver.col.bucket')" width="100">
          <template #default="{ row }">{{ bucketOf(row.ratingBucket) }}</template>
        </el-table-column>
        <el-table-column prop="waiting" :label="t('crossserver.col.waiting')" width="100" />
        <el-table-column :label="t('crossserver.col.oldestWait')" width="130">
          <template #default="{ row }">{{ formatWait(row.oldestWaitMs) }}</template>
        </el-table-column>
        <el-table-column :label="t('crossserver.col.oldestAt')" min-width="180">
          <template #default="{ row }">{{ formatMs(row.oldestEnqueuedAtMs) }}</template>
        </el-table-column>
        <el-table-column :label="t('crossserver.col.action')" width="130" fixed="right">
          <template #default="{ row }">
            <el-button size="small" type="primary" @click="openEntries(row)">
              {{ t("crossserver.viewEntries") }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog v-model="detailVisible" :title="t('crossserver.entriesTitle', { key: detail ? detail.key : '' })"
               width="900px">
      <el-alert v-if="detailError" :title="detailError" type="error" show-icon :closable="false"
                style="margin-bottom: 12px" />
      <template v-if="detail">
        <div class="muted" style="margin-bottom: 8px">
          {{ t("crossserver.totalWaiting", { count: detail.waiting }) }}
          · {{ t("crossserver.serverNow", { time: formatMs(detail.nowMs) }) }}
        </div>
        <el-alert
          v-if="detail.truncated"
          :title="t('crossserver.truncatedEntries', { returned: detail.returned, waiting: detail.waiting })"
          type="warning"
          show-icon
          :closable="false"
          style="margin-bottom: 12px"
        />
        <el-alert
          v-if="detail.skippedMalformed > 0"
          :title="t('crossserver.skippedMalformed', { count: detail.skippedMalformed })"
          type="warning"
          show-icon
          :closable="false"
          style="margin-bottom: 12px"
        />
        <el-table :data="detail.entries" v-loading="detailLoading" border stripe
                  :empty-text="t('crossserver.entriesEmpty')">
          <el-table-column prop="position" :label="t('crossserver.col.position')" width="80" />
          <el-table-column prop="userId" :label="t('crossserver.col.userId')" width="150" />
          <el-table-column prop="zoneId" :label="t('crossserver.col.zoneId')" width="90" />
          <el-table-column prop="rating" :label="t('crossserver.col.rating')" width="90" />
          <el-table-column :label="t('crossserver.col.bucket')" width="100">
            <template #default="{ row }">{{ bucketOf(row.ratingBucket) }}</template>
          </el-table-column>
          <el-table-column :label="t('crossserver.col.enqueuedAt')" min-width="170">
            <template #default="{ row }">{{ formatMs(row.enqueuedAtMs) }}</template>
          </el-table-column>
          <el-table-column :label="t('crossserver.col.wait')" width="110">
            <template #default="{ row }">{{ formatWait(row.waitMs) }}</template>
          </el-table-column>
        </el-table>
      </template>
    </el-dialog>
  </div>
</template>
