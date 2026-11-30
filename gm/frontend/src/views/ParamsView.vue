<script setup>
import { computed, onMounted, reactive, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { api, describeError } from "../api.js";

const DAY_MS = 24 * 60 * 60 * 1000;

const rows = ref([]);
const error = ref(null);
const loading = ref(false);
const tableFilter = ref("");
const disabled = ref(false);

const dialogVisible = ref(false);
const submitting = ref(false);
const dialogError = ref(null);
const form = reactive({ table: "", key: "", value: "", reason: "", expireAt: null });

const hasRows = computed(() => rows.value.length > 0);

function defaultExpire() {
  return new Date(Date.now() + DAY_MS);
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
  form.expireAt = defaultExpire();
  dialogError.value = null;
  dialogVisible.value = true;
}

async function submitOverride() {
  dialogError.value = null;
  if (form.value === null || form.value === undefined) {
    dialogError.value = "值不能为空（空串是合法的值，但必须显式给）";
    return;
  }
  submitting.value = true;
  try {
    await api.overrideParam(form.table, form.key, {
      value: String(form.value),
      reason: form.reason,
      expireAtMs: form.expireAt ? form.expireAt.getTime() : null,
    });
    ElMessage.success("已保存：" + form.table + "." + form.key);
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
      `撤销后 ${row.table}.${row.key} 会回到 base 值 ${row.baseValue ?? "（导出里没有这个键）"}`,
      "撤销覆盖",
      { type: "warning", confirmButtonText: "撤销", cancelButtonText: "取消" },
    );
  } catch (e) {
    return;
  }
  try {
    await api.revokeParam(row.table, row.key);
    ElMessage.success("已撤销");
    await load();
  } catch (e) {
    if (e.status === 404) {
      ElMessage.warning("这个键当前没有生效覆盖（可能已到期或被别人撤销）");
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
      title="参数管理未启用"
      type="info"
      show-icon
      :closable="false"
      description="这个部署没有开启运营参数管理（gm.params.enabled=false）。它需要单独的 platform_config 库连接与热改白名单。"
      style="margin-bottom: 16px"
    />
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 16px" />

    <div class="toolbar">
      <el-input
        v-model="tableFilter"
        placeholder="只看某张表（留空 = 全部）"
        clearable
        style="max-width: 260px"
        @keyup.enter="load"
      />
      <el-button type="primary" :loading="loading" @click="load">刷新</el-button>
      <span class="muted">
        生效值 = 覆盖 ?? base；覆盖必须带到期时刻（默认 24 小时，最长 30 天）
      </span>
    </div>

    <el-table :data="rows" v-loading="loading" border stripe empty-text="没有参数（或导出还没写入 base）">
      <el-table-column prop="table" label="表" width="140" />
      <el-table-column prop="key" label="键" width="180" />
      <el-table-column label="base（导出）" min-width="160">
        <template #default="{ row }">
          <span v-if="row.baseValue === null" class="muted">（导出里没有这个键）</span>
          <span v-else class="mono">{{ row.baseValue }}</span>
        </template>
      </el-table-column>
      <el-table-column label="生效值" min-width="140">
        <template #default="{ row }">
          <span class="mono strong">{{ row.effectiveValue }}</span>
          <el-tag v-if="row.overridden" type="warning" size="small" style="margin-left: 8px">被覆盖</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="覆盖来源" min-width="240">
        <template #default="{ row }">
          <template v-if="row.overridden">
            <div class="mono">{{ row.overrideValue }}</div>
            <div class="muted">{{ row.operator }} · {{ row.reason || "（未写原因）" }}</div>
            <div class="muted">到期 {{ formatMs(row.expireAtMs) }}</div>
          </template>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="200" fixed="right">
        <template #default="{ row }">
          <el-tooltip
            v-if="!row.hotfixAllowed"
            content="这个键不在热改白名单里：由导出流程管理，要改就得发版"
            placement="top"
          >
            <el-button size="small" disabled>设置覆盖</el-button>
          </el-tooltip>
          <el-button v-else size="small" type="primary" @click="openOverride(row)">设置覆盖</el-button>
          <el-button v-if="row.overridden" size="small" type="danger" plain @click="revoke(row)">撤销</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="`设置覆盖：${form.table}.${form.key}`" width="520px">
      <el-alert v-if="dialogError" :title="dialogError" type="error" show-icon :closable="false"
                style="margin-bottom: 12px" />
      <el-form label-width="96px">
        <el-form-item label="覆盖值">
          <el-input v-model="form.value" placeholder="字符串原样入库" />
        </el-form-item>
        <el-form-item label="原因">
          <el-input v-model="form.reason" maxlength="255" show-word-limit placeholder="工单号或一句话说明" />
        </el-form-item>
        <el-form-item label="到期时刻">
          <el-date-picker v-model="form.expireAt" type="datetime" placeholder="默认 24 小时后" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitOverride">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>
