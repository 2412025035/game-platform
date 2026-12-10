<script setup>
import { computed, onMounted, reactive, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const DAY_MS = 24 * 60 * 60 * 1000;
const HOUR_MS = 60 * 60 * 1000;

const rows = ref([]);
const error = ref(null);
const loading = ref(false);
const tableFilter = ref("");
const disabled = ref(false);

const dialogVisible = ref(false);
const submitting = ref(false);
const dialogError = ref(null);
const form = reactive({ table: "", key: "", value: "", reason: "" });

const hasRows = computed(() => rows.value.length > 0);

/**
 * 「已生效多久」的人读文本。
 *
 * 覆盖不再有到期时刻（2026-12-10），所以「忘了撤销」是唯一残留的风险 ——
 * 这条文案就是让人一眼看出来：活了 30 天的覆盖与刚写 5 分钟的覆盖，处置方式完全不同。
 */
function formatAge(ms) {
  if (ms === null || ms === undefined) {
    return "—";
  }
  if (ms >= DAY_MS) {
    return t("params.ageDays", { days: Math.floor(ms / DAY_MS) });
  }
  if (ms >= HOUR_MS) {
    return t("params.ageHours", { hours: Math.floor(ms / HOUR_MS) });
  }
  return t("params.ageMinutes", { minutes: Math.max(1, Math.floor(ms / 60000)) });
}

function formatMs(ms) {
  if (!ms) {
    return "—";
  }
  const date = new Date(ms);
  const pad = (n) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

async function load() {
  error.value = null;
  loading.value = true;
  try {
    rows.value = await api.configParams(tableFilter.value.trim());
    disabled.value = false;
  } catch (e) {
    // 404 = 这个部署没开参数管理（gm.params.enabled=false），不是路径写错。
    // 把它当成一种正常状态显示，否则运维会去查路由。
    if (e.status === 404) {
      disabled.value = true;
      rows.value = [];
    } else {
      error.value = describeError(e);
    }
  } finally {
    loading.value = false;
  }
}

function openOverride(row) {
  form.table = row.table;
  form.key = row.key;
  form.value = row.effectiveValue ?? "";
  form.reason = "";
  dialogError.value = null;
  dialogVisible.value = true;
}

async function submitOverride() {
  dialogError.value = null;
  if (form.value === null || form.value === undefined) {
    dialogError.value = t("params.valueRequired");
    return;
  }
  submitting.value = true;
  try {
    await api.overrideParam(form.table, form.key, {
      value: String(form.value),
      reason: form.reason,
    });
    ElMessage.success(t("params.saved", { table: form.table, key: form.key }));
    dialogVisible.value = false;
    await load();
  } catch (e) {
    dialogError.value = describeError(e);
  } finally {
    submitting.value = false;
  }
}

async function revoke(row) {
  try {
    await ElMessageBox.confirm(
      t("params.revokeConfirm", {
        table: row.table,
        key: row.key,
        base: row.baseValue ?? t("params.missingBase"),
      }),
      t("params.revokeTitle"),
      { type: "warning", confirmButtonText: t("params.revokeButton"), cancelButtonText: t("common.cancel") },
    );
  } catch (e) {
    return;
  }
  try {
    await api.revokeParam(row.table, row.key);
    ElMessage.success(t("params.revoked"));
    await load();
  } catch (e) {
    if (e.status === 404) {
      ElMessage.warning(t("params.revokeMissing"));
      await load();
    } else {
      error.value = describeError(e);
    }
  }
}

onMounted(load);
</script>

<template>
  <div>
    <el-alert
      v-if="disabled"
      :title="t('params.disabledTitle')"
      type="info"
      show-icon
      :closable="false"
      :description="t('params.disabledDescription')"
      style="margin-bottom: 16px"
    />
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 16px" />

    <div class="toolbar">
      <el-input
        v-model="tableFilter"
        :placeholder="t('params.filterPlaceholder')"
        clearable
        style="max-width: 260px"
        @keyup.enter="load"
      />
      <el-button type="primary" :loading="loading" @click="load">{{ t("common.refresh") }}</el-button>
      <span class="muted">{{ t("params.hint") }}</span>
    </div>

    <el-table :data="rows" v-loading="loading" border stripe :empty-text="t('params.empty')">
      <el-table-column prop="table" :label="t('params.col.table')" width="140" />
      <el-table-column prop="key" :label="t('params.col.key')" width="180" />
      <el-table-column :label="t('params.col.base')" min-width="160">
        <template #default="{ row }">
          <span v-if="row.baseValue === null" class="muted">{{ t("params.missingBase") }}</span>
          <span v-else class="mono">{{ row.baseValue }}</span>
        </template>
      </el-table-column>
      <el-table-column :label="t('params.col.effective')" min-width="140">
        <template #default="{ row }">
          <span class="mono strong">{{ row.effectiveValue }}</span>
          <el-tag v-if="row.overridden" type="warning" size="small" style="margin-left: 8px">
            {{ t("params.overridden") }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column :label="t('params.col.source')" min-width="240">
        <template #default="{ row }">
          <template v-if="row.overridden">
            <div class="mono">{{ row.overrideValue }}</div>
            <div class="muted">{{ row.operator }} · {{ row.reason || t("params.noReason") }}</div>
            <div class="muted">{{ t("params.overrideSince", { time: formatMs(row.overrideAtMs), age: formatAge(row.overrideAgeMs) }) }}</div>
          </template>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column :label="t('params.col.action')" width="200" fixed="right">
        <template #default="{ row }">
          <el-tooltip
            v-if="!row.hotfixAllowed"
            :content="t('params.notHotfix')"
            placement="top"
          >
            <el-button size="small" disabled>{{ t("params.setOverride") }}</el-button>
          </el-tooltip>
          <el-button v-else size="small" type="primary" @click="openOverride(row)">
            {{ t("params.setOverride") }}
          </el-button>
          <el-button v-if="row.overridden" size="small" type="danger" plain @click="revoke(row)">
            {{ t("params.revoke") }}
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="t('params.dialogTitle', { table: form.table, key: form.key })"
               width="520px">
      <el-alert v-if="dialogError" :title="dialogError" type="error" show-icon :closable="false"
                style="margin-bottom: 12px" />
      <el-form label-width="96px">
        <el-form-item :label="t('params.overrideValue')">
          <el-input v-model="form.value" :placeholder="t('params.overrideValuePlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('params.reason')">
          <el-input v-model="form.reason" maxlength="255" show-word-limit
                    :placeholder="t('params.reasonPlaceholder')" />
        </el-form-item>
        <div class="muted" style="padding-left: 96px">{{ t("params.permanentHint") }}</div>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ t("common.cancel") }}</el-button>
        <el-button type="primary" :loading="submitting" @click="submitOverride">{{ t("common.save") }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>
