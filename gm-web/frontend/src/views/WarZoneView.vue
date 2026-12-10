<script setup>
import { computed, reactive, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

/**
 * 跨服战区工作台。
 *
 * 只做三件事：选一个 purpose 看已发布版本、看某个版本的承载看板（组 / 节点 / 租约）、
 * 发布承载方案或手工切主。所有写操作都带原因 —— 原因会进不可变的发布记录与审计。
 */

const purpose = ref("");
const versions = ref([]);
const selectedVersion = ref(null);
const board = ref(null);
const error = ref(null);
const disabled = ref(false);
const loading = ref(false);
const boardLoading = ref(false);

const publish = reactive({
  visible: false,
  submitting: false,
  error: null,
  policyVersion: 1,
  expectedRevision: 0,
  force: false,
  reason: "",
  rows: [],
});

const switchover = reactive({
  visible: false,
  submitting: false,
  error: null,
  groupIndex: 0,
  ownerNodeId: "",
  targetNodeId: "",
  expectedEpoch: 1,
  force: false,
  reason: "",
});

const nodeOptions = computed(() => (board.value ? board.value.nodes : []));

function formatMs(ms) {
  if (!ms || ms < 0) {
    return "—";
  }
  const date = new Date(ms);
  const pad = (n) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

function shortDigest(digest) {
  return digest ? digest.slice(0, 12) : "—";
}

/** 承载看板只给组号，成员服要从选中的版本里取：页面上「这组是谁」必须能对上具体服。 */
function zonesOf(groupIndex) {
  if (!selectedVersion.value) {
    return "—";
  }
  const group = selectedVersion.value.groups.find((item) => item.groupIndex === groupIndex);
  return group ? group.zoneIds.join(t("common.listSeparator")) : "—";
}

async function loadVersions() {
  const name = purpose.value.trim();
  if (!name) {
    error.value = t("warzone.purposePlaceholder");
    return;
  }
  error.value = null;
  loading.value = true;
  selectedVersion.value = null;
  board.value = null;
  try {
    versions.value = await api.warZoneVersions(name);
    disabled.value = false;
    if (versions.value.length > 0) {
      await openBoard(versions.value[0]);
    }
  } catch (e) {
    // 404 = 这个部署没开战区工作台（gm.warzone.enabled=false），不是路径写错。
    if (e.status === 404) {
      disabled.value = true;
      versions.value = [];
    } else {
      error.value = describeError(e);
    }
  } finally {
    loading.value = false;
  }
}

async function openBoard(version) {
  selectedVersion.value = version;
  board.value = null;
  boardLoading.value = true;
  error.value = null;
  try {
    board.value = await api.warZonePlacement(purpose.value.trim(), version.snapshotVersion);
  } catch (e) {
    // 404 = 这个版本还没有承载方案：是正常状态（先发布一次），不当错误显示。
    if (e.status === 404) {
      board.value = null;
    } else {
      error.value = describeError(e);
    }
  } finally {
    boardLoading.value = false;
  }
}

function openPublish() {
  if (!selectedVersion.value) {
    ElMessage.warning(t("warzone.versionRequired"));
    return;
  }
  publish.error = null;
  publish.reason = "";
  publish.force = false;
  publish.policyVersion = board.value ? board.value.policyVersion : 1;
  // 期望版本取页面看到的方案版本（没有方案时是 0 = 首版）。
  publish.expectedRevision = board.value ? board.value.placementVersion : 0;
  if (board.value) {
    publish.rows = board.value.groups.map((group) => ({
      groupIndex: group.groupIndex,
      ownerNodeId: group.ownerNodeId,
      ownerEpoch: group.ownerEpoch,
    }));
  } else {
    publish.rows = selectedVersion.value.groups.map((group) => ({
      groupIndex: group.groupIndex,
      ownerNodeId: "",
      ownerEpoch: 1,
    }));
  }
  publish.visible = true;
}

function addRow() {
  const next = publish.rows.length;
  publish.rows.push({ groupIndex: next, ownerNodeId: "", ownerEpoch: 1 });
}

async function submitPublish() {
  publish.error = null;
  if (!publish.reason.trim()) {
    publish.error = t("warzone.reasonRequired");
    return;
  }
  if (publish.rows.some((row) => !row.ownerNodeId || !row.ownerNodeId.trim())) {
    publish.error = t("warzone.ownerRequired");
    return;
  }
  publish.submitting = true;
  try {
    const outcome = await api.publishPlacement(purpose.value.trim(), {
      snapshotVersion: selectedVersion.value.snapshotVersion,
      policyVersion: publish.policyVersion,
      expectedRevision: publish.expectedRevision,
      force: publish.force,
      reason: publish.reason,
      groups: publish.rows.map((row) => ({
        groupIndex: row.groupIndex,
        ownerNodeId: row.ownerNodeId.trim(),
        ownerEpoch: row.ownerEpoch,
      })),
    });
    publish.visible = false;
    if (outcome.published) {
      ElMessage.success(t("warzone.publishDone", { placementVersion: outcome.placementVersion }));
    } else {
      ElMessage.warning(t("warzone.publishConflict", { reason: outcome.reason || "conflict" }));
    }
    await openBoard(selectedVersion.value);
  } catch (e) {
    publish.error = describeError(e);
  } finally {
    publish.submitting = false;
  }
}

function openSwitchover(row) {
  switchover.error = null;
  switchover.groupIndex = row.groupIndex;
  switchover.ownerNodeId = row.ownerNodeId;
  switchover.expectedEpoch = row.ownerEpoch;
  switchover.targetNodeId = "";
  switchover.force = false;
  switchover.reason = "";
  switchover.visible = true;
}

async function submitSwitchover() {
  switchover.error = null;
  if (!switchover.reason.trim()) {
    switchover.error = t("warzone.reasonRequired");
    return;
  }
  if (!switchover.targetNodeId) {
    switchover.error = t("warzone.target");
    return;
  }
  try {
    await ElMessageBox.confirm(
      t("warzone.confirmSwitchover", { group: switchover.groupIndex, node: switchover.targetNodeId }),
      t("warzone.switchover"),
      { type: "warning", confirmButtonText: t("warzone.switchover"), cancelButtonText: t("common.cancel") },
    );
  } catch (e) {
    return;
  }
  switchover.submitting = true;
  try {
    const outcome = await api.switchover(purpose.value.trim(), selectedVersion.value.snapshotVersion,
      switchover.groupIndex, {
        expectedEpoch: switchover.expectedEpoch,
        targetNodeId: switchover.targetNodeId,
        force: switchover.force,
        reason: switchover.reason,
      });
    switchover.visible = false;
    if (outcome.accepted) {
      ElMessage.success(t("warzone.switchoverDone", {
        node: outcome.ownerNodeId,
        epoch: outcome.ownerEpoch,
        state: outcome.state,
      }));
    } else {
      ElMessage.warning(t("warzone.switchoverRejected", { message: outcome.message || "" }));
    }
    await openBoard(selectedVersion.value);
  } catch (e) {
    switchover.error = describeError(e);
  } finally {
    switchover.submitting = false;
  }
}
</script>

<template>
  <div>
    <el-alert
      v-if="disabled"
      :title="t('warzone.disabledTitle')"
      type="info"
      show-icon
      :closable="false"
      :description="t('warzone.disabledDescription')"
      style="margin-bottom: 16px"
    />
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 16px" />

    <div class="toolbar">
      <el-input v-model="purpose" :placeholder="t('warzone.purposePlaceholder')" clearable
                style="max-width: 260px" @keyup.enter="loadVersions" />
      <el-button type="primary" :loading="loading" @click="loadVersions">{{ t("warzone.load") }}</el-button>
      <el-button :disabled="!selectedVersion" @click="openPublish">{{ t("warzone.publish") }}</el-button>
      <span class="muted">{{ t("warzone.hint") }}</span>
    </div>

    <el-card shadow="never" style="margin-bottom: 16px">
      <template #header>{{ t("warzone.versions") }}</template>
      <el-table :data="versions" v-loading="loading" border stripe :empty-text="t('warzone.empty')"
                highlight-current-row @row-click="openBoard">
        <el-table-column prop="snapshotVersion" :label="t('warzone.col.version')" width="90" />
        <el-table-column prop="periodKey" :label="t('warzone.col.period')" width="120" />
        <el-table-column :label="t('warzone.col.groups')" width="80">
          <template #default="{ row }">{{ row.groups.length }}</template>
        </el-table-column>
        <el-table-column :label="t('warzone.col.digest')" width="140">
          <template #default="{ row }"><span class="mono">{{ shortDigest(row.digest) }}</span></template>
        </el-table-column>
        <el-table-column :label="t('warzone.col.effective')" min-width="220">
          <template #default="{ row }">
            {{ formatMs(row.effectiveFromMs) }} → {{ formatMs(row.effectiveToMs) }}
          </template>
        </el-table-column>
        <el-table-column :label="t('warzone.col.action')" width="130" fixed="right">
          <template #default="{ row }">
            <el-button size="small" type="primary" @click.stop="openBoard(row)">
              {{ t("warzone.viewBoard") }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card v-if="selectedVersion" shadow="never" v-loading="boardLoading" style="margin-bottom: 16px">
      <template #header>
        {{ t("warzone.board") }} · {{ t("warzone.col.version") }} {{ selectedVersion.snapshotVersion }}
      </template>
      <el-alert v-if="!board && !boardLoading" :title="t('warzone.boardMissing')" type="warning" show-icon
                :closable="false" style="margin-bottom: 12px" />
      <template v-if="board">
        <div class="mono muted" style="margin-bottom: 8px">
          placementVersion={{ board.placementVersion }} · policyVersion={{ board.policyVersion }}
          · digest={{ shortDigest(board.digest) }}
        </div>
        <el-table :data="board.groups" border stripe>
          <el-table-column prop="groupIndex" :label="t('warzone.col.group')" width="80" />
          <el-table-column prop="ownerNodeId" :label="t('warzone.col.owner')" width="160" />
          <el-table-column prop="ownerEpoch" :label="t('warzone.col.epoch')" width="90" />
          <el-table-column :label="t('warzone.col.zones')" min-width="240">
            <template #default="{ row }">{{ zonesOf(row.groupIndex) }}</template>
          </el-table-column>
          <el-table-column :label="t('warzone.col.action')" width="120" fixed="right">
            <template #default="{ row }">
              <el-button size="small" @click="openSwitchover(row)">{{ t("warzone.switchover") }}</el-button>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </el-card>

    <el-card v-if="board" shadow="never" style="margin-bottom: 16px">
      <template #header>{{ t("warzone.nodes") }}</template>
      <el-table :data="board.nodes" border stripe>
        <el-table-column prop="nodeId" :label="t('warzone.col.node')" width="160" />
        <el-table-column prop="role" :label="t('warzone.col.role')" width="110" />
        <el-table-column prop="status" :label="t('warzone.col.status')" width="110" />
        <el-table-column :label="t('warzone.col.pools')" min-width="140">
          <template #default="{ row }">{{ row.pools.join(t('common.listSeparator')) }}</template>
        </el-table-column>
        <el-table-column :label="t('warzone.col.purposes')" min-width="160">
          <template #default="{ row }">{{ row.purposes.join(t('common.listSeparator')) }}</template>
        </el-table-column>
        <el-table-column :label="t('warzone.col.address')" width="180">
          <template #default="{ row }"><span class="mono">{{ row.host }}:{{ row.port }}</span></template>
        </el-table-column>
        <el-table-column prop="generation" :label="t('warzone.col.generation')" width="110" />
      </el-table>
    </el-card>

    <el-card v-if="board" shadow="never">
      <template #header>{{ t("warzone.leases") }}</template>
      <el-table :data="board.leases" border stripe :empty-text="t('warzone.empty')">
        <el-table-column prop="groupIndex" :label="t('warzone.col.group')" width="80" />
        <el-table-column prop="ownerNodeId" :label="t('warzone.col.owner')" width="160" />
        <el-table-column prop="ownerEpoch" :label="t('warzone.col.epoch')" width="90" />
        <el-table-column prop="state" :label="t('warzone.col.state')" width="130" />
        <el-table-column :label="t('warzone.col.target')" width="150">
          <template #default="{ row }">{{ row.targetNodeId || "—" }}</template>
        </el-table-column>
        <el-table-column :label="t('warzone.col.expire')" min-width="160">
          <template #default="{ row }">{{ formatMs(row.expireAtMs) }}</template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog v-model="publish.visible" :title="t('warzone.publishTitle')" width="720px">
      <el-alert v-if="publish.error" :title="publish.error" type="error" show-icon :closable="false"
                style="margin-bottom: 12px" />
      <el-form label-width="150px">
        <el-form-item :label="t('warzone.col.version')">
          <span class="mono">{{ selectedVersion ? selectedVersion.snapshotVersion : "—" }}</span>
        </el-form-item>
        <el-form-item :label="t('warzone.policyVersion')">
          <el-input-number v-model="publish.policyVersion" :min="1" />
        </el-form-item>
        <el-form-item :label="t('warzone.expectedRevision')">
          <el-input-number v-model="publish.expectedRevision" :min="0" />
        </el-form-item>
        <el-form-item :label="t('warzone.reason')">
          <el-input v-model="publish.reason" maxlength="255" show-word-limit
                    :placeholder="t('warzone.reasonPlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('warzone.forcePublish')">
          <el-switch v-model="publish.force" />
        </el-form-item>
      </el-form>
      <div class="muted" style="margin-bottom: 8px">{{ t("warzone.rows") }}</div>
      <el-table :data="publish.rows" border stripe>
        <el-table-column prop="groupIndex" :label="t('warzone.col.group')" width="90" />
        <el-table-column :label="t('warzone.col.owner')" min-width="200">
          <template #default="{ row }">
            <el-select v-model="row.ownerNodeId" filterable allow-create default-first-option
                       :placeholder="t('warzone.col.owner')" style="width: 100%">
              <el-option v-for="node in nodeOptions" :key="node.nodeId" :label="node.nodeId"
                         :value="node.nodeId" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column :label="t('warzone.col.epoch')" width="130">
          <template #default="{ row }">
            <el-input-number v-model="row.ownerEpoch" :min="1" size="small" />
          </template>
        </el-table-column>
      </el-table>
      <el-button size="small" style="margin-top: 8px" @click="addRow">{{ t("warzone.addRow") }}</el-button>
      <template #footer>
        <el-button @click="publish.visible = false">{{ t("common.cancel") }}</el-button>
        <el-button type="primary" :loading="publish.submitting" @click="submitPublish">
          {{ t("common.save") }}
        </el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="switchover.visible" width="520px"
               :title="t('warzone.switchoverTitle', { group: switchover.groupIndex })">
      <el-alert v-if="switchover.error" :title="switchover.error" type="error" show-icon :closable="false"
                style="margin-bottom: 12px" />
      <el-form label-width="150px">
        <el-form-item :label="t('warzone.col.owner')">
          <span class="mono">{{ switchover.ownerNodeId }}</span>
        </el-form-item>
        <el-form-item :label="t('warzone.expectedEpoch')">
          <el-input-number v-model="switchover.expectedEpoch" :min="1" />
        </el-form-item>
        <el-form-item :label="t('warzone.target')">
          <el-select v-model="switchover.targetNodeId" filterable allow-create default-first-option
                     :placeholder="t('warzone.target')" style="width: 100%">
            <el-option v-for="node in nodeOptions" :key="node.nodeId" :label="node.nodeId"
                       :value="node.nodeId" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('warzone.force')">
          <el-switch v-model="switchover.force" />
        </el-form-item>
        <el-form-item :label="t('warzone.reason')">
          <el-input v-model="switchover.reason" maxlength="255" show-word-limit
                    :placeholder="t('warzone.reasonPlaceholder')" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="switchover.visible = false">{{ t("common.cancel") }}</el-button>
        <el-button type="primary" :loading="switchover.submitting" @click="submitSwitchover">
          {{ t("warzone.switchover") }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>
