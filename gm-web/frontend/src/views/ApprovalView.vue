<script setup>
import { computed, onMounted, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

// 后端批量接口的集合上限（GmItemApprovalService.MAX_BATCH_SIZE）。
const MAX_BATCH = 50;

const queue = ref([]);
const loading = ref(false);
const error = ref(null);
const deciding = ref("");
const selected = ref([]);
const batching = ref(false);

// 只保留仍在队列里的选中项：批量返回后重新 load，已决定的行会消失。
const selectedIds = computed(() =>
  selected.value.filter((id) => queue.value.some((entry) => entry.command.commandId === id)));

function when(ms) {
  return ms ? new Date(ms).toLocaleString() : "—";
}

function itemsText(items) {
  return (items || []).map((item) => item.type + ":" + item.defineId + "×" + item.amount)
    .join(t("common.listSeparator"));
}

async function load() {
  loading.value = true;
  error.value = null;
  try {
    queue.value = await api.approvalQueue(100);
  } catch (e) {
    error.value = describeError(e);
  } finally {
    loading.value = false;
  }
}

async function decide(entry, approve) {
  const action = approve ? "approve" : "reject";
  let reason = "";
  try {
    const result = await ElMessageBox.prompt(
      t(approve ? "approval.confirmApprovePrompt" : "approval.confirmRejectPrompt", {
        id: entry.command.commandId,
        items: itemsText(entry.command.items),
        user: entry.command.userId,
      }),
      t(approve ? "approval.confirmApproveTitle" : "approval.confirmRejectTitle"),
      { inputPlaceholder: t("approval.reasonPlaceholder"), inputValue: "" },
    );
    reason = result.value || "";
  } catch (e) {
    return; // 取消
  }
  deciding.value = entry.command.commandId;
  try {
    const updated = approve
      ? await api.approve(entry.command.commandId, reason)
      : await api.reject(entry.command.commandId, reason);
    ElMessage.success(t("approval.done", { action, status: updated.status }));
    await load();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    deciding.value = "";
  }
}

async function supersede(entry) {
  let reason = "";
  try {
    const result = await ElMessageBox.prompt(
      t("approval.confirmSupersedePrompt", { id: entry.command.commandId }),
      t("approval.confirmSupersedeTitle"),
      { inputPlaceholder: t("approval.reasonPlaceholder"), inputValue: "" },
    );
    reason = result.value || "";
  } catch (e) {
    return; // 取消
  }
  deciding.value = entry.command.commandId;
  try {
    const updated = await api.supersede(entry.command.commandId, reason);
    ElMessage.success(t("approval.done", { action: t("approval.superseded"), status: updated.status }));
    await load();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    deciding.value = "";
  }
}

async function decideBatch(approve) {
  const ids = selectedIds.value;
  if (ids.length === 0) {
    ElMessage.warning(t("approval.batchNone"));
    return;
  }
  if (ids.length > MAX_BATCH) {
    ElMessage.warning(t("approval.batchTooMany", { max: MAX_BATCH, count: ids.length }));
    return;
  }
  const action = approve ? "approve" : "reject";
  let reason = "";
  try {
    const result = await ElMessageBox.prompt(
      t(approve ? "approval.confirmBatchApprovePrompt" : "approval.confirmBatchRejectPrompt",
        { count: ids.length }),
      t(approve ? "approval.confirmBatchApproveTitle" : "approval.confirmBatchRejectTitle"),
      { inputPlaceholder: t("approval.reasonPlaceholder"), inputValue: "" },
    );
    reason = result.value || "";
  } catch (e) {
    return; // 取消
  }
  batching.value = true;
  try {
    const updated = approve
      ? await api.approveBatch(ids, reason)
      : await api.rejectBatch(ids, reason);
    ElMessage.success(t("approval.batchDone", { action, count: updated.length }));
    selected.value = [];
    await load();
  } catch (e) {
    // 整批失败时一行都没写：错误信息里会指名是哪一条（不再待审 / 摘要变了 / 越权）。
    ElMessage.error(describeError(e));
    await load();
  } finally {
    batching.value = false;
  }
}

function toggleSelectAll(checked) {
  selected.value = checked ? queue.value.map((entry) => entry.command.commandId) : [];
}

onMounted(load);
</script>
<template>
  <el-card shadow="never" class="panel" v-loading="loading">
    <template #header>
      <div class="head">
        <span class="name">{{ t("approval.queueTitle") }}</span>
        <span class="muted">{{ t("approval.roleHint") }}</span>
        <el-button size="small" @click="load">{{ t("common.refresh") }}</el-button>
      </div>
    </template>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" />

    <div v-if="queue.length > 0" class="batch-bar">
      <el-checkbox :model-value="selectedIds.length === queue.length && queue.length > 0"
                   :indeterminate="selectedIds.length > 0 && selectedIds.length < queue.length"
                   @change="toggleSelectAll">
        {{ t("approval.batchSelectAll") }}
      </el-checkbox>
      <span class="muted">{{ t("approval.batchSelected", { count: selectedIds.length, max: MAX_BATCH }) }}</span>
      <span class="spacer"></span>
      <el-button size="small" type="primary" :disabled="selectedIds.length === 0" :loading="batching"
                 @click="decideBatch(true)">{{ t("approval.batchApprove") }}</el-button>
      <el-button size="small" type="danger" plain :disabled="selectedIds.length === 0" :loading="batching"
                 @click="decideBatch(false)">{{ t("approval.batchReject") }}</el-button>
    </div>

    <div v-for="entry in queue" :key="entry.command.commandId" class="approval-row">
      <div class="row-head">
        <el-checkbox v-model="selected" :value="entry.command.commandId" />
        <span class="mono">{{ entry.command.commandId }}</span>
        <el-tag size="small" type="warning" effect="light">{{ t("approval.pendingTag") }}</el-tag>
        <span class="spacer"></span>
        <el-button size="small" type="primary" :loading="deciding === entry.command.commandId"
                   @click="decide(entry, true)">{{ t("approval.approve") }}</el-button>
        <el-button size="small" type="danger" plain :loading="deciding === entry.command.commandId"
                   @click="decide(entry, false)">{{ t("approval.reject") }}</el-button>
        <el-button size="small" text :loading="deciding === entry.command.commandId"
                   @click="supersede(entry)">{{ t("approval.supersede") }}</el-button>
      </div>
      <el-descriptions :column="2" border size="small" style="margin-top: 8px">
        <el-descriptions-item :label="t('grant.user')">{{ entry.command.userId }}</el-descriptions-item>
        <el-descriptions-item :label="t('grant.operator')">{{ entry.command.operator }}</el-descriptions-item>
        <el-descriptions-item :label="t('grant.reasonLabel')">{{ entry.command.reason }}</el-descriptions-item>
        <el-descriptions-item :label="t('grant.status')">{{ entry.command.status }}</el-descriptions-item>
        <el-descriptions-item :label="t('grant.itemsLabel')" :span="2">
          {{ itemsText(entry.command.items) }}
        </el-descriptions-item>
        <el-descriptions-item :label="t('approval.digest')" :span="2">
          <span class="mono">{{ entry.command.payloadDigest }}</span>
        </el-descriptions-item>
        <el-descriptions-item :label="t('approval.matchedRule')" :span="2">
          <span class="muted">{{ entry.approval.ruleSnapshot || "—" }}</span>
        </el-descriptions-item>
        <el-descriptions-item :label="t('approval.requestedAt')">
          {{ when(entry.approval.createdAtMs) }}
        </el-descriptions-item>
      </el-descriptions>
    </div>

    <el-empty v-if="!error && queue.length === 0" :description="t('approval.empty')" />
    <div class="hint">{{ t("approval.hint") }}</div>
  </el-card>
</template>

<style scoped>
.batch-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px 2px 10px;
  border-bottom: 1px dashed var(--el-border-color-lighter);
  margin-bottom: 12px;
}
.approval-row {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  padding: 10px 12px;
  margin-bottom: 12px;
}
.row-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.spacer {
  flex: 1;
}
</style>
