<script setup>
/**
 * 客户端资源发布：app × group 矩阵 + 提升/回滚 + 发布流水。
 *
 * <p>页面只改「组 → buildId」指针，不搬资源：放量是把 canary 组的内容复制到 default，
 * 回滚是把组指回旧版本。目标组已有不同版本时后端拒绝，需要显式勾选覆盖。
 */
import { computed, onMounted, reactive, ref } from "vue";
import { ElMessage } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const matrix = ref(null);
const journal = ref([]);
const error = ref(null);
const loading = ref(false);
const busy = ref(false);

const form = reactive({ appId: "", fromGroup: "", toGroup: "", force: false, reason: "" });

const appIds = computed(() => {
  const apps = Object.keys(matrix.value?.apps || {});
  return matrix.value?.shell ? ["shell", ...apps] : apps;
});

const groupOptions = computed(() => {
  if (form.appId === "shell") {
    // 外壳只有一个清单，没有组维度：这里不提供提升。
    return [];
  }
  return Object.keys(matrix.value?.apps?.[form.appId] || {}).sort();
});

function when(ms) {
  return ms ? new Date(Number(ms)).toLocaleString() : "—";
}

function bytes(value) {
  const n = Number(value || 0);
  if (n < 1024) return n + " B";
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + " KB";
  return (n / 1024 / 1024).toFixed(1) + " MB";
}

async function load() {
  loading.value = true;
  error.value = null;
  try {
    matrix.value = await api.assetReleaseMatrix();
    journal.value = await api.assetReleaseJournal(50);
  } catch (e) {
    error.value = describeError(e);
  } finally {
    loading.value = false;
  }
}

async function promote() {
  if (!form.appId || !form.fromGroup || !form.toGroup) {
    ElMessage.warning(t("assetRelease.needFields"));
    return;
  }
  busy.value = true;
  try {
    const result = await api.promoteAssetRelease({
      appId: form.appId,
      fromGroup: form.fromGroup,
      toGroup: form.toGroup,
      force: form.force,
      reason: form.reason,
    });
    if (result.ok) {
      ElMessage.success(t("assetRelease.promoted"));
      form.reason = "";
      form.force = false;
      await load();
    } else {
      // 冲突 / 无变化 / 源为空都是「业务拒绝」：如实展示后端原因，而不是当成功。
      ElMessage.warning(`${result.reason}: ${result.message}`);
    }
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = false;
  }
}

onMounted(load);
</script>

<template>
  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("assetRelease.matrix") }}</span>
        <span class="muted">{{ t("assetRelease.matrixHint") }}</span>
        <span style="flex: 1"></span>
        <el-button size="small" :loading="loading" @click="load">{{ t("common.refresh") }}</el-button>
      </div>
    </template>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 12px" />

    <div v-if="matrix" class="muted" style="margin-bottom: 8px">
      {{ t("assetRelease.defaultGroup") }}: <b>{{ matrix.defaultGroup }}</b>
      <span v-if="matrix.shell"> · {{ t("assetRelease.shell") }}: <code>{{ matrix.shell.buildId }}</code></span>
    </div>

    <el-table :data="Object.entries(matrix?.apps || {}).map(([appId, groups]) => ({ appId, groups }))"
              size="small" :empty-text="t('assetRelease.empty')">
      <el-table-column prop="appId" :label="t('assetRelease.app')" width="160" />
      <el-table-column :label="t('assetRelease.groups')">
        <template #default="{ row }">
          <div class="groups">
            <el-tag v-for="(entry, group) in row.groups" :key="group" size="small" effect="plain"
                    :type="group === matrix?.defaultGroup ? 'success' : 'info'">
              {{ group }} → {{ entry.buildId }}（{{ entry.fileCount }} · {{ bytes(entry.totalBytes) }}）
            </el-tag>
          </div>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("assetRelease.promote") }}</span>
        <span class="muted">{{ t("assetRelease.promoteHint") }}</span>
      </div>
    </template>
    <div class="form-row">
      <el-select v-model="form.appId" :placeholder="t('assetRelease.app')" style="width: 160px"
                 @change="form.fromGroup = ''; form.toGroup = ''">
        <el-option v-for="id in appIds" :key="id" :label="id" :value="id" />
      </el-select>
      <el-select v-model="form.fromGroup" :placeholder="t('assetRelease.fromGroup')" style="width: 160px">
        <el-option v-for="g in groupOptions" :key="g" :label="g" :value="g" />
      </el-select>
      <el-select v-model="form.toGroup" :placeholder="t('assetRelease.toGroup')" style="width: 160px">
        <el-option v-for="g in groupOptions" :key="g" :label="g" :value="g" />
      </el-select>
      <el-input v-model="form.reason" :placeholder="t('assetRelease.reason')" style="width: 240px" />
      <el-checkbox v-model="form.force">{{ t("assetRelease.force") }}</el-checkbox>
      <el-button type="primary" :loading="busy" :disabled="form.appId === 'shell'" @click="promote">
        {{ t("assetRelease.submit") }}
      </el-button>
    </div>
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("assetRelease.journal") }}</span>
        <span class="muted">{{ t("assetRelease.journalHint") }}</span>
      </div>
    </template>
    <el-table :data="journal" size="small" :empty-text="t('assetRelease.journalEmpty')">
      <el-table-column :label="t('assetRelease.when')" width="170">
        <template #default="{ row }">{{ when(row.atMs) }}</template>
      </el-table-column>
      <el-table-column prop="operator" :label="t('assetRelease.operator')" width="110" />
      <el-table-column prop="appId" :label="t('assetRelease.app')" width="120" />
      <el-table-column :label="t('assetRelease.change')" width="220">
        <template #default="{ row }">{{ row.fromGroup }} → {{ row.toGroup }}</template>
      </el-table-column>
      <el-table-column prop="buildId" :label="t('assetRelease.build')" min-width="200" />
      <el-table-column prop="reason" :label="t('assetRelease.reason')" min-width="160" />
      <el-table-column :label="t('assetRelease.force')" width="90">
        <template #default="{ row }">
          <el-tag v-if="row.force" type="warning" size="small" effect="plain">{{ t("assetRelease.forced") }}</el-tag>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
    </el-table>
  </el-card>
</template>

<style scoped>
.panel {
  margin-bottom: 16px;
}
.head {
  display: flex;
  align-items: center;
  gap: 10px;
}
.name {
  font-weight: 600;
}
.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.form-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}
.groups {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
</style>
