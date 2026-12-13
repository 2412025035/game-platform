<script setup>
import { computed, reactive, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { api, describeError } from "../api.js";
import { t } from "../i18n.js";

const TYPES = [
  { value: "SYSTEM", labelKey: "mails.typeSystem" },
  { value: "ACTIVITY", labelKey: "mails.typeActivity" },
  { value: "COMPENSATION", labelKey: "mails.typeCompensation" },
];

const REASONS = ["COMPENSATION", "ACTIVITY_REWARD", "GM_GRANT"];

const disabled = ref(false);
const error = ref(null);

const sendMode = ref("DIRECT");
const form = reactive({
  userIds: "",
  scopeType: "ALL",
  scopeId: null,
  includeFuture: false,
  type: "COMPENSATION",
  title: "",
  body: "",
  reason: "COMPENSATION",
  expireAt: null,
  attachments: [{ type: "currency", defineId: null, amount: 1 }],
});
const submitting = ref(false);
const reply = ref(null);
const requestKey = ref(newRequestKey());
const zones = ref([]);
const units = ref([]);

function newRequestKey() {
  return "web-" + Date.now() + "-" + Math.random().toString(36).slice(2, 10);
}

function parsedUserIds() {
  return [...new Set(String(form.userIds).split(/[\s,;]+/)
    .map((value) => Number(value)).filter((value) => Number.isInteger(value) && value > 0))];
}

async function loadScopes() {
  try {
    [zones.value, units.value] = await Promise.all([api.mailZones(), api.mailUnits()]);
  } catch (e) {
    // 目录不可用不应挡住 ALL；切换到 ZONE/UNIT 时会显示这里的错误。
    zones.value = [];
    units.value = [];
  }
}

const query = reactive({ userId: "", limit: 50 });
const rows = ref([]);
const loading = ref(false);
const searched = ref(false);

const lookupId = ref("");
const found = ref(null);
const lookupError = ref(null);

const needsAttachments = computed(() => form.type !== "SYSTEM");

// 只有填齐的行才会发出去：defineId / amount 任一为空就跳过。
// SYSTEM 允许空附件；其余类型至少要有一行（后端也会拒，客户端先拦是为了错误更贴近输入）。
function validAttachments() {
  return form.attachments
    .filter((row) => Number(row.defineId) > 0 && Number(row.amount) > 0)
    .map((row) => ({
      type: row.type,
      defineId: Number(row.defineId),
      amount: Number(row.amount),
    }));
}

const scopeOptions = computed(() => form.scopeType === "ZONE" ? zones.value : units.value);

const canSend = computed(() => {
  const recipientReady = sendMode.value === "DIRECT"
    ? parsedUserIds().length > 0
    : form.scopeType === "ALL" || Number(form.scopeId) > 0;
  return !submitting.value
    && recipientReady
    && form.title.trim().length > 0
    && form.reason.trim().length > 0
    && (!needsAttachments.value || validAttachments().length > 0);
});

function addAttachment() {
  form.attachments.push({ type: "currency", defineId: null, amount: 1 });
}

function removeAttachment(index) {
  form.attachments.splice(index, 1);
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

function attachmentsText(attachments) {
  if (!attachments || attachments.length === 0) {
    return t("mails.noAttachments");
  }
  return attachments.map((item) => item.type + ":" + item.defineId + "×" + item.amount)
    .join(t("common.listSeparator"));
}

// 状态顺序有意义：撤回优先于领取显示 —— 撤回后领取字段可能仍为空，但玩家已经看不到它了。
function statusOf(mail) {
  if (mail.withdrawnAtMs) {
    return { key: "mails.statusWithdrawn", type: "info" };
  }
  if (mail.claimedAtMs) {
    return { key: "mails.statusClaimed", type: "success" };
  }
  if (mail.readAtMs) {
    return { key: "mails.statusRead", type: "warning" };
  }
  return { key: "mails.statusUnread", type: "danger" };
}

function typeTag(type) {
  return { SYSTEM: "info", ACTIVITY: "warning", COMPENSATION: "success" }[type] || "info";
}

async function send() {
  error.value = null;
  reply.value = null;
  if (sendMode.value !== "DIRECT") {
    try {
      await ElMessageBox.confirm(
        t("mails.broadcastConfirm", { scope: form.scopeType, id: form.scopeId || "ALL" }),
        t("mails.broadcastConfirmTitle"),
        { type: "warning", confirmButtonText: t("mails.send"), cancelButtonText: t("common.cancel") },
      );
    } catch (e) {
      return;
    }
  }
  if (!form.expireAt) {
    const days = form.type === "ACTIVITY" ? 7 : 30;
    form.expireAt = new Date(Date.now() + days * 24 * 60 * 60 * 1000);
  }
  submitting.value = true;
  try {
    const common = {
      type: form.type,
      title: form.title.trim(),
      body: form.body,
      attachments: validAttachments(),
      reason: form.reason.trim(),
      // 首次发送为 null；超时重试时必须保留同一个绝对过期时刻。
      expireAtMs: form.expireAt ? form.expireAt.getTime() : null,
    };
    if (sendMode.value === "DIRECT") {
      reply.value = await api.sendDirectMail({
        requestKey: requestKey.value,
        userIds: parsedUserIds(),
        ...common,
      });
      ElMessage.success(t("mails.directSubmitted"));
    } else {
      reply.value = await api.sendBroadcastMail({
        requestKey: requestKey.value,
        scopeType: form.scopeType,
        scopeId: form.scopeType === "ALL" ? null : Number(form.scopeId),
        includeFuture: form.includeFuture,
        ...common,
      });
      ElMessage.success(t("mails.broadcastSent", { id: reply.value.broadcastId }));
    }
  } catch (e) {
    if (e.status === 404) {
      disabled.value = true;
    }
    error.value = describeError(e);
  } finally {
    submitting.value = false;
  }
}

function resetRequestKey() {
  requestKey.value = newRequestKey();
  reply.value = null;
}

async function terminateBroadcast() {
  if (!reply.value?.broadcastId) return;
  try {
    await ElMessageBox.confirm(t("mails.terminateConfirm"), t("mails.terminate"), { type: "warning" });
    reply.value = await api.terminateBroadcast(reply.value.broadcastId);
    ElMessage.success(t("mails.terminated"));
  } catch (e) {
    if (e !== "cancel") error.value = describeError(e);
  }
}

loadScopes();

async function load() {
  error.value = null;
  if (!(Number(query.userId) > 0)) {
    error.value = t("mails.needUserId");
    return;
  }
  loading.value = true;
  try {
    rows.value = await api.mails(Number(query.userId), Number(query.limit) || 50);
    searched.value = true;
    disabled.value = false;
  } catch (e) {
    // 404 = 这个部署没开邮件功能（gm.mail.enabled=false），不是路径写错。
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

async function findById() {
  found.value = null;
  lookupError.value = null;
  const id = lookupId.value.trim();
  if (!id) {
    lookupError.value = t("mails.needMailId");
    return;
  }
  try {
    found.value = await api.mail(id);
  } catch (e) {
    lookupError.value = describeError(e);
  }
}

async function withdraw(mail) {
  try {
    await ElMessageBox.confirm(
      t("mails.withdrawConfirm", { userId: mail.userId, title: mail.title }),
      t("mails.withdrawTitle"),
      { type: "warning", confirmButtonText: t("mails.withdraw"), cancelButtonText: t("common.cancel") },
    );
  } catch (e) {
    return;
  }
  try {
    const updated = await api.withdrawMail(mail.outboxId);
    ElMessage.success(t("mails.withdrawn", { id: updated.outboxId }));
    if (searched.value) {
      await load();
    }
    if (found.value && found.value.outboxId === updated.outboxId) {
      found.value = updated;
    }
  } catch (e) {
    // 409 = 业务拒绝（已领取 / 类型不可撤回 / 并发下已被撤回），按提示处理即可。
    if (e.status === 409) {
      ElMessage.warning(describeError(e));
      if (searched.value) {
        await load();
      }
    } else {
      error.value = describeError(e);
    }
  }
}
</script>

<template>
  <div>
    <el-alert
      v-if="disabled"
      :title="t('mails.disabledTitle')"
      type="info"
      show-icon
      :closable="false"
      :description="t('mails.disabledDescription')"
      style="margin-bottom: 16px"
    />
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 16px" />

    <el-card shadow="never" class="panel">
      <template #header>
        <div class="head">
          <span class="name">{{ t("mails.sendTitle") }}</span>
          <span class="muted">{{ t("mails.sendHint") }}</span>
        </div>
      </template>

      <el-form label-position="top">
        <el-radio-group v-model="sendMode" style="margin-bottom: 16px">
          <el-radio-button value="DIRECT">{{ t("mails.modeDirect") }}</el-radio-button>
          <el-radio-button value="BROADCAST">{{ t("mails.modeBroadcast") }}</el-radio-button>
        </el-radio-group>

        <div class="form-row">
          <el-form-item v-if="sendMode === 'DIRECT'" :label="t('mails.userIds')" style="width: 360px">
            <el-input v-model="form.userIds" type="textarea" :rows="2"
                      :placeholder="t('mails.userIdsPlaceholder')" />
          </el-form-item>
          <template v-else>
            <el-form-item :label="t('mails.scopeType')" style="width: 180px">
              <el-select v-model="form.scopeType">
                <el-option label="ALL" value="ALL" />
                <el-option label="ZONE" value="ZONE" />
                <el-option label="UNIT" value="UNIT" />
              </el-select>
            </el-form-item>
            <el-form-item v-if="form.scopeType !== 'ALL'" :label="t('mails.scopeId')" style="width: 280px">
              <el-select v-model="form.scopeId" filterable>
                <el-option v-for="item in scopeOptions" :key="form.scopeType + '-' + (item.zoneId || item.unitId)"
                           :label="form.scopeType === 'ZONE'
                             ? item.zoneId + ' · ' + item.name
                             : item.unitId + ' · ' + item.originZoneIds.join(',')"
                           :value="form.scopeType === 'ZONE' ? item.zoneId : item.unitId" />
              </el-select>
            </el-form-item>
            <el-form-item :label="t('mails.includeFuture')">
              <el-switch v-model="form.includeFuture" />
            </el-form-item>
          </template>
          <el-form-item :label="t('mails.type')" style="width: 320px">
            <el-select v-model="form.type">
              <el-option v-for="type in TYPES" :key="type.value" :label="t(type.labelKey)" :value="type.value" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('mails.reason')" style="width: 220px">
            <el-select v-model="form.reason" filterable allow-create default-first-option>
              <el-option v-for="reason in REASONS" :key="reason" :label="reason" :value="reason" />
            </el-select>
          </el-form-item>
        </div>

        <el-form-item :label="t('mails.title')">
          <el-input v-model="form.title" maxlength="64" show-word-limit
                    :placeholder="t('mails.titlePlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('mails.body')">
          <el-input v-model="form.body" type="textarea" :rows="3" maxlength="1024" show-word-limit />
        </el-form-item>

        <el-form-item :label="t('mails.attachments')">
          <div style="width: 100%">
            <div v-for="(row, index) in form.attachments" :key="index"
                 style="display: flex; gap: 8px; margin-bottom: 8px; align-items: center">
              <el-select v-model="row.type" filterable allow-create default-first-option style="width: 160px">
                <el-option :label="t('grant.typeCurrency')" value="currency" />
                <el-option :label="t('grant.typeProp')" value="prop" />
              </el-select>
              <el-input v-model="row.defineId" :placeholder="t('grant.defineIdPlaceholder')" style="width: 140px" />
              <el-input v-model="row.amount" :placeholder="t('grant.amountPlaceholder')" style="width: 140px" />
              <el-button text type="danger" :disabled="form.attachments.length === 1"
                         @click="removeAttachment(index)">
                {{ t("common.delete") }}
              </el-button>
            </div>
            <el-button size="small" @click="addAttachment">{{ t("common.add") }}</el-button>
            <span v-if="!needsAttachments" class="muted" style="margin-left: 8px">
              {{ t("mails.systemNoAttachmentsHint") }}
            </span>
          </div>
        </el-form-item>

        <el-form-item :label="t('mails.expireAt')">
          <el-date-picker v-model="form.expireAt" type="datetime"
                          :placeholder="t('mails.expireAtPlaceholder')" />
        </el-form-item>

        <el-button type="primary" :disabled="!canSend" :loading="submitting" @click="send">
          {{ t("mails.send") }}
        </el-button>
        <el-button @click="resetRequestKey">{{ t("mails.newRequestKey") }}</el-button>
        <span class="muted mono">requestKey={{ requestKey }}</span>
      </el-form>

      <div class="hint">{{ sendMode === "DIRECT" ? t("mails.directNote") : t("mails.broadcastNote") }}</div>

      <el-table v-if="reply?.results" :data="reply.results" border style="margin-top: 12px">
        <el-table-column prop="userId" :label="t('mails.recipient')" width="180" />
        <el-table-column prop="outcome" :label="t('mails.col.status')" width="180" />
        <el-table-column prop="mailId" label="mailId" width="180" />
        <el-table-column prop="message" :label="t('mails.resultMessage')" min-width="240" />
      </el-table>

      <el-descriptions v-else-if="reply?.broadcastId" :column="2" border style="margin-top: 12px">
        <el-descriptions-item label="broadcastId">
          <span class="mono">{{ reply.broadcastId }}</span>
        </el-descriptions-item>
        <el-descriptions-item :label="t('mails.col.status')">{{ reply.status }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.scopeType')">{{ reply.scopeType }} {{ reply.scopeId || "" }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.frozenZones')">{{ reply.originZoneIds?.join(",") || "ALL" }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.includeFuture')">{{ reply.includeFuture }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.expireAtLabel')">{{ formatMs(reply.expireAtMs) }}</el-descriptions-item>
      </el-descriptions>
      <el-button v-if="reply?.broadcastId && !reply.terminated" type="danger" plain
                 style="margin-top: 12px" @click="terminateBroadcast">
        {{ t("mails.terminate") }}
      </el-button>
    </el-card>

    <el-card shadow="never" class="panel">
      <template #header>
        <div class="head">
          <span class="name">{{ t("mails.mailbox") }}</span>
          <span class="muted">{{ t("mails.mailboxHint") }}</span>
        </div>
      </template>

      <div class="form-row">
        <el-input v-model="query.userId" :placeholder="t('mails.userId')" clearable style="width: 200px"
                  @keyup.enter="load" />
        <el-input v-model="query.limit" :placeholder="t('mails.limitPlaceholder')" style="width: 120px"
                  @keyup.enter="load" />
        <el-button type="primary" :loading="loading" @click="load">{{ t("common.query") }}</el-button>
        <span class="muted">{{ t("mails.mailboxPermission") }}</span>
      </div>

      <el-table :data="rows" v-loading="loading" border stripe style="margin-top: 12px"
                :empty-text="t('mails.empty')">
        <el-table-column :label="t('mails.col.outboxId')" width="180">
          <template #default="{ row }"><span class="mono">{{ row.outboxId }}</span></template>
        </el-table-column>
        <el-table-column :label="t('mails.col.type')" width="130">
          <template #default="{ row }">
            <el-tag size="small" :type="typeTag(row.type)" effect="light">{{ row.type }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('mails.col.title')" min-width="200">
          <template #default="{ row }">
            <div>{{ row.title }}</div>
            <div class="muted">{{ row.body || t("mails.noBody") }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('mails.col.attachments')" min-width="200">
          <template #default="{ row }">
            <span class="muted">{{ attachmentsText(row.attachments) }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('mails.col.status')" width="100">
          <template #default="{ row }">
            <el-tag size="small" :type="statusOf(row).type" effect="light">{{ t(statusOf(row).key) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('mails.col.time')" width="190">
          <template #default="{ row }">
            <div class="mono">{{ formatMs(row.createdAtMs) }}</div>
            <div class="muted">{{ t("mails.expiredAt", { time: formatMs(row.expireAtMs) }) }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('mails.col.operatorReason')" width="180">
          <template #default="{ row }">
            <div>{{ row.operator }}</div>
            <div class="muted">{{ row.reason }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('mails.col.action')" width="100" fixed="right">
          <template #default="{ row }">
            <el-tooltip v-if="row.type === 'SYSTEM'" :content="t('mails.withdrawSystemTip')" placement="top">
              <el-button size="small" disabled>{{ t("mails.withdraw") }}</el-button>
            </el-tooltip>
            <el-tooltip v-else-if="row.deliveryStatus !== 'PENDING'"
                        :content="t('mails.withdrawDeliveredTip')" placement="top">
              <el-button size="small" disabled>{{ t("mails.withdraw") }}</el-button>
            </el-tooltip>
            <el-button v-else size="small" type="danger" plain @click="withdraw(row)">
              {{ t("mails.withdraw") }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card shadow="never" class="panel">
      <template #header><span class="name">{{ t("mails.lookupTitle") }}</span></template>
      <div class="form-row">
        <el-input v-model="lookupId" :placeholder="t('mails.lookupPlaceholder')" clearable style="width: 260px"
                  @keyup.enter="findById" />
        <el-button @click="findById">{{ t("common.query") }}</el-button>
      </div>

      <el-alert v-if="lookupError" :title="lookupError" type="error" show-icon :closable="false"
                style="margin-top: 12px" />

      <el-descriptions v-if="found" :column="2" border style="margin-top: 12px">
        <el-descriptions-item :label="t('mails.outboxId')">
          <span class="mono">{{ found.outboxId }}</span>
        </el-descriptions-item>
        <el-descriptions-item :label="t('mails.recipient')">{{ found.userId }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.type')">{{ found.type }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.col.status')">
          <el-tag size="small" :type="statusOf(found).type" effect="light">{{ t(statusOf(found).key) }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item :label="t('mails.col.title')" :span="2">{{ found.title }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.body')" :span="2">{{ found.body || t("mails.noBody") }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.attachments')" :span="2">
          {{ attachmentsText(found.attachments) }}
        </el-descriptions-item>
        <el-descriptions-item :label="t('mails.createdAt')">{{ formatMs(found.createdAtMs) }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.expireAtLabel')">{{ formatMs(found.expireAtMs) }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.readAt')">{{ formatMs(found.readAtMs) }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.claimedAt')">{{ formatMs(found.claimedAtMs) }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.withdrawnAt')">{{ formatMs(found.withdrawnAtMs) }}</el-descriptions-item>
        <el-descriptions-item :label="t('mails.col.operatorReason')">
          {{ found.operator }} · {{ found.reason }}
        </el-descriptions-item>
      </el-descriptions>
    </el-card>
  </div>
</template>
