<script setup>
import { computed, ref } from "vue";
import { api, describeError } from "../api.js";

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
    error.value = "userId 必须是正整数";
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
</script>

<template>
  <el-card shadow="never" class="panel">
    <template #header><span class="name">查询用户物品</span></template>
    <div class="form-row">
      <el-input v-model="userId" placeholder="userId" clearable style="width: 200px" @keyup.enter="load" />
      <el-button type="primary" :loading="loading" @click="load">查询</el-button>
    </div>
    <div class="hint">
      经 RPC 问<b>用户所有者</b>（游戏服），GM 不直连玩家库。拿不到时回 503 + 原因码，
      <b>不会</b>回空列表 —— 空表只表示「这个用户没有物品行」。
    </div>
  </el-card>

  <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="panel" />

  <el-card v-if="view" shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">用户 {{ view.userId }}</span>
        <span class="muted">来源 {{ view.source }} · 读取于 {{ when(view.readAtMs) }}</span>
      </div>
    </template>

    <el-table :data="view.rows" size="small" :empty-text="'这个用户没有物品行（不代表用户不存在）'">
      <el-table-column prop="type" label="类型" width="120">
        <template #default="{ row }"><el-tag size="small" effect="plain">{{ row.type }}</el-tag></template>
      </el-table-column>
      <el-table-column prop="defineId" label="定义 id" width="140" />
      <el-table-column label="持有量" width="140">
        <template #default="{ row }">
          <span :class="row.amount < 0 ? 'mono' : 'mono'">{{ row.amount }}</span>
          <el-tag v-if="row.amount < 0" size="small" type="danger" effect="plain" style="margin-left: 6px">欠款</el-tag>
        </template>
      </el-table-column>
    </el-table>

    <div class="hint">
      共 {{ totalRows }} 行。读的是持久化值（来源 {{ view.source }}），在线玩家的在途变更会表现为「快照略旧」——
      以 {{ when(view.readAtMs) }} 为准。负数表示欠款，不是「没有」。
    </div>
  </el-card>
</template>
