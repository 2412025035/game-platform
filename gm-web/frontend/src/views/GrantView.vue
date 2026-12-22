<script setup>
import { computed, onMounted, reactive, ref } from "vue";
import { ElMessage } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const props = defineProps({
  canOperate: { type: Boolean, default: false },
});

const REASONS = ["GM_GRANT", "GM_REDUCE", "ACTIVITY_REWARD", "COMPENSATION"];
const INVALID_PREVIEW_REASONS = new Set([
  "PREVIEW_STALE",
  "PREVIEW_EXPIRED",
  "PREVIEW_DIGEST_MISMATCH",
  "PREVIEW_CONFIRM_CONFLICT",
]);

const form = reactive({
  userId: null,
  reason: "GM_GRANT",
  items: [{ type: "currency", defineId: null, amount: 1 }],
});

const reply = ref(null);
const preview = ref(null);
const error = ref(null);
const submitting = ref(false);

const lookupId = ref("");
const lookup = ref(null);
const lookupError = ref(null);

const pending = ref([]);
const pendingError = ref(null);
const pendingLoading = ref(false);

const canSubmit = computed(() =>
  props.canOperate
  && !submitting.value
  && Number(form.userId) > 0
  && form.items.length > 0
  && form.items.every((row) => Number(row.defineId) > 0 && Number(row.amount) > 0));

function addItem() {
  form.items.push({ type: "currency", defineId: null, amount: 1 });
}

function removeItem(index) {
  form.items.splice(index, 1);
}

function outcomeType(status) {
  return {
    PREVIEW: "warning",
    COMMITTED: "success",
    REJECTED: "danger",
    UNKNOWN: "warning",
    ACCEPTED: "info",
    PROCESSING: "info",
  }[status] || "info";
}

function grantBody() {
  return {
    userId: Number(form.userId),
    reason: form.reason,
    items: form.items.map((row) => ({
      type: row.type,
      defineId: Number(row.defineId),
      amount: Number(row.amount),
    })),
  };
}

async function submitPreview() {
  error.value = null;
  reply.value = null;
  preview.value = null;
  submitting.value = true;
  try {
    preview.value = await api.previewGrant(grantBody());
    if (preview.value.confirmable) {
      ElMessage.success(t("grant.submitted"));
    }
  } catch (e) {
    error.value = describeError(e);
  } finally {
    submitting.value = false;
  }
}

async function confirmCommand(commandId, previewDigest, target) {
  error.value = null;
  lookupError.value = null;
  submitting.value = true;
  try {
    const command = await api.confirmGrant(commandId, previewDigest);
    reply.value = command;
    preview.value = null;
    if (target === "lookup") {
      lookup.value = command;
    }
    ElMessage.success(t("grant.advanced", { status: command.status }));
    await loadPending();
  } catch (e) {
    const message = describeError(e);
    if (INVALID_PREVIEW_REASONS.has(e.reason)) {
      if (target === "lookup") {
        lookup.value = null;
        lookupError.value = message + " " + t("grant.previewExpired");
      } else {
        preview.value = null;
        error.value = message + " " + t("grant.previewExpired");
      }
    } else if (target === "lookup") {
      lookupError.value = message;
    } else {
      error.value = message;
    }
  } finally {
    submitting.value = false;
  }
}

function confirmPreview() {
  if (preview.value) {
    return confirmCommand(preview.value.commandId, preview.value.previewDigest, "preview");
  }
}

function confirmLookupPreview() {
  if (lookup.value) {
    return confirmCommand(lookup.value.commandId, lookup.value.previewDigest, "lookup");
  }
}

async function findByCommand() {
  lookup.value = null;
  lookupError.value = null;
  if (!lookupId.value.trim()) {
    lookupError.value = t("grant.needCommandId");
    return;
  }
  try {
    lookup.value = await api.command(lookupId.value.trim());
  } catch (e) {
    lookupError.value = describeError(e);
  }
}

async function retry(commandId) {
  if (!props.canOperate) {
    return;
  }
  try {
    lookup.value = await api.retry(commandId);
    ElMessage.success(t("grant.advanced", { status: lookup.value.status }));
    await loadPending();
  } catch (e) {
    ElMessage.error(describeError(e));
  }
}

function canRetry(command) {
  return props.canOperate
    && ["ACCEPTED", "UNKNOWN", "PROCESSING"].includes(command.status);
}

function pathLabel(path) {
  return path ? t("grant.path." + path) : "—";
}

