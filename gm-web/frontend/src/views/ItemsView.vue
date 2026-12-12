<script setup>
import { computed, ref } from "vue";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const userId = ref("");
const view = ref(null);
const error = ref(null);
const loading = ref(false);

const totalRows = computed(() => (view.value && view.value.rows ? view.value.rows.length : 0));

async function load() {
  error.value = null;
  view.value = null;
  const id = Number(userId.value);
  if (!Number.isInteger(id) || id <= 0) {
    error.value = t("items.invalidId");
    return;
  }
  loading.value = true;
  try {
    view.value = await api.userItems(id);
  } catch (e) {
    error.value = describeError(e);
  } finally {
    loading.value = false;
  }
}

function when(ms) {
  return ms ? new Date(ms).toLocaleString() : "—";
}

function triState(value, yesKey, noKey) {
  if (value === true) return t(yesKey);
  if (value === false) return t(noKey);
  return t("items.unknown");
}

function revision(view) {
  return view.revision == null
    ? t("items.revision.none")
    : t("items.revision.value", { revision: view.revision, scope: view.revisionScope });
}
</script>

<template>
  <el-card shadow="never" class="panel">
    <template #header><span class="name">{{ t("items.title") }}</span></template>
    <div class="form-row">
      <el-input v-model="userId" :placeholder="t('items.userIdPlaceholder')" clearable style="width: 200px"
                @keyup.enter="load" />
      <el-button type="primary" :loading="loading" @click="load">{{ t("common.query") }}</el-button>
    </div>
    <div class="hint">{{ t("items.hint") }}</div>
  </el-card>

  <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="panel" />

  <el-card v-if="view" shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("items.user", { id: view.userId }) }}</span>
        <span class="muted">{{ t("items.source", { source: view.source, time: when(view.readAtMs) }) }}</span>
      </div>
      <div class="hint">
        {{ t("items.online") }}：{{ triState(view.online, "items.online.yes", "items.online.no") }}
        · {{ t("items.userExists") }}：{{ triState(view.userExists, "items.exists.yes", "items.exists.no") }}
        · {{ revision(view) }}
      </div>
      <el-alert v-if="view.userExists === false" :title="t('items.userMissing')" type="warning"
                :closable="false" show-icon />
    </template>

    <el-table :data="view.rows" size="small" :empty-text="t('items.empty')">
      <el-table-column prop="type" :label="t('items.col.type')" width="120">
        <template #default="{ row }"><el-tag size="small" effect="plain">{{ row.type }}</el-tag></template>
      </el-table-column>
      <el-table-column prop="defineId" :label="t('items.col.defineId')" width="140" />
      <el-table-column :label="t('items.col.amount')" width="140">
        <template #default="{ row }">
          <span class="mono">{{ row.amount }}</span>
          <el-tag v-if="row.amount < 0" size="small" type="danger" effect="plain" style="margin-left: 6px">
            {{ t("items.debt") }}
          </el-tag>
        </template>
      </el-table-column>
    </el-table>

    <div class="hint">
      {{ t("items.summary", { n: totalRows, source: view.source, time: when(view.readAtMs), scope: view.revisionScope }) }}
    </div>
  </el-card>
</template>
