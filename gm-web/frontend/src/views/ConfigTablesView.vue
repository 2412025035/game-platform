<script setup>
import { onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const error = ref(null);
const disabled = ref(false);
const loading = ref(false);
const uploading = ref(false);
const label = ref("");
const files = ref([]);
const receipt = ref(null);
const stored = ref([]);
const applying = ref("");
const applyResult = ref(null);

async function apply(snapshotId) {
  error.value = null;
  applying.value = snapshotId;
  applyResult.value = null;
  try {
    applyResult.value = await api.applyConfigTable(snapshotId);
    const failed = applyResult.value.failedCount || 0;
    if (failed) {
      ElMessage.warning(t("tables.appliedPartial", { n: failed }));
    } else {
      ElMessage.success(t("tables.appliedAll"));
    }
    await load();
  } catch (e) {
    // 404/400 = 这个环境里没有这份快照，或部署没接库；正文写着原因。
    error.value = describeError(e);
  } finally {
    applying.value = "";
  }
}

async function load() {
  error.value = null;
  loading.value = true;
  try {
    stored.value = await api.configTables();
    disabled.value = false;
  } catch (e) {
    // 404 = 这个部署没开内容表上传（gm.config-tables.enabled=false），不是路径写错。
    if (e.status === 404) {
      disabled.value = true;
      stored.value = [];
    } else {
      error.value = describeError(e);
    }
  } finally {
    loading.value = false;
  }
}

function onChange(file, fileList) {
  // el-upload 自己维护一份列表；这里只保留原始 File（上传时要的是它，不是包装对象）。
  files.value = fileList.map((item) => item.raw).filter(Boolean);
}

function onRemove(file, fileList) {
  files.value = fileList.map((item) => item.raw).filter(Boolean);
}

async function submit() {
  if (!files.value.length) {
    ElMessage.warning(t("tables.needFile"));
    return;
  }
  error.value = null;
  uploading.value = true;
  try {
    receipt.value = await api.uploadConfigTables(label.value.trim(), files.value);
    ElMessage.success(t("tables.storedMessage", { id: receipt.value.snapshotId }));
    await load();
  } catch (e) {
    // 400 NOT_A_SNAPSHOT = 这份 zip 缺清单或被改过；正文写着具体原因。
    error.value = describeError(e);
  } finally {
    uploading.value = false;
  }
}

function copyCommand() {
  if (!receipt.value) {
    return;
  }
  navigator.clipboard.writeText(receipt.value.applyCommand).then(
    () => ElMessage.success(t("tables.copied")),
    () => ElMessage.warning(t("tables.copyFailed")),
  );
}

function formatBytes(bytes) {
  if (bytes == null) {
    return "—";
  }
  if (bytes < 1024) {
    return bytes + " B";
  }
  if (bytes < 1024 * 1024) {
    return (bytes / 1024).toFixed(1) + " KB";
  }
  return (bytes / 1024 / 1024).toFixed(1) + " MB";
}

onMounted(load);
</script>

<template>
  <el-alert v-if="disabled" type="info" show-icon :closable="false"
            :title="t('tables.disabledTitle')"
            :description="t('tables.disabledDescription')" />

  <template v-else>
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false"
              style="margin-bottom: 16px" />

    <!--
      热更边界（后端随应答回 scopeNote，不在前端硬编码）：
      只有清单里的表会被替换，而且只对「按库加载内容表」的进程生效。
      不写清楚的话，操作员会以为「上传成功 = 所有策划配置都热更了」。
    -->
    <el-alert type="warning" show-icon :closable="false" style="margin-bottom: 16px"
              :title="t('tables.scopeTitle')"
              :description="receipt?.scopeNote || t('tables.scopeDescription')" />

    <el-card shadow="never">
      <template #header><span>{{ t("tables.uploadTitle") }}</span></template>
      <el-form label-position="top">
        <el-form-item :label="t('tables.label')">
          <el-input v-model="label" :placeholder="t('tables.labelPlaceholder')" style="max-width: 320px" />
        </el-form-item>
        <el-form-item :label="t('tables.files')">
          <el-upload drag multiple :auto-upload="false" :on-change="onChange" :on-remove="onRemove"
                     accept=".zip,.json">
            <div class="mono">{{ t("tables.dropHint") }}</div>
            <div class="hint">{{ t("tables.dropSubHint") }}</div>
          </el-upload>
        </el-form-item>
      </el-form>
      <el-button type="primary" :loading="uploading" :disabled="!files.length" @click="submit">
        {{ t("tables.uploadButton") }}
      </el-button>
      <div class="hint" style="margin-top: 8px">{{ t("tables.uploadNote") }}</div>
    </el-card>

    <el-card v-if="receipt" shadow="never" style="margin-top: 16px">
      <template #header>
        <div style="display: flex; align-items: center; gap: 8px">
          <span>{{ t("tables.stored") }}</span>
          <el-tag type="success" effect="light">{{ receipt.snapshotId }}</el-tag>
          <span class="spacer" style="flex: 1"></span>
          <el-button size="small" @click="copyCommand">{{ t("tables.copyCommand") }}</el-button>
        </div>
      </template>
      <el-descriptions :column="1" border size="small">
        <el-descriptions-item :label="t('tables.serverPath')">
          <span class="mono">{{ receipt.dir }}</span>
        </el-descriptions-item>
        <el-descriptions-item :label="t('tables.totalBytes')">{{ formatBytes(receipt.bytes) }}</el-descriptions-item>
        <el-descriptions-item :label="t('tables.applyCommand')">
          <span class="mono">{{ receipt.applyCommand }}</span>
        </el-descriptions-item>
      </el-descriptions>
      <el-table :data="receipt.tables" size="small" style="margin-top: 12px">
        <el-table-column prop="table" :label="t('tables.col.table')" width="160"></el-table-column>
        <el-table-column prop="file" :label="t('tables.col.file')"></el-table-column>
        <el-table-column :label="t('tables.col.bytes')" width="120">
          <template #default="{ row }">{{ formatBytes(row.bytes) }}</template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card v-if="applyResult" shadow="never" style="margin-top: 16px">
      <template #header>
        <div style="display: flex; align-items: center; gap: 8px">
          <span>{{ t("tables.appliedTitle") }}</span>
          <el-tag :type="applyResult.failedCount ? 'warning' : 'success'" effect="light">
            {{ applyResult.okCount }} / {{ applyResult.failedCount }}
          </el-tag>
          <span class="mono cell-sub">{{ applyResult.snapshotId }}</span>
        </div>
      </template>
      <el-table :data="applyResult.peers" size="small">
        <el-table-column prop="peer" :label="t('tables.col.peer')" width="200"></el-table-column>
        <el-table-column :label="t('tables.col.result')" width="90">
          <template #default="{ row }">
            <el-tag :type="row.ok ? 'success' : 'danger'" size="small">{{ row.ok ? "ok" : "FAIL" }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="detail" :label="t('tables.col.detail')"></el-table-column>
      </el-table>
      <div class="hint">{{ t("tables.applyNote") }}</div>
    </el-card>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header>
        <div style="display: flex; align-items: center; gap: 8px">
          <span>{{ t("tables.snapshots") }}</span>
          <span class="spacer" style="flex: 1"></span>
          <el-button size="small" :loading="loading" @click="load">{{ t("common.refresh") }}</el-button>
        </div>
      </template>
      <el-empty v-if="!stored.length" :description="t('tables.neverUploaded')" :image-size="56" />
      <el-table v-else :data="stored" size="small">
        <el-table-column :label="t('tables.col.snapshot')" width="140">
          <template #default="{ row }"><span class="mono">{{ row.snapshotId }}</span></template>
        </el-table-column>
        <el-table-column :label="t('tables.serverPath')">
          <template #default="{ row }"><span class="mono">{{ row.dir }}</span></template>
        </el-table-column>
        <el-table-column :label="t('tables.col.tableCount')" width="80">
          <template #default="{ row }">{{ row.tables.length }}</template>
        </el-table-column>
        <el-table-column :label="t('tables.col.bytes')" width="110">
          <template #default="{ row }">{{ formatBytes(row.bytes) }}</template>
        </el-table-column>
        <el-table-column :label="t('tables.apply')" width="190">
          <template #default="{ row }">
            <el-button size="small" type="primary" :loading="applying === row.fullSnapshotId"
                       @click="apply(row.fullSnapshotId)">
              {{ t("tables.apply") }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </template>
</template>
