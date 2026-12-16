<script setup>
import { onMounted, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const rules = ref([]);
const loading = ref(false);
const error = ref(null);
const draft = ref("");
const importing = ref(false);

async function load() {
  loading.value = true;
  error.value = null;
  try {
    rules.value = await api.approvalRules();
  } catch (e) {
    error.value = describeError(e);
  } finally {
    loading.value = false;
  }
}

async function exportRules() {
  try {
    draft.value = await api.exportApprovalRules();
    ElMessage.success(t("approvalRules.exported"));
  } catch (e) {
    ElMessage.error(describeError(e));
  }
}

async function importRules() {
  if (!draft.value.trim()) {
    ElMessage.warning(t("approvalRules.needContent"));
    return;
  }
  try {
    await ElMessageBox.confirm(t("approvalRules.confirmReplace"),
      t("approvalRules.importTitle"), { type: "warning" });
  } catch (e) {
    return;
  }
  importing.value = true;
  try {
    rules.value = await api.importApprovalRules(draft.value);
    ElMessage.success(t("approvalRules.imported", { n: rules.value.length }));
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    importing.value = false;
  }
}

function fmt(value) {
  return value === null || value === undefined ? "—" : value;
}

onMounted(load);
</script>

<template>
  <el-card shadow="never" class="panel" v-loading="loading">
    <template #header>
      <div class="head">
        <span class="name">{{ t("approvalRules.title") }}</span>
        <span class="muted">{{ t("approvalRules.roleHint") }}</span>
        <el-button size="small" @click="load">{{ t("common.refresh") }}</el-button>
      </div>
    </template>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" />

    <el-table :data="rules" size="small" :empty-text="t('approvalRules.empty')">
      <el-table-column prop="ruleId" label="id" width="70" />
      <el-table-column :label="t('approvalRules.col.type')" width="120">
        <template #default="{ row }">{{ fmt(row.itemType) }}</template>
      </el-table-column>
      <el-table-column :label="t('approvalRules.col.defineId')" width="110">
        <template #default="{ row }">{{ fmt(row.defineId) }}</template>
      </el-table-column>
      <el-table-column :label="t('approvalRules.col.amount')" width="130">
        <template #default="{ row }">{{ fmt(row.amountAtLeast) }}</template>
      </el-table-column>
      <el-table-column :label="t('approvalRules.col.always')" width="110">
        <template #default="{ row }">
          <el-tag v-if="row.alwaysApprove" size="small" type="danger" effect="light">always</el-tag>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column :label="t('approvalRules.col.enabled')" width="100">
        <template #default="{ row }">
          <el-tag size="small" :type="row.enabled ? 'success' : 'info'" effect="light">
            {{ row.enabled ? t("approvalRules.on") : t("approvalRules.off") }}
          </el-tag>
        </template>
      </el-table-column>
    </el-table>

    <div class="hint">{{ t("approvalRules.hint") }}</div>

    <div class="editor">
      <div class="head">
        <span class="name">{{ t("approvalRules.editorTitle") }}</span>
        <span class="spacer"></span>
        <el-button size="small" @click="exportRules">{{ t("approvalRules.export") }}</el-button>
        <el-button size="small" type="primary" :loading="importing" @click="importRules">
          {{ t("approvalRules.import") }}
        </el-button>
      </div>
      <el-input v-model="draft" type="textarea" :rows="10" class="mono"
                :placeholder="t('approvalRules.placeholder')" />
      <div class="hint">{{ t("approvalRules.importHint") }}</div>
    </div>
  </el-card>
</template>

<style scoped>
.editor {
  margin-top: 16px;
}
.head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}
.spacer {
  flex: 1;
}
</style>
