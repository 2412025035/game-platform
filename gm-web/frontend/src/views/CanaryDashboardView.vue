<script setup>
/**
 * 灰度观测看板（S1 §3.3）：一页看每组当前版本、登录失败率、客户端失败/回退、风控按组统计。
 *
 * <p>读取接口按 GM_VIEWER 放行；回滚按钮要求 GM_OPERATOR，非授权角色在界面直接禁用
 * （后端安全链与控制器仍会再拒绝一次）。
 */
import { computed, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const props = defineProps({
  canOperate: { type: Boolean, default: false },
});

const dashboard = ref(null);
const loading = ref(false);
const busy = ref(false);
const error = ref(null);
const windowHours = ref(24);
const loginReason = ref("看板一键回滚：关闭登录侧灰度分流");

function percent(value) {
  return ((Number(value) || 0) * 100).toFixed(2) + "%";
}

function formatNumber(value) {
  return Number(value || 0).toLocaleString(undefined, { maximumFractionDigits: 2 });
}

function mapText(map) {
  const entries = Object.entries(map || {});
  if (entries.length === 0) {
    return "—";
  }
  return entries.map(([key, value]) => `${key}=${value}`).join(", ");
}

function counterOf(row, name) {
  return Number(row?.counters?.[name] ?? 0);
}

const loginRows = computed(() => dashboard.value?.loginGroups || []);
const clientRows = computed(() => dashboard.value?.clientMetrics || []);
const rollbackActions = computed(() => dashboard.value?.rollbackActions || []);

const loginAction = computed(() =>
  rollbackActions.value.find((action) => action.dimension === "login") || null);

const riskRows = computed(() => {
  const groups = dashboard.value?.riskGroups;
  if (!groups || !groups.enabled) {
    return [];
  }
  const names = new Set([
    ...Object.keys(groups.deniesByGroup || {}),
    ...Object.keys(groups.appealsByGroup || {}),
    ...Object.keys(groups.falsePositivesByGroup || {}),
    ...Object.keys(groups.reviewsByGroup || {}),
  ]);
  return [...names].sort().map((group) => ({
    group,
    denies: Number(groups.deniesByGroup?.[group] ?? 0),
    appeals: Number(groups.appealsByGroup?.[group] ?? 0),
    falsePositives: Number(groups.falsePositivesByGroup?.[group] ?? 0),
    reviews: Number(groups.reviewsByGroup?.[group] ?? 0),
  }));
});

const assetApps = computed(() =>
  Object.entries(dashboard.value?.assetMatrix?.apps || {}).map(([appId, groups]) => ({ appId, groups })));

async function load() {
  loading.value = true;
  error.value = null;
  try {
    dashboard.value = await api.canaryDashboard(windowHours.value);
  } catch (e) {
    error.value = describeError(e);
  } finally {
    loading.value = false;
  }
}

async function rollbackLogin() {
  if (!props.canOperate) {
    ElMessage.warning(t("canary.rollbackDisabled"));
    return;
  }
  busy.value = true;
  try {
    const result = await api.rollbackCanaryLogin({ reason: loginReason.value });
    ElMessage.success(result?.message || t("canary.rollbackDone"));
    await load();
  } catch (e) {
    ElMessage.error(describeError(e));
  } finally {
    busy.value = false;
  }
}

async function rollbackAsset(appId, group) {
  if (!props.canOperate) {
    ElMessage.warning(t("canary.rollbackDisabled"));
    return;
  }
  const defaultGroup = dashboard.value?.assetMatrix?.defaultGroup || "default";
  if (group === defaultGroup) {
    return;
  }
  busy.value = true;
  try {
    const result = await api.rollbackCanaryAsset({
      appId,
      fromGroup: defaultGroup,
      toGroup: group,
      force: true,
      reason: `看板一键回滚：${group} 回到 ${defaultGroup}`,
    });
    if (result?.ok) {
      ElMessage.success(t("canary.rollbackDone"));
      await load();
    } else {
      ElMessage.warning(`${result?.reason}: ${result?.message}`);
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
  <div class="canary-dashboard">
    <div class="toolbar">
      <span class="muted">{{ t("canary.hint") }}</span>
      <span style="flex: 1"></span>
      <span class="muted">{{ t("canary.windowHours") }}</span>
      <el-input-number v-model="windowHours" :min="1" :max="720" size="small" style="width: 110px" />
      <el-button size="small" :loading="loading" @click="load">{{ t("common.refresh") }}</el-button>
    </div>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 12px" />

    <!-- 登录组 -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="head">
          <span class="name">{{ t("canary.loginGroups") }}</span>
          <span class="muted">{{ t("canary.loginHint") }}</span>
        </div>
      </template>
      <el-alert v-if="dashboard && dashboard.loginMetricsError" :title="dashboard.loginMetricsError"
                type="warning" show-icon :closable="false" style="margin-bottom: 8px" />
      <el-table :data="loginRows" size="small" :empty-text="t('canary.emptySource')">
        <el-table-column prop="envId" :label="t('canary.env')" width="70" />
        <el-table-column prop="canaryGroup" :label="t('canary.group')" width="120" />
        <el-table-column prop="zoneListTotal" :label="t('canary.zoneListTotal')" width="120" />
        <el-table-column prop="zoneListFailed" :label="t('canary.zoneListFailed')" width="120" />
        <el-table-column prop="chooseTotal" :label="t('canary.chooseTotal')" width="105" />
        <el-table-column prop="chooseOk" :label="t('canary.chooseOk')" width="105" />
        <el-table-column prop="chooseRejected" :label="t('canary.chooseRejected')" width="105" />
        <el-table-column prop="chooseFailed" :label="t('canary.chooseFailed')" width="105" />
        <el-table-column :label="t('canary.failureRate')" width="150">
          <template #default="{ row }">
            {{ percent(row.chooseFailureRate) }} / {{ percent(row.zoneListFailureRate) }}
          </template>
        </el-table-column>
        <el-table-column :label="t('canary.reasons')" min-width="220">
          <template #default="{ row }">
            <div class="mono">{{ mapText(row.rejectedReasons) }}</div>
            <div class="mono muted">{{ mapText(row.failedReasons) }}</div>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 客户端指标 -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="head">
          <span class="name">{{ t("canary.clientMetrics") }}</span>
          <span class="muted">{{ t("canary.clientHint") }}</span>
        </div>
      </template>
      <el-table :data="clientRows" size="small" :empty-text="t('canary.emptySource')">
        <el-table-column prop="envId" :label="t('canary.env')" width="70" />
        <el-table-column prop="canaryGroup" :label="t('canary.group')" width="110" />
        <el-table-column prop="assetGroup" width="110" :label="'assetGroup'" />
        <el-table-column prop="shellBuildId" :label="t('canary.shell')" min-width="170" />
        <el-table-column prop="reports" :label="t('canary.reports')" width="90" />
        <el-table-column :label="t('canary.counterFailures')" width="90">
          <template #default="{ row }">{{ counterOf(row, "h5_update_failures") }}</template>
        </el-table-column>
        <el-table-column :label="t('canary.counterRollbacks')" width="90">
          <template #default="{ row }">{{ counterOf(row, "h5_update_rollbacks") }}</template>
        </el-table-column>
        <el-table-column :label="t('canary.scenarios')" min-width="160">
          <template #default="{ row }">{{ mapText(row.scenarios) }}</template>
        </el-table-column>
        <el-table-column :label="t('canary.appBuilds')" min-width="200">
          <template #default="{ row }">{{ mapText(row.appBuildIds) }}</template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 风控按组 -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="head">
          <span class="name">{{ t("canary.riskGroups") }}</span>
        </div>
      </template>
      <el-alert v-if="dashboard && dashboard.riskGroups && !dashboard.riskGroups.enabled"
                :title="dashboard.riskGroups.error || t('canary.emptySource')"
                type="info" show-icon :closable="false" />
      <el-table v-else :data="riskRows" size="small" :empty-text="t('canary.emptySource')">
        <el-table-column prop="group" :label="t('canary.group')" width="140" />
        <el-table-column prop="denies" :label="t('canary.denies')" width="100" />
        <el-table-column prop="appeals" :label="t('canary.appeals')" width="120" />
        <el-table-column prop="falsePositives" :label="t('canary.falsePositives')" width="100" />
        <el-table-column prop="reviews" :label="t('canary.reviews')" width="100" />
      </el-table>
    </el-card>

    <!-- 资源矩阵 -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="head">
          <span class="name">{{ t("canary.assetMatrix") }}</span>
          <span style="flex: 1"></span>
          <span v-if="!canOperate" class="muted">{{ t("canary.rollbackDisabled") }}</span>
        </div>
      </template>
      <el-alert v-if="dashboard && dashboard.assetMatrix && !dashboard.assetMatrix.enabled"
                :title="dashboard.assetMatrix.error || t('canary.emptySource')"
                type="info" show-icon :closable="false" />
      <template v-else>
        <div v-if="dashboard?.assetMatrix" class="muted" style="margin-bottom: 8px">
          {{ t("canary.defaultGroup") }}: <b>{{ dashboard.assetMatrix.defaultGroup }}</b>
          <span v-if="dashboard.assetMatrix.shell">
            · {{ t("canary.shell") }}: <code>{{ dashboard.assetMatrix.shell.buildId }}</code>
          </span>
        </div>
        <el-table :data="assetApps" size="small" :empty-text="t('canary.emptySource')">
          <el-table-column prop="appId" :label="t('assetRelease.app')" width="160" />
          <el-table-column :label="t('assetRelease.groups')">
            <template #default="{ row }">
              <div class="groups">
                <el-tag v-for="(entry, group) in row.groups" :key="group" size="small" effect="plain"
                        :type="group === dashboard?.assetMatrix?.defaultGroup ? 'success' : 'info'">
                  {{ group }} → {{ entry.buildId }}
                </el-tag>
                <template v-for="(entry, group) in row.groups" :key="'rollback-' + group">
                  <el-button
                    v-if="group !== dashboard?.assetMatrix?.defaultGroup"
                    size="small"
                    type="danger"
                    plain
                    :disabled="!canOperate || busy"
                    :title="canOperate ? '' : t('canary.rollbackDisabled')"
                    @click="rollbackAsset(row.appId, group)"
                  >
                    {{ t("canary.rollbackAsset") }}（{{ group }}）
                  </el-button>
                </template>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </el-card>

    <!-- 服务端发布组（M3 §4.2 release_group 维度统计） -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="head">
          <span class="name">{{ t("canary.serverGroups") }}</span>
          <span v-if="dashboard?.serverReleaseGroups?.enabled" class="muted">
            {{ dashboard.serverReleaseGroups.note }}
          </span>
        </div>
      </template>
      <el-alert v-if="dashboard && dashboard.serverReleaseGroups && !dashboard.serverReleaseGroups.enabled"
                :title="dashboard.serverReleaseGroups.error || t('canary.emptySource')"
                type="info" show-icon :closable="false" />
      <el-table v-else :data="dashboard?.serverReleaseGroups?.groups || []" size="small"
                :empty-text="t('canary.emptySource')">
        <el-table-column prop="releaseGroup" :label="t('canary.releaseGroup')" width="140" />
        <el-table-column :label="t('canary.instances')" width="110">
          <template #default="{ row }">{{ row.instancesUp }} / {{ row.instancesTotal }}</template>
        </el-table-column>
        <el-table-column prop="activeSessions" :label="t('canary.activeSessions')" width="110" />
        <el-table-column :label="t('canary.inboundFrames')" min-width="140">
          <template #default="{ row }">{{ formatNumber(row.inboundFrames) }}</template>
        </el-table-column>
        <el-table-column :label="t('canary.requestsRejected')" min-width="180">
          <template #default="{ row }">
            {{ formatNumber(row.requestsRejected) }}（{{ percent(row.rejectRate) }}）
          </template>
        </el-table-column>
        <el-table-column :label="t('canary.rpcFailures')" min-width="200">
          <template #default="{ row }">
            {{ formatNumber(row.rpcFailures) }} / {{ formatNumber(row.rpcCalls) }}（{{ percent(row.rpcFailureRate) }}）
          </template>
        </el-table-column>
        <el-table-column :label="t('canary.configReloadFailures')" width="150">
          <template #default="{ row }">{{ formatNumber(row.configReloadFailures) }}</template>
        </el-table-column>
        <el-table-column :label="t('canary.avgRequestLatency')" width="140">
          <template #default="{ row }">{{ (Number(row.averageRequestSeconds) || 0).toFixed(3) }} s</template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 回滚入口 -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="head">
          <span class="name">{{ t("canary.rollbackActions") }}</span>
          <span style="flex: 1"></span>
          <span v-if="!canOperate" class="muted">{{ t("canary.rollbackDisabled") }}</span>
        </div>
      </template>
      <div class="form-row" style="margin-bottom: 12px">
        <el-input v-model="loginReason" :placeholder="t('canary.rollbackReason')" style="width: 320px" />
        <el-button
          type="danger"
          :loading="busy"
          :disabled="!canOperate || !loginAction?.executable"
          :title="!canOperate ? t('canary.rollbackDisabled') : ''"
          @click="rollbackLogin"
        >
          {{ t("canary.rollbackLogin") }}
        </el-button>
      </div>
      <el-table :data="rollbackActions" size="small" :empty-text="t('canary.emptySource')">
        <el-table-column prop="dimension" :label="t('canary.dimension')" width="100" />
        <el-table-column prop="action" :label="t('canary.action')" width="190" />
        <el-table-column prop="path" :label="t('canary.path')" min-width="220" />
        <el-table-column prop="requiredRole" :label="t('canary.requiredRole')" width="140" />
        <el-table-column :label="t('canary.executable')" width="90">
          <template #default="{ row }">
            <el-tag :type="row.executable ? 'success' : 'info'" size="small" effect="plain">
              {{ row.executable ? "yes" : "no" }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="description" :label="t('canary.description')" min-width="260" />
      </el-table>
    </el-card>
  </div>
</template>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
}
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
.mono {
  font-family: monospace;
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