function conversionText(row) {
  return row.convertedType
    ? row.convertedType + ":" + row.convertedDefineId + " × " + row.convertedAmount
      + (row.convertedRemainder ? " (" + t("grant.rejected") + ": " + row.convertedRemainder + ")" : "")
    : "—";
}

async function loadPending() {
  pendingLoading.value = true;
  pendingError.value = null;
  try {
    pending.value = await api.unfinished(100);
  } catch (e) {
    pendingError.value = describeError(e);
  } finally {
    pendingLoading.value = false;
  }
}

function when(ms) {
  return ms ? new Date(ms).toLocaleString() : "—";
}

function itemsText(items) {
  return (items || []).map((item) => item.type + ":" + item.defineId + "×" + item.amount)
    .join(t("common.listSeparator"));
}

onMounted(loadPending);
</script>

<template>
  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("grant.title") }}</span>
        <span class="muted">{{ t("grant.roleHint") }}</span>
      </div>
    </template>

    <el-alert v-if="!canOperate" :title="t('grant.viewerHint')" type="info" show-icon :closable="false" />

    <el-form v-if="canOperate" label-position="top">
      <div class="form-row">
        <el-form-item :label="t('grant.userId')" style="width: 200px">
          <el-input v-model="form.userId" :placeholder="t('grant.userIdPlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('grant.reason')" style="width: 220px">
          <el-select v-model="form.reason" filterable allow-create default-first-option>
            <el-option v-for="reason in REASONS" :key="reason" :label="reason" :value="reason" />
          </el-select>
        </el-form-item>
      </div>

      <el-form-item :label="t('grant.items')">
        <div style="width: 100%">
          <div v-for="(row, index) in form.items" :key="index"
               style="display: flex; gap: 8px; margin-bottom: 8px; align-items: center">
            <el-select v-model="row.type" style="width: 140px">
              <el-option :label="t('grant.typeCurrency')" value="currency" />
              <el-option :label="t('grant.typeProp')" value="prop" />
            </el-select>
            <el-input v-model="row.defineId" :placeholder="t('grant.defineIdPlaceholder')" style="width: 140px" />
            <el-input v-model="row.amount" :placeholder="t('grant.amountPlaceholder')" style="width: 140px" />
            <el-button text type="danger" :disabled="form.items.length === 1" @click="removeItem(index)">
              {{ t("common.delete") }}
            </el-button>
          </div>
          <el-button size="small" @click="addItem">{{ t("common.add") }}</el-button>
        </div>
      </el-form-item>

      <el-button type="primary" :disabled="!canSubmit" :loading="submitting" @click="submitPreview">
        {{ t("grant.submit") }}
      </el-button>
    </el-form>

    <div v-if="canOperate" class="hint">{{ t("grant.hint") }}</div>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-top: 12px" />

    <div v-if="preview" class="preview-block">
      <h3>{{ t("grant.previewTitle") }}</h3>
      <el-alert
        :title="preview.confirmable
          ? t('grant.previewReview', { expiresAt: when(preview.expiresAtMs) })
          : t('grant.previewRejected')"
        :type="preview.confirmable ? 'warning' : 'error'"
        show-icon
        :closable="false"
      />
      <el-descriptions :column="2" label-width="132px" border style="margin-top: 12px">
        <el-descriptions-item :label="t('grant.commandId')">
          <span class="mono">{{ preview.commandId || "—" }}</span>
        </el-descriptions-item>
        <el-descriptions-item :label="t('grant.status')">
          <el-tag :type="outcomeType(preview.confirmable ? 'PREVIEW' : 'REJECTED')" effect="light">
            {{ preview.confirmable ? t("grant.previewStatus") : preview.resultCode }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item :label="t('grant.user')">{{ form.userId }}</el-descriptions-item>
        <el-descriptions-item :label="t('grant.reasonLabel')">{{ form.reason }}</el-descriptions-item>
        <el-descriptions-item :label="t('grant.itemsLabel')">{{ itemsText(form.items) }}</el-descriptions-item>
        <el-descriptions-item :label="t('grant.path')">{{ pathLabel(preview.preview.deliveryPath) }}</el-descriptions-item>
        <el-descriptions-item :label="t('grant.cacheInstance')">
          {{ preview.preview.cacheInstanceId || "—" }}
        </el-descriptions-item>
        <el-descriptions-item :label="t('grant.cacheRevision')">
          {{ preview.preview.cacheRevision }}
        </el-descriptions-item>
        <el-descriptions-item :label="t('grant.definitionDigest')">
          <span class="mono">{{ preview.preview.definitionDigest || "—" }}</span>
        </el-descriptions-item>
        <el-descriptions-item v-if="preview.confirmable" :label="t('grant.previewDigest')">
          <span class="mono">{{ preview.previewDigest }}</span>
        </el-descriptions-item>
        <el-descriptions-item v-if="preview.confirmable" :label="t('grant.previewExpires')">
          {{ when(preview.expiresAtMs) }}
        </el-descriptions-item>
      </el-descriptions>
      <el-alert
        v-if="preview.preview.mailNotice"
        :title="preview.preview.mailNotice"
        type="info"
        show-icon
        :closable="false"
        style="margin-top: 12px"
      />
      <el-table :data="preview.preview.rows" size="small" style="margin-top: 12px">
        <el-table-column :label="t('grant.itemsLabel')" min-width="150">
          <template #default="{ row }">{{ row.type }}:{{ row.defineId }}</template>
        </el-table-column>
        <el-table-column prop="currentAmount" :label="t('grant.current')" min-width="120" />
        <el-table-column prop="requested" :label="t('grant.requested')" min-width="100" />
        <el-table-column prop="granted" :label="t('grant.granted')" min-width="110" />
        <el-table-column prop="overflow" :label="t('grant.overflow')" min-width="90" />
        <el-table-column prop="policy" :label="t('grant.policy')" min-width="100" />
        <el-table-column prop="mailed" :label="t('grant.mailed')" min-width="100" />
        <el-table-column :label="t('grant.converted')" min-width="170">
          <template #default="{ row }">{{ conversionText(row) }}</template>
        </el-table-column>
        <el-table-column :label="t('grant.rejected')" min-width="180">
          <template #default="{ row }">{{ row.rejectReason || "—" }}</template>
        </el-table-column>
      </el-table>
      <div v-if="canOperate" class="form-row" style="margin-top: 12px">
        <el-button
          v-if="preview.confirmable"
          type="danger"
          :loading="submitting"
          @click="confirmPreview"
        >
          {{ t("grant.confirm") }}
        </el-button>
        <el-button :disabled="submitting" @click="preview = null">
          {{ t("grant.discardPreview") }}
        </el-button>
      </div>
    </div>

    <el-descriptions v-if="reply" :column="2" border style="margin-top: 12px">
      <el-descriptions-item :label="t('grant.commandId')">
        <span class="mono">{{ reply.commandId }}</span>
      </el-descriptions-item>
      <el-descriptions-item :label="t('grant.status')">
        <el-tag :type="outcomeType(reply.status)" effect="light">{{ reply.status }}</el-tag>
      </el-descriptions-item>
      <el-descriptions-item :label="t('grant.resultCode')">{{ reply.resultCode || "—" }}</el-descriptions-item>
      <el-descriptions-item :label="t('grant.detail')">{{ reply.resultDetail || "—" }}</el-descriptions-item>
    </el-descriptions>
    <el-alert v-if="reply?.status === 'UNKNOWN'" :title="t('grant.unknownHint')" type="warning"
              show-icon :closable="false" style="margin-top: 12px" />
    <el-alert v-else-if="reply?.resultCode === 'MAILED'" :title="t('grant.mailedHint')" type="info"
              show-icon :closable="false" style="margin-top: 12px" />
    <el-alert v-else-if="reply?.status === 'COMMITTED'" :title="t('grant.successHint')" type="success"
              show-icon :closable="false" style="margin-top: 12px" />
    <el-alert v-else-if="reply?.resultCode === 'PREVIEW_STALE'" :title="t('grant.previewStale')" type="warning"
              show-icon :closable="false" style="margin-top: 12px" />
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header><span class="name">{{ t("grant.lookupTitle") }}</span></template>
    <div class="form-row">
      <el-input v-model="lookupId" :placeholder="t('grant.lookupPlaceholder')" clearable style="width: 320px"
                @keyup.enter="findByCommand" />
      <el-button @click="findByCommand">{{ t("common.query") }}</el-button>
      <el-button v-if="lookup?.status === 'PREVIEW' && canOperate && lookup.previewDigest"
                 type="danger" plain :loading="submitting" @click="confirmLookupPreview">
        {{ t("grant.confirm") }}
      </el-button>
      <el-button v-if="lookup && canRetry(lookup)" type="primary" plain @click="retry(lookup.commandId)">
        {{ t("grant.retryOriginal") }}
      </el-button>
    </div>

    <el-alert v-if="lookupError" :title="lookupError" type="error" show-icon :closable="false" style="margin-top: 12px" />

    <el-descriptions v-if="lookup" :column="2" border style="margin-top: 12px">
      <el-descriptions-item :label="t('grant.commandId')">
        <span class="mono">{{ lookup.commandId }}</span>
      </el-descriptions-item>
      <el-descriptions-item :label="t('grant.status')">
        <el-tag :type="outcomeType(lookup.status)" effect="light">{{ lookup.status }}</el-tag>
      </el-descriptions-item>
      <el-descriptions-item :label="t('grant.user')">{{ lookup.userId }}</el-descriptions-item>
      <el-descriptions-item :label="t('grant.operator')">{{ lookup.operator }}</el-descriptions-item>
      <el-descriptions-item :label="t('grant.reasonLabel')">{{ lookup.reason }}</el-descriptions-item>
      <el-descriptions-item :label="t('grant.itemsLabel')">{{ itemsText(lookup.items) }}</el-descriptions-item>
      <el-descriptions-item v-if="lookup.deliveryPath" :label="t('grant.path')">
        {{ pathLabel(lookup.deliveryPath) }}
      </el-descriptions-item>
      <el-descriptions-item v-if="lookup.previewExpiresAtMs" :label="t('grant.previewExpires')">
        {{ when(lookup.previewExpiresAtMs) }}
      </el-descriptions-item>
      <el-descriptions-item :label="t('grant.resultCode')">{{ lookup.resultCode || "—" }}</el-descriptions-item>
      <el-descriptions-item :label="t('grant.detail')">{{ lookup.resultDetail || "—" }}</el-descriptions-item>
      <el-descriptions-item :label="t('grant.attempts')">{{ lookup.attemptCount }}</el-descriptions-item>
      <el-descriptions-item :label="t('grant.updatedAt')">{{ when(lookup.updatedAtMs) }}</el-descriptions-item>
    </el-descriptions>
    <pre v-if="lookup?.previewResult" class="preview-text">{{ lookup.previewResult }}</pre>
    <el-alert v-if="lookup?.status === 'UNKNOWN'" :title="t('grant.unknownHint')" type="warning"
              show-icon :closable="false" style="margin-top: 12px" />
    <el-alert v-else-if="lookup?.resultCode === 'MAILED'" :title="t('grant.mailedHint')" type="info"
              show-icon :closable="false" style="margin-top: 12px" />
    <el-alert v-else-if="lookup?.resultCode === 'PREVIEW_STALE'" :title="t('grant.previewStale')" type="warning"
              show-icon :closable="false" style="margin-top: 12px" />
  </el-card>

  <el-card shadow="never" class="panel" v-loading="pendingLoading">
    <template #header>
      <div class="head">
        <span class="name">{{ t("grant.pendingTitle") }}</span>
        <el-button size="small" @click="loadPending">{{ t("common.refresh") }}</el-button>
      </div>
    </template>

    <el-alert v-if="pendingError" :title="pendingError" type="error" show-icon :closable="false" />

    <div class="hint" style="margin-bottom: 8px">{{ t("grant.retryTitle") }}</div>
    <el-table :data="pending" size="small" :empty-text="t('grant.pendingEmpty')">
      <el-table-column :label="t('grant.col.commandId')" min-width="220">
        <template #default="{ row }"><span class="mono">{{ row.commandId }}</span></template>
      </el-table-column>
      <el-table-column prop="userId" :label="t('grant.col.user')" width="110" />
      <el-table-column :label="t('grant.col.status')" width="130">
        <template #default="{ row }">
          <el-tag size="small" :type="outcomeType(row.status)" effect="light">{{ row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column :label="t('grant.col.items')" min-width="220">
        <template #default="{ row }"><span class="muted">{{ itemsText(row.items) }}</span></template>
      </el-table-column>
      <el-table-column prop="attemptCount" :label="t('grant.col.attempts')" width="80" />
      <el-table-column v-if="canOperate" :label="t('grant.col.action')" width="110">
        <template #default="{ row }">
          <el-button size="small" text type="primary" @click="retry(row.commandId)">{{ t("common.retry") }}</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div class="hint">{{ t("grant.pendingHint") }}</div>
  </el-card>
</template>

<style scoped>
.preview-block {
  margin-top: 20px;
}

.preview-block h3 {
  margin: 0 0 12px;
  font-size: 16px;
}

.preview-block :deep(.el-descriptions__label) {
  min-width: 132px !important;
}

.preview-text {
  max-height: 260px;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  padding: 12px;
  background: var(--el-fill-color-light);
  border-radius: 4px;
}
</style>
