<script setup>
import { onMounted, ref } from "vue";
import { api, describeError } from "../api.js";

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
        <span class="name">构建与运行环境</span>
        <el-button size="small" @click="load">刷新</el-button>
      </div>
    </template>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" />

    <el-descriptions v-if="info" :column="2" border>
      <el-descriptions-item label="应用">{{ info.name }}</el-descriptions-item>
      <el-descriptions-item label="构建版本">{{ info.version }}</el-descriptions-item>
      <el-descriptions-item label="JDK">{{ info.jdk }}</el-descriptions-item>
      <el-descriptions-item label="Spring">{{ info.springVersion }}</el-descriptions-item>
      <el-descriptions-item label="SLF4J">{{ info.slf4jVersion }}</el-descriptions-item>
      <el-descriptions-item label="启动时刻">{{ when(info.startedAt) }}</el-descriptions-item>
    </el-descriptions>

    <div class="hint">
      这一页只回答「我连的是哪个构建」。主机名、内网地址、库连接串属于排查线索，
      走日志与部署系统，不通过 HTTP 返回给浏览器。
    </div>
  </el-card>
</template>
