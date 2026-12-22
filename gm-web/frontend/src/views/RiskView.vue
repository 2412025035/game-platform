<script setup>
import { computed, onMounted, reactive, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const ENTITY_TYPES = ["ACCOUNT", "DEVICE", "IP", "USER"];
const ACTIONS = ["OBSERVE", "THROTTLE", "RESTRICT", "CHALLENGE", "REVIEW", "BAN", "UNBAN"];

const overview = ref(null);
const stats = ref(null);
const enqueueForm = reactive({ entityType: "ACCOUNT", entityId: "", level: "L3", reason: "", signals: "" });
const reviews = ref([]);
const whitelist = ref([]);
const denies = ref([]);
const appeals = ref([]);
const history = ref([]);
const error = ref(null);
const loading = ref(false);
const busy = ref("");
const environment = ref("");

const filter = reactive({ status: "PENDING", entityType: "", entityId: "" });
const actionForm = reactive({
  entityType: "ACCOUNT", entityId: "", action: "OBSERVE", reason: "", evidence: "", expireHours: null,
  group: "default",
});
const whitelistForm = reactive({ entityType: "ACCOUNT", entityId: "", reason: "", expireHours: 24 });
const denyForm = reactive({ entityType: "ACCOUNT", entityId: "", reason: "", untilHours: 24 });
const appealForm = reactive({ entityType: "ACCOUNT", entityId: "", userId: null, content: "", group: "default" });
const batchForm = reactive({ entityType: "ACCOUNT", action: "BAN", reason: "", expireHours: 24, idsText: "" });
const batchResult = ref(null);

function when(ms) {
  return ms ? new Date(ms).toLocaleString() : "—";
}

function entityLabel(type) {
  return t("risk.entity." + String(type || "").toLowerCase());
}

function statusLabel(status) {
  return t("risk.status." + status);
}

function percent(ratio) {
  return (Number(ratio || 0) * 100).toFixed(1) + "%";
}

function summary(counts) {
  const entries = Object.entries(counts || {});
  return entries.length === 0 ? "—" : entries.map(([k, v]) => k + " " + v).join(" · ");
}

// 分布只在该部署实现了 breakdownSince 时才有内容（假实现/旧后端返回空）。
const hasBreakdown = computed(() => {
  const b = stats.value?.breakdown;
  return !!b && (Object.keys(b.byLevel || {}).length > 0 || Object.keys(b.bySource || {}).length > 0);
});

// 按组统计：新旧后端都安全（缺字段时返回空）。
const groupStats = computed(() => stats.value?.groups || {});
const groupNames = computed(() => {
  const g = groupStats.value;
  const names = new Set();
  for (const map of [g.deniesByGroup, g.appealsByGroup, g.falsePositivesByGroup, g.reviewsByGroup]) {
    Object.keys(map || {}).forEach((k) => names.add(k));
  }
  return [...names].sort();
});
const hasGroups = computed(() => groupNames.value.length > 0);
function groupCount(map, name) {
  return Number(map?.[name] || 0);
}

function active(entry) {
  const now = Date.now();
  return entry.revokedAtMs == null && (entry.expireAtMs ?? entry.untilMs) > now;
}

async function loadAll() {
  loading.value = true;
  error.value = null;
  try {
    overview.value = await api.riskOverview();
    stats.value = await api.riskStats(24);
    reviews.value = await api.riskReviews({
      status: filter.status || undefined,
      entityType: filter.entityType || undefined,
      entityId: filter.entityId || undefined,
      limit: 100,
    });
    whitelist.value = await api.riskWhitelist();
    denies.value = await api.riskDenies();
    appeals.value = await api.riskAppeals({ limit: 100 });
  } catch (e) {
    error.value = describeError(e);
  } finally {
    loading.value = false;
  }
}

async function decide(entry, status) {
  let comment = "";
  try {
    const result = await ElMessageBox.prompt(
      `${entityLabel(entry.entityType)} ${entry.entityId} · ${statusLabel(status)}`,
      t("risk.decideTitle", { id: entry.reviewId }),
      { inputPlaceholder: t("risk.commentPlaceholder"), inputValue: "" },
    );
    comment = result.value || "";
  } catch (e) {
    return; // 取消
  }
  busy.value = "review-" + entry.reviewId;
  try {
    const decided = await api.decideRiskReview(entry.reviewId, { status, comment });
    ElMessage.success(t("risk.decided", { status: statusLabel(decided.status) }));
    await loadAll();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = "";
  }
}

function requireEntity(id) {
  if (!id) {
    ElMessage.warning(t("risk.needEntity"));
    return false;
  }
  return true;
}

async function execute() {
  if (!requireEntity(actionForm.entityId)) return;
  if (!actionForm.reason) {
    ElMessage.warning(t("risk.reasonRequired"));
    return;
  }
  busy.value = "action";
  try {
    const record = await api.riskAction({ ...actionForm, expireHours: actionForm.expireHours || null });
    ElMessage.success(t("risk.acted", { action: record.action }));
    await loadAll();
    await loadHistory();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = "";
  }
}

async function loadHistory() {
  if (!actionForm.entityId) return;
  try {
    history.value = await api.riskHistory(actionForm.entityType, actionForm.entityId);
  } catch (e) {
    ElMessage.error(describeError(e));
  }
}

async function addWhitelist() {
  if (!requireEntity(whitelistForm.entityId)) return;
  if (!whitelistForm.reason) {
    ElMessage.warning(t("risk.reasonRequired"));
    return;
  }
  busy.value = "whitelist";
  try {
    const entry = await api.addRiskWhitelist(whitelistForm);
    ElMessage.success(t("risk.whitelistAdded", { id: entry.whitelistId }));
    await loadAll();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = "";
  }
}

async function revokeWhitelist(entry) {
  let reason = "";
  try {
    const result = await ElMessageBox.prompt("", t("risk.whitelistRevoke") + " #" + entry.whitelistId,
      { inputPlaceholder: t("risk.reason"), inputValue: "" });
    reason = result.value || "";
  } catch (e) {
    return;
  }
  busy.value = "whitelist-" + entry.whitelistId;
  try {
    await api.revokeRiskWhitelist(entry.whitelistId, reason);
    ElMessage.success(t("risk.whitelistRevoked", { id: entry.whitelistId }));
    await loadAll();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = "";
  }
}

async function denyLogin() {
  if (!requireEntity(denyForm.entityId)) return;
  if (!denyForm.reason) {
    ElMessage.warning(t("risk.reasonRequired"));
    return;
  }
  busy.value = "deny";
  try {
    const deny = await api.denyRiskLogin(denyForm);
    ElMessage.success(t("risk.denied", { id: deny.denyId }));
    await loadAll();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = "";
  }
}

async function allowLogin() {
  if (!requireEntity(denyForm.entityId)) return;
  busy.value = "allow";
  try {
    const result = await api.allowRiskLogin({
      entityType: denyForm.entityType, entityId: denyForm.entityId, reason: denyForm.reason,
    });
    ElMessage.success(t("risk.allowed", { n: result.revoked }));
    await loadAll();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = "";
  }
}

async function fileAppeal() {
  if (!requireEntity(appealForm.entityId)) return;
  if (!appealForm.content) {
    ElMessage.warning(t("risk.appealHandleRequired"));
    return;
  }
  busy.value = "appeal-file";
  try {
    const appeal = await api.fileRiskAppeal({
      entityType: appealForm.entityType,
      entityId: appealForm.entityId,
      userId: appealForm.userId || null,
      content: appealForm.content,
      group: appealForm.group || "default",
    });
    ElMessage.success(t("risk.appealFiled", { id: appeal.appealId }));
    appealForm.entityId = "";
    appealForm.content = "";
    appealForm.userId = null;
    await loadAll();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = "";
  }
}

async function decideAppeal(entry, status) {
  let handleResult = "";
  try {
    const result = await ElMessageBox.prompt(
      `${entityLabel(entry.entityType)} ${entry.entityId}`,
      t("risk.appealTitle", { id: entry.appealId }),
      { inputPlaceholder: t("risk.appealHandle"), inputValue: "" },
    );
    handleResult = result.value || "";
  } catch (e) {
    return;
  }
  if (!handleResult) {
    ElMessage.warning(t("risk.appealHandleRequired"));
    return;
  }
  if (status === "ACCEPTED") {
    try {
      await ElMessageBox.confirm(t("risk.appealsHint"), t("risk.appealAccept"), { type: "warning" });
    } catch (e) {
      return;
    }
  }
  busy.value = "appeal-" + entry.appealId;
  try {
    const decided = await api.decideRiskAppeal(entry.appealId, { status, handleResult });
    ElMessage.success(t("risk.appealDecided", { status: decided.status }));
    await loadAll();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = "";
  }
}

function batchIds() {
  return batchForm.idsText.split(/[\s,，]+/).map((id) => id.trim()).filter(Boolean);
}

async function enqueue() {
  if (!requireEntity(enqueueForm.entityId)) return;
  if (!enqueueForm.reason) {
    ElMessage.warning(t("risk.reasonRequired"));
    return;
  }
  busy.value = "enqueue";
  try {
    const review = await api.enqueueRiskReview(enqueueForm);
    ElMessage.success(t("risk.enqueued", { id: review.reviewId }));
    enqueueForm.entityId = "";
    enqueueForm.reason = "";
    enqueueForm.signals = "";
    await loadAll();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = "";
  }
}

async function runBatch() {
  const entityIds = batchIds();
  if (entityIds.length === 0) {
    ElMessage.warning(t("risk.needEntity"));
    return;
  }
  if (!batchForm.reason) {
    ElMessage.warning(t("risk.reasonRequired"));
    return;
  }
  try {
    await ElMessageBox.confirm(
      `${batchForm.action} × ${entityIds.length}（${entityLabel(batchForm.entityType)}）`,
      t("risk.batch"),
      { type: "warning" },
    );
  } catch (e) {
    return;
  }
  busy.value = "batch";
  try {
    batchResult.value = await api.riskActionBatch({
      action: batchForm.action,
      entityType: batchForm.entityType,
      entityIds,
      reason: batchForm.reason,
      expireHours: batchForm.expireHours || null,
    });
    ElMessage.success(t("risk.acted", { action: batchForm.action }));
    await loadAll();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = "";
  }
}

onMounted(loadAll);
</script>

<template>
  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("risk.title") }}</span>
        <el-tag v-if="overview" type="warning" effect="plain">{{ t("risk.pending", { n: overview.pendingReviews }) }}</el-tag>
        <span class="spacer"></span>
        <el-button size="small" @click="loadAll">{{ t("common.refresh") }}</el-button>
      </div>
    </template>
    <div class="hint">{{ t("risk.hint") }}</div>
    <div v-if="stats" class="stat-grid">
      <el-statistic :title="t('risk.stats', { hours: stats.windowHours })" />
      <el-statistic :title="t('risk.stats.queued')" :value="stats.reviews.queued" />
      <el-statistic :title="t('risk.stats.decided')" :value="stats.reviews.decided" />
      <el-statistic :title="t('risk.stats.pending')" :value="stats.reviews.pending" />
      <el-statistic :title="t('risk.stats.activeDenies')" :value="stats.activeDenies" />
      <el-statistic :title="t('risk.stats.activeWhitelist')" :value="stats.activeWhitelist" />
      <el-statistic :title="t('risk.stats.appeals')"
                    :value="stats.appeals.queued + ' / ' + stats.appeals.decided + ' / ' + stats.appeals.pending" />
      <el-statistic :title="t('risk.stats.confirmRate')" :value="percent(stats.metrics.confirmRate)" />
      <el-statistic :title="t('risk.stats.falsePositiveRate')" :value="percent(stats.metrics.falsePositiveRate)" />
      <el-statistic :title="t('risk.stats.appealAcceptRate')" :value="percent(stats.metrics.appealAcceptRate)" />
    </div>
    <div v-if="stats && hasBreakdown" class="stat-grid">
      <el-statistic :title="t('risk.stats.byLevel')" :value="summary(stats.breakdown.byLevel)" />
      <el-statistic :title="t('risk.stats.bySource')" :value="summary(stats.breakdown.bySource)" />
    </div>
    <div v-if="stats && hasGroups" class="stat-grid">
      <el-statistic v-for="name in groupNames" :key="name"
                    :title="t('risk.stats.byGroup', {
                      group: name,
                      denies: groupCount(groupStats.deniesByGroup, name),
                      appeals: groupCount(groupStats.appealsByGroup, name),
                      falsePositives: groupCount(groupStats.falsePositivesByGroup, name),
                      reviews: groupCount(groupStats.reviewsByGroup, name),
                    })"
                    :value="groupCount(groupStats.deniesByGroup, name)" />
    </div>
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" />
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("risk.enqueue") }}</span>
        <span class="muted">{{ t("risk.enqueueHint") }}</span>
      </div>
    </template>
    <div class="form-row">
      <el-select v-model="enqueueForm.entityType" style="width: 130px">
        <el-option v-for="type in ENTITY_TYPES" :key="type" :label="entityLabel(type)" :value="type" />
      </el-select>
      <el-input v-model="enqueueForm.entityId" :placeholder="t('risk.entityPlaceholder')" style="width: 220px" />
      <el-select v-model="enqueueForm.level" style="width: 110px">
        <el-option v-for="level in ['L0', 'L1', 'L2', 'L3', 'L4', 'L5', 'L6']" :key="level"
                   :label="level" :value="level" />
      </el-select>
      <el-input v-model="enqueueForm.reason" :placeholder="t('risk.enqueueReason')" style="width: 260px" />
      <el-input v-model="enqueueForm.signals" :placeholder="t('risk.col.signals')" style="width: 260px" />
      <el-button type="warning" :loading="busy === 'enqueue'" @click="enqueue">{{ t("risk.enqueue") }}</el-button>
    </div>
  </el-card>

  <el-card shadow="never" class="panel" v-loading="loading">
    <template #header><span class="name">{{ t("risk.reviews") }}</span></template>
    <div class="form-row">
      <el-select v-model="filter.status" style="width: 170px" clearable :placeholder="t('risk.statusAll')">
        <el-option v-for="s in ['PENDING', 'APPROVED', 'BANNED', 'DISMISSED']" :key="s"
                   :label="statusLabel(s)" :value="s" />
      </el-select>
      <el-select v-model="filter.entityType" style="width: 140px" clearable :placeholder="t('risk.entityType')">
        <el-option v-for="type in ENTITY_TYPES" :key="type" :label="entityLabel(type)" :value="type" />
      </el-select>
      <el-input v-model="filter.entityId" :placeholder="t('risk.entity')" clearable style="width: 220px" />
      <el-button type="primary" @click="loadAll">{{ t("risk.load") }}</el-button>
    </div>
    <el-table :data="reviews" size="small" :empty-text="t('risk.empty')">
      <el-table-column prop="reviewId" label="#" width="70" />
      <el-table-column :label="t('risk.entity')" width="150">
        <template #default="{ row }">{{ entityLabel(row.entityType) }} {{ row.entityId }}</template>
      </el-table-column>
      <el-table-column prop="level" :label="t('risk.col.level')" width="70" />
      <el-table-column prop="reason" :label="t('risk.col.reason')" width="180" />
      <el-table-column prop="signals" :label="t('risk.col.signals')" min-width="200">
        <template #default="{ row }"><span class="mono muted">{{ row.signals || "—" }}</span></template>
      </el-table-column>
      <el-table-column prop="source" :label="t('risk.col.source')" width="120" />
      <el-table-column :label="t('risk.col.time')" width="160">
        <template #default="{ row }">{{ when(row.createdAtMs) }}</template>
      </el-table-column>
      <el-table-column :label="t('risk.status')" width="90">
        <template #default="{ row }"><el-tag size="small" effect="plain">{{ statusLabel(row.status) }}</el-tag></template>
      </el-table-column>
      <el-table-column :label="t('risk.col.action')" width="230">
        <template #default="{ row }">
          <template v-if="row.status === 'PENDING'">
            <el-button size="small" :loading="busy === 'review-' + row.reviewId"
                       @click="decide(row, 'DISMISSED')">{{ t("risk.dismiss") }}</el-button>
            <el-button size="small" type="danger" plain :loading="busy === 'review-' + row.reviewId"
                       @click="decide(row, 'BANNED')">{{ t("risk.ban") }}</el-button>
          </template>
          <span v-else class="muted">{{ row.decidedBy || "—" }}</span>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header><span class="name">{{ t("risk.actionTitle") }}</span></template>
    <div class="form-row">
      <el-select v-model="actionForm.entityType" style="width: 130px">
        <el-option v-for="type in ENTITY_TYPES" :key="type" :label="entityLabel(type)" :value="type" />
      </el-select>
      <el-input v-model="actionForm.entityId" :placeholder="t('risk.entityPlaceholder')" style="width: 220px" />
      <el-select v-model="actionForm.action" style="width: 150px">
        <el-option v-for="a in ACTIONS" :key="a" :label="a" :value="a" />
      </el-select>
      <el-input v-model="actionForm.expireHours" type="number" :placeholder="t('risk.expireHours')"
                style="width: 200px" />
      <el-input v-model="actionForm.group" :placeholder="t('risk.groupPlaceholder')" style="width: 130px" />
    </div>
    <div class="form-row">
      <el-input v-model="actionForm.reason" :placeholder="t('risk.reason')" style="width: 320px" />
      <el-input v-model="actionForm.evidence" :placeholder="t('risk.evidence')" style="width: 320px" />
      <el-button type="primary" :loading="busy === 'action'" @click="execute">{{ t("risk.execute") }}</el-button>
      <el-button @click="loadHistory">{{ t("risk.history") }}</el-button>
    </div>
    <el-table :data="history" size="small" :empty-text="t('risk.historyEmpty')" style="margin-top: 10px">
      <el-table-column prop="action" :label="t('risk.action')" width="130" />
      <el-table-column prop="reason" :label="t('risk.reason')" min-width="200" />
      <el-table-column prop="operator" :label="t('risk.col.operator')" width="120" />
      <el-table-column :label="t('risk.col.expire')" width="170">
        <template #default="{ row }">{{ row.expireAtMs ? when(row.expireAtMs) : t("risk.noExpire") }}</template>
      </el-table-column>
      <el-table-column :label="t('risk.col.time')" width="170">
        <template #default="{ row }">{{ when(row.createdAtMs) }}</template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("risk.batch") }}</span>
        <span class="muted">{{ t("risk.batchHint") }}</span>
      </div>
    </template>
    <div class="form-row">
      <el-select v-model="batchForm.entityType" style="width: 130px">
        <el-option v-for="type in ENTITY_TYPES" :key="type" :label="entityLabel(type)" :value="type" />
      </el-select>
      <el-select v-model="batchForm.action" style="width: 150px">
        <el-option v-for="a in ACTIONS" :key="a" :label="a" :value="a" />
      </el-select>
      <el-input v-model="batchForm.reason" :placeholder="t('risk.reason')" style="width: 260px" />
      <el-input v-model="batchForm.expireHours" type="number" :placeholder="t('risk.expireHours')"
                style="width: 240px" />
    </div>
    <div class="form-row">
      <el-input v-model="batchForm.idsText" type="textarea" :rows="3" :placeholder="t('risk.batchIds')" />
      <el-button type="danger" plain :loading="busy === 'batch'" @click="runBatch">
        {{ t("risk.batchRun") }}
      </el-button>
    </div>
    <div v-if="batchResult" class="hint">
      <div>{{ t("risk.acted", { action: batchForm.action }) }}: {{ batchResult.applied.length }}</div>
      <div v-for="failure in batchResult.failures" :key="failure" class="mono">{{ failure }}</div>
    </div>
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("risk.appeals") }}</span>
        <span class="muted">{{ t("risk.appealsHint") }}</span>
      </div>
    </template>
    <div class="form-row">
      <el-select v-model="appealForm.entityType" style="width: 130px">
        <el-option v-for="type in ENTITY_TYPES" :key="type" :label="entityLabel(type)" :value="type" />
      </el-select>
      <el-input v-model="appealForm.entityId" :placeholder="t('risk.entityPlaceholder')" style="width: 200px" />
      <el-input v-model="appealForm.userId" type="number" :placeholder="t('risk.appealUserId')" style="width: 160px" />
      <el-input v-model="appealForm.group" :placeholder="t('risk.groupPlaceholder')" style="width: 130px" />
      <el-input v-model="appealForm.content" :placeholder="t('risk.appealContent')" style="width: 320px" />
      <el-button :loading="busy === 'appeal-file'" @click="fileAppeal">{{ t("risk.appealFile") }}</el-button>
    </div>
    <el-table :data="appeals" size="small" :empty-text="t('risk.appealEmpty')" style="margin-top: 10px">
      <el-table-column prop="appealId" label="#" width="70" />
      <el-table-column :label="t('risk.entity')" width="160">
        <template #default="{ row }">{{ entityLabel(row.entityType) }} {{ row.entityId }}</template>
      </el-table-column>
      <el-table-column prop="group" :label="t('risk.group')" width="100">
        <template #default="{ row }">{{ row.group || "default" }}</template>
      </el-table-column>
      <el-table-column :label="t('risk.col.content')" min-width="240">
        <template #default="{ row }"><span class="muted">{{ row.content }}</span></template>
      </el-table-column>
      <el-table-column prop="handleResult" :label="t('risk.appealHandle')" min-width="160">
        <template #default="{ row }">{{ row.handleResult || "—" }}</template>
      </el-table-column>
      <el-table-column prop="operator" :label="t('risk.col.operator')" width="110">
        <template #default="{ row }">{{ row.operator || "—" }}</template>
      </el-table-column>
      <el-table-column :label="t('risk.col.time')" width="160">
        <template #default="{ row }">{{ when(row.createdAtMs) }}</template>
      </el-table-column>
      <el-table-column :label="t('risk.status')" width="90">
        <template #default="{ row }"><el-tag size="small" effect="plain">{{ row.status }}</el-tag></template>
      </el-table-column>
      <el-table-column :label="t('risk.col.action')" width="250">
        <template #default="{ row }">
          <template v-if="row.status === 'PENDING'">
            <el-button size="small" :loading="busy === 'appeal-' + row.appealId"
                       @click="decideAppeal(row, 'REJECTED')">{{ t("risk.appealReject") }}</el-button>
            <el-button size="small" type="success" plain :loading="busy === 'appeal-' + row.appealId"
                       @click="decideAppeal(row, 'ACCEPTED')">{{ t("risk.appealAccept") }}</el-button>
          </template>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("risk.whitelist") }}</span>
        <span class="muted">{{ t("risk.whitelistHint") }}</span>
      </div>
    </template>
    <div class="form-row">
      <el-select v-model="whitelistForm.entityType" style="width: 130px">
        <el-option v-for="type in ENTITY_TYPES" :key="type" :label="entityLabel(type)" :value="type" />
      </el-select>
      <el-input v-model="whitelistForm.entityId" :placeholder="t('risk.entityPlaceholder')" style="width: 220px" />
      <el-input v-model="whitelistForm.reason" :placeholder="t('risk.reason')" style="width: 260px" />
      <el-input v-model="whitelistForm.expireHours" type="number" :placeholder="t('risk.expireHours')"
                style="width: 240px" />
      <el-button type="primary" :loading="busy === 'whitelist'" @click="addWhitelist">
        {{ t("risk.whitelistAdd") }}
      </el-button>
    </div>
    <el-table :data="whitelist" size="small" :empty-text="t('risk.whitelistEmpty')" style="margin-top: 10px">
      <el-table-column prop="whitelistId" label="#" width="70" />
      <el-table-column :label="t('risk.entity')" width="170">
        <template #default="{ row }">{{ entityLabel(row.targetType) }} {{ row.targetValue }}</template>
      </el-table-column>
      <el-table-column prop="environment" :label="t('risk.entityType')" width="110" />
      <el-table-column prop="reason" :label="t('risk.reason')" min-width="180" />
      <el-table-column prop="operator" :label="t('risk.col.operator')" width="110" />
      <el-table-column :label="t('risk.col.expire')" width="170">
        <template #default="{ row }">{{ when(row.expireAtMs) }}</template>
      </el-table-column>
      <el-table-column :label="t('risk.status')" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="active(row) ? 'success' : 'info'" effect="plain">
            {{ active(row) ? t("risk.active") : t("risk.expired") }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column :label="t('risk.col.action')" width="110">
        <template #default="{ row }">
          <el-button v-if="row.revokedAtMs == null" size="small" text
                     :loading="busy === 'whitelist-' + row.whitelistId"
                     @click="revokeWhitelist(row)">{{ t("risk.whitelistRevoke") }}</el-button>
          <span v-else class="muted">{{ t("risk.revoked") }}</span>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card shadow="never" class="panel">
    <template #header>
      <div class="head">
        <span class="name">{{ t("risk.denies") }}</span>
        <span class="muted">{{ t("risk.deniesHint") }}</span>
      </div>
    </template>
    <div class="form-row">
      <el-select v-model="denyForm.entityType" style="width: 130px">
        <el-option v-for="type in ENTITY_TYPES" :key="type" :label="entityLabel(type)" :value="type" />
      </el-select>
      <el-input v-model="denyForm.entityId" :placeholder="t('risk.entityPlaceholder')" style="width: 220px" />
      <el-input v-model="denyForm.reason" :placeholder="t('risk.reason')" style="width: 260px" />
      <el-input v-model="denyForm.untilHours" type="number" :placeholder="t('risk.denyHours')" style="width: 160px" />
      <el-button type="danger" plain :loading="busy === 'deny'" @click="denyLogin">{{ t("risk.deny") }}</el-button>
      <el-button :loading="busy === 'allow'" @click="allowLogin">{{ t("risk.allow") }}</el-button>
    </div>
    <el-table :data="denies" size="small" :empty-text="t('risk.denyEmpty')" style="margin-top: 10px">
      <el-table-column prop="denyId" label="#" width="70" />
      <el-table-column :label="t('risk.entity')" width="170">
        <template #default="{ row }">{{ entityLabel(row.entityType) }} {{ row.entityId }}</template>
      </el-table-column>
      <el-table-column prop="reason" :label="t('risk.reason')" min-width="180" />
      <el-table-column prop="operator" :label="t('risk.col.operator')" width="110" />
      <el-table-column :label="t('risk.col.until')" width="170">
        <template #default="{ row }">{{ when(row.untilMs) }}</template>
      </el-table-column>
      <el-table-column :label="t('risk.status')" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="active(row) ? 'danger' : 'info'" effect="plain">
            {{ active(row) ? t("risk.active") : t("risk.expired") }}
          </el-tag>
        </template>
      </el-table-column>
    </el-table>
  </el-card>
</template>

<style scoped>
.head {
  display: flex;
  align-items: center;
  gap: 10px;
}
.spacer {
  flex: 1;
}
.stat-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 24px;
  margin-top: 8px;
}
</style>
