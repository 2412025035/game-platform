<script setup>
import { computed, onMounted, reactive, ref } from "vue";
import { ElMessage } from "element-plus";
import { api, describeError } from "../api.js";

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
    ElMessage.success("已提交：" + reply.value.status);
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
    lookupError.value = "先填命令 id";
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
    ElMessage.success("已推进：" + lookup.value.status);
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
  return (items || []).map((item) => item.type + ":" + item.defineId + "×" + item.amount).join("，");
}

onMounted(loadPending);
</script>

<template>
  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">发起发放</span>
        <span class="muted">需要 GM_OPERATOR 角色</span>
      </div>
    </template>

    <el-form label-position="top">
      <div class="form-row">
        <el-form-item label="userId" style="width: 200px">
          <el-input v-model="form.userId" placeholder="正整数" />
        </el-form-item>
        <el-form-item label="原因" style="width: 220px">
          <el-select v-model="form.reason" filterable allow-create default-first-option>
            <el-option v-for="reason in REASONS" :key="reason" :label="reason" :value="reason" />
          </el-select>
        </el-form-item>
      </div>

      <el-form-item label="物品">
        <div style="width: 100%">
          <div v-for="(row, index) in form.items" :key="index"
               style="display: flex; gap: 8px; margin-bottom: 8px; align-items: center">
            <el-select v-model="row.type" style="width: 140px">
              <el-option label="currency（货币）" value="currency" />
              <el-option label="prop（道具）" value="prop" />
            </el-select>
            <el-input v-model="row.defineId" placeholder="定义 id" style="width: 140px" />
            <el-input v-model="row.amount" placeholder="数量" style="width: 140px" />
            <el-button text type="danger" :disabled="form.items.length === 1" @click="removeItem(index)">
              删除
            </el-button>
          </div>
          <el-button size="small" @click="addItem">添加一项</el-button>
        </div>
      </el-form-item>

      <el-button type="primary" :disabled="!canSubmit" :loading="submitting" @click="submit">提交发放</el-button>
    </el-form>

    <div class="hint">
      命令身份由 GM 生成并随请求携带（服务端只校验与判重）。业务拒绝是正常结论（HTTP 200 +
      <code>REJECTED</code>），只有部署故障才是 503 —— 后者值得按原命令重试，前者应当归档。
    </div>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-top: 12px" />

    <el-descriptions v-if="reply" :column="2" border style="margin-top: 12px">
      <el-descriptions-item label="命令 id"><span class="mono">{{ reply.commandId }}</span></el-descriptions-item>
      <el-descriptions-item label="状态">
        <el-tag :type="outcomeType(reply.status)" effect="light">{{ reply.status }}</el-tag>
      </el-descriptions-item>
      <el-descriptions-item label="结论码">{{ reply.resultCode || "—" }}</el-descriptions-item>
      <el-descriptions-item label="说明">{{ reply.resultDetail || "—" }}</el-descriptions-item>
    </el-descriptions>
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header><span class="name">按命令 id 查询 / 推进</span></template>
    <div class="form-row">
      <el-input v-model="lookupId" placeholder="commandId" clearable style="width: 320px" @keyup.enter="findByCommand" />
      <el-button @click="findByCommand">查询</el-button>
      <el-button v-if="lookup" type="primary" plain @click="retry(lookup.commandId)">按原身份重试</el-button>
    </div>

    <el-alert v-if="lookupError" :title="lookupError" type="error" show-icon :closable="false" style="margin-top: 12px" />

    <el-descriptions v-if="lookup" :column="2" border style="margin-top: 12px">
      <el-descriptions-item label="命令 id"><span class="mono">{{ lookup.commandId }}</span></el-descriptions-item>
      <el-descriptions-item label="状态">
        <el-tag :type="outcomeType(lookup.status)" effect="light">{{ lookup.status }}</el-tag>
      </el-descriptions-item>
      <el-descriptions-item label="用户">{{ lookup.userId }}</el-descriptions-item>
      <el-descriptions-item label="操作员">{{ lookup.operator }}</el-descriptions-item>
      <el-descriptions-item label="原因">{{ lookup.reason }}</el-descriptions-item>
      <el-descriptions-item label="物品">{{ itemsText(lookup.items) }}</el-descriptions-item>
      <el-descriptions-item label="结论码">{{ lookup.resultCode || "—" }}</el-descriptions-item>
      <el-descriptions-item label="说明">{{ lookup.resultDetail || "—" }}</el-descriptions-item>
      <el-descriptions-item label="派发次数">{{ lookup.attemptCount }}</el-descriptions-item>
      <el-descriptions-item label="更新时间">{{ when(lookup.updatedAtMs) }}</el-descriptions-item>
    </el-descriptions>
  </el-card>

  <el-card shadow="never" class="panel" v-loading="pendingLoading">
    <template #header>
      <div class="head">
        <span class="name">未定案的命令</span>
        <el-button size="small" @click="loadPending">刷新</el-button>
      </div>
    </template>

    <el-alert v-if="pendingError" :title="pendingError" type="error" show-icon :closable="false" />

    <el-table :data="pending" size="small" empty-text="没有待处理的命令">
      <el-table-column label="命令 id" min-width="220">
        <template #default="{ row }"><span class="mono">{{ row.commandId }}</span></template>
      </el-table-column>
      <el-table-column prop="userId" label="用户" width="110" />
      <el-table-column label="状态" width="130">
        <template #default="{ row }">
          <el-tag size="small" :type="outcomeType(row.status)" effect="light">{{ row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="物品" min-width="220">
        <template #default="{ row }"><span class="muted">{{ itemsText(row.items) }}</span></template>
      </el-table-column>
      <el-table-column prop="attemptCount" label="次数" width="80" />
      <el-table-column label="操作" width="110">
        <template #default="{ row }">
          <el-button size="small" text type="primary" @click="retry(row.commandId)">重试</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div class="hint">
      <code>UNKNOWN</code> 表示没拿到结论（超时/中断），要按原命令 id 重查；
      <code>PROCESSING</code> 未过租约时不重发。自动重放不做 —— 那会替运维判断「这笔奖励该不该发」。
    </div>
  </el-card>
</template>
