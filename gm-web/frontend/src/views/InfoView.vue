<script setup>
import { onMounted, ref } from "vue";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const info = ref(null);
const error = ref(null);
const loading = ref(false);

async function load() {
  loading.value = true;
  error.value = null;
  try {
    info.value = await api.info();
  } catch (e) {
    error.value = describeError(e);
  } finally {
    loading.value = false;
  }
}

function when(value) {
  return value ? new Date(value).toLocaleString() : "—";
}

onMounted(load);
</script>

<template>
  <el-card shadow="never" class="panel" v-loading="loading">
    <template #header>
      <div class="head">
        <span class="name">{{ t("info.title") }}</span>
        <el-button size="small" @click="load">{{ t("common.refresh") }}</el-button>
      </div>
    </template>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" />

    <el-descriptions v-if="info" :column="2" border>
      <el-descriptions-item :label="t('info.app')">{{ info.name }}</el-descriptions-item>
      <el-descriptions-item :label="t('info.version')">{{ info.version }}</el-descriptions-item>
      <el-descriptions-item :label="t('info.jdk')">{{ info.jdk }}</el-descriptions-item>
      <el-descriptions-item :label="t('info.spring')">{{ info.springVersion }}</el-descriptions-item>
      <el-descriptions-item :label="t('info.slf4j')">{{ info.slf4jVersion }}</el-descriptions-item>
      <el-descriptions-item :label="t('info.startedAt')">{{ when(info.startedAt) }}</el-descriptions-item>
    </el-descriptions>

    <div class="hint">{{ t("info.hint") }}</div>
  </el-card>
</template>
