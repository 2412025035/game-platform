<script setup>
import { computed, onMounted, reactive, ref } from "vue";
import { ElMessage } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const REASONS = ["GM_GRANT", "GM_REDUCE", "ACTIVITY_REWARD", "COMPENSATION"];

const form = reactive({
  userId: null,
  reason: "GM_GRANT",
  items: [{ type: "currency", defineId: null, amount: 1 }],
});

const reply = ref(null);
const error = ref(null);
const submitting = ref(false);

const lookupId = ref("");
const lookup = ref(null);
const lookupError = ref(null);

const pending = ref([]);
const pendingError = ref(null);
const pendingLoading = ref(false);

const canSubmit = computed(() =>
  !submitting.value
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
  return { COMMITTED: "success", REJECTED: "danger", UNKNOWN: "warning", ACCEPTED: "info", PROCESSING: "info" }[status] || "info";
}

async function submit() {
  error.value = null;
  reply.value = null;
  submitting.value = true;
  try {
    reply.value = await api.grant({
      userId: Number(form.userId),
      reason: form.reason,
      items: form.items.map((row) => ({
        type: row.type,
        defineId: Number(row.defineId),
        amount: Number(row.amount),
      })),
    });
    ElMessage.success(t("grant.submitted", { status: reply.value.status }));
    await loadPending();
  } catch (e) {
    error.value = describeError(e);
  } finally {
    submitting.value = false;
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
  try {
    lookup.value = await api.retry(commandId);
    ElMessage.success(t("grant.advanced", { status: lookup.value.status }));
    await loadPending();
  } catch (e) {
    ElMessage.error(describeError(e));
  }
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

    <el-form label-position="top">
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

      <el-button type="primary" :disabled="!canSubmit" :loading="submitting" @click="submit">
        {{ t("grant.submit") }}
      </el-button>
    </el-form>

    <div class="hint">{{ t("grant.hint") }}</div>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-top: 12px" />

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
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header><span class="name">{{ t("grant.lookupTitle") }}</span></template>
    <div class="form-row">
      <el-input v-model="lookupId" :placeholder="t('grant.lookupPlaceholder')" clearable style="width: 320px"
                @keyup.enter="findByCommand" />
      <el-button @click="findByCommand">{{ t("common.query") }}</el-button>
      <el-button v-if="lookup" type="primary" plain @click="retry(lookup.commandId)">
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
      <el-descriptions-item :label="t('grant.resultCode')">{{ lookup.resultCode || "—" }}</el-descriptions-item>
      <el-descriptions-item :label="t('grant.detail')">{{ lookup.resultDetail || "—" }}</el-descriptions-item>
      <el-descriptions-item :label="t('grant.attempts')">{{ lookup.attemptCount }}</el-descriptions-item>
      <el-descriptions-item :label="t('grant.updatedAt')">{{ when(lookup.updatedAtMs) }}</el-descriptions-item>
    </el-descriptions>
  </el-card>

  <el-card shadow="never" class="panel" v-loading="pendingLoading">
    <template #header>
      <div class="head">
        <span class="name">{{ t("grant.pendingTitle") }}</span>
        <el-button size="small" @click="loadPending">{{ t("common.refresh") }}</el-button>
      </div>
    </template>

    <el-alert v-if="pendingError" :title="pendingError" type="error" show-icon :closable="false" />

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
      <el-table-column :label="t('grant.col.action')" width="110">
        <template #default="{ row }">
          <el-button size="small" text type="primary" @click="retry(row.commandId)">{{ t("common.retry") }}</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div class="hint">{{ t("grant.pendingHint") }}</div>
  </el-card>
</template>
