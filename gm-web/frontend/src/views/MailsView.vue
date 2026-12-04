<script setup>
import { computed, reactive, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { api, describeError } from "../api.js";

const TYPES = [
  { value: "SYSTEM", label: "SYSTEM（公告：不可撤回，可无附件）" },
  { value: "ACTIVITY", label: "ACTIVITY（活动：默认 7 天）" },
  { value: "COMPENSATION", label: "COMPENSATION（补偿：默认 30 天）" },
];

const REASONS = ["COMPENSATION", "ACTIVITY_REWARD", "GM_GRANT"];

const disabled = ref(false);
const error = ref(null);

const form = reactive({
  userId: null,
  type: "COMPENSATION",
  title: "",
  body: "",
  reason: "COMPENSATION",
  expireAt: null,
  attachments: [{ type: "currency", defineId: null, amount: 1 }],
});
const submitting = ref(false);
const reply = ref(null);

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

const canSend = computed(() =>
  !submitting.value
  && Number(form.userId) > 0
  && form.title.trim().length > 0
  && form.reason.trim().length > 0
  && (!needsAttachments.value || validAttachments().length > 0));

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
    return "（无附件）";
  }
  return attachments.map((item) => item.type + ":" + item.defineId + "×" + item.amount).join("，");
}

// 状态顺序有意义：撤回优先于领取显示 —— 撤回后领取字段可能仍为空，但玩家已经看不到它了。
function statusOf(mail) {
  if (mail.withdrawnAtMs) {
    return { text: "已撤回", type: "info" };
  }
  if (mail.claimedAtMs) {
    return { text: "已领取", type: "success" };
  }
  if (mail.readAtMs) {
    return { text: "已读", type: "warning" };
  }
  return { text: "未读", type: "danger" };
}

function typeTag(type) {
  return { SYSTEM: "info", ACTIVITY: "warning", COMPENSATION: "success" }[type] || "info";
}

async function send() {
  error.value = null;
  reply.value = null;
  submitting.value = true;
  try {
    reply.value = await api.sendMail({
      userId: Number(form.userId),
      type: form.type,
      title: form.title.trim(),
      body: form.body,
      // 只发填齐的行：SYSTEM 可以是空数组，其余类型由 canSend 保证至少一行
      attachments: validAttachments(),
      reason: form.reason.trim(),
      expireAtMs: form.expireAt ? form.expireAt.getTime() : null,
    });
    ElMessage.success("已写入：" + reply.value.outboxId);
  } catch (e) {
    if (e.status === 404) {
      disabled.value = true;
    }
    error.value = describeError(e);
  } finally {
    submitting.value = false;
  }
}

async function load() {
  error.value = null;
  if (!(Number(query.userId) > 0)) {
    error.value = "先填玩家 userId（正整数）";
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
    lookupError.value = "先填邮件 id";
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
      `撤回后玩家 ${mail.userId} 将看不到这封「${mail.title}」；已领取的邮件不能撤回。`,
      "撤回邮件",
      { type: "warning", confirmButtonText: "撤回", cancelButtonText: "取消" },
    );
  } catch (e) {
    return;
  }
  try {
    const updated = await api.withdrawMail(mail.outboxId);
    ElMessage.success("已撤回：" + updated.outboxId);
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
      title="邮件功能未启用"
      type="info"
      show-icon
      :closable="false"
      description="这个部署没有开启邮件接口（gm.mail.enabled=false）。它需要 platform_gm 库连接（写 user_mail_outbox）与节点号（gm.mail.node-id）；投递到玩家分片由离线工具 MailOutboxDeliverMain 完成。"
      style="margin-bottom: 16px"
    />
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 16px" />

    <el-card shadow="never" class="panel">
      <template #header>
        <div class="head">
          <span class="name">发邮件</span>
          <span class="muted">需要 GM_OPERATOR 角色；发信不碰玩家库存，玩家领取时才发物品</span>
        </div>
      </template>

      <el-form label-position="top">
        <div class="form-row">
          <el-form-item label="userId" style="width: 200px">
            <el-input v-model="form.userId" placeholder="正整数" />
          </el-form-item>
          <el-form-item label="类型" style="width: 320px">
            <el-select v-model="form.type">
              <el-option v-for="type in TYPES" :key="type.value" :label="type.label" :value="type.value" />
            </el-select>
          </el-form-item>
          <el-form-item label="原因（进流水）" style="width: 220px">
            <el-select v-model="form.reason" filterable allow-create default-first-option>
              <el-option v-for="reason in REASONS" :key="reason" :label="reason" :value="reason" />
            </el-select>
          </el-form-item>
        </div>

        <el-form-item label="标题">
          <el-input v-model="form.title" maxlength="64" show-word-limit placeholder="玩家列表里要能一眼认出这封邮件" />
        </el-form-item>
        <el-form-item label="正文">
          <el-input v-model="form.body" type="textarea" :rows="3" maxlength="1024" show-word-limit />
        </el-form-item>

        <el-form-item label="附件">
          <div style="width: 100%">
            <div v-for="(row, index) in form.attachments" :key="index"
                 style="display: flex; gap: 8px; margin-bottom: 8px; align-items: center">
              <el-select v-model="row.type" filterable allow-create default-first-option style="width: 160px">
                <el-option label="currency（货币）" value="currency" />
                <el-option label="prop（道具）" value="prop" />
              </el-select>
              <el-input v-model="row.defineId" placeholder="定义 id" style="width: 140px" />
              <el-input v-model="row.amount" placeholder="数量" style="width: 140px" />
              <el-button text type="danger" :disabled="form.attachments.length === 1"
                         @click="removeAttachment(index)">
                删除
              </el-button>
            </div>
            <el-button size="small" @click="addAttachment">添加一项</el-button>
            <span v-if="!needsAttachments" class="muted" style="margin-left: 8px">
              公告类型允许不带附件（带了也照发）
            </span>
          </div>
        </el-form-item>

        <el-form-item label="过期时刻（留空 = 按类型默认）">
          <el-date-picker v-model="form.expireAt" type="datetime" placeholder="按类型默认（活动 7 天 / 其余 30 天）" />
        </el-form-item>

        <el-button type="primary" :disabled="!canSend" :loading="submitting" @click="send">发送</el-button>
      </el-form>

      <div class="hint">
        邮件 id 由服务端生成一次并随结果返回；附件同样要过发放范围白名单（与「物品发放」同一套规则）。
        邮箱满了会被拒绝（409 MAILBOX_FULL）—— 让玩家领取或清理过期邮件，不要调大上限绕过。
      </div>

      <el-descriptions v-if="reply" :column="2" border style="margin-top: 12px">
        <el-descriptions-item label="受理 id"><span class="mono">{{ reply.outboxId }}</span></el-descriptions-item>
        <el-descriptions-item label="收件人">{{ reply.userId }}</el-descriptions-item>
        <el-descriptions-item label="类型">{{ reply.type }}</el-descriptions-item>
        <el-descriptions-item label="附件">{{ attachmentsText(reply.attachments) }}</el-descriptions-item>
        <el-descriptions-item label="操作员">{{ reply.operator }}</el-descriptions-item>
        <el-descriptions-item label="发送时间">{{ formatMs(reply.createdAtMs) }}</el-descriptions-item>
        <el-descriptions-item label="过期时间">{{ formatMs(reply.expireAtMs) }}</el-descriptions-item>
        <el-descriptions-item label="原因">{{ reply.reason }}</el-descriptions-item>
      </el-descriptions>
    </el-card>

    <el-card shadow="never" class="panel">
      <template #header>
        <div class="head">
          <span class="name">玩家邮箱</span>
          <span class="muted">只列未撤回、未过期的；已领取的仍显示</span>
        </div>
      </template>

      <div class="form-row">
        <el-input v-model="query.userId" placeholder="userId" clearable style="width: 200px"
                  @keyup.enter="load" />
        <el-input v-model="query.limit" placeholder="条数上限" style="width: 120px" @keyup.enter="load" />
        <el-button type="primary" :loading="loading" @click="load">查询</el-button>
        <span class="muted">读权限即可（GM_VIEWER）；撤回需要 GM_OPERATOR</span>
      </div>

      <el-table :data="rows" v-loading="loading" border stripe style="margin-top: 12px"
                empty-text="没有邮件（或还没查询）">
        <el-table-column label="受理 id" width="180">
          <template #default="{ row }"><span class="mono">{{ row.outboxId }}</span></template>
        </el-table-column>
        <el-table-column label="类型" width="130">
          <template #default="{ row }">
            <el-tag size="small" :type="typeTag(row.type)" effect="light">{{ row.type }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="标题" min-width="200">
          <template #default="{ row }">
            <div>{{ row.title }}</div>
            <div class="muted">{{ row.body || "（无正文）" }}</div>
          </template>
        </el-table-column>
        <el-table-column label="附件" min-width="200">
          <template #default="{ row }">
            <span class="muted">{{ attachmentsText(row.attachments) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag size="small" :type="statusOf(row).type" effect="light">{{ statusOf(row).text }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="发送 / 过期" width="190">
          <template #default="{ row }">
            <div class="mono">{{ formatMs(row.createdAtMs) }}</div>
            <div class="muted">过期 {{ formatMs(row.expireAtMs) }}</div>
          </template>
        </el-table-column>
        <el-table-column label="操作员 / 原因" width="180">
          <template #default="{ row }">
            <div>{{ row.operator }}</div>
            <div class="muted">{{ row.reason }}</div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="100" fixed="right">
          <template #default="{ row }">
            <el-tooltip v-if="row.type === 'SYSTEM'" content="公告不允许撤回（撤回公告等于篡改内容）" placement="top">
              <el-button size="small" disabled>撤回</el-button>
            </el-tooltip>
            <el-tooltip v-else-if="row.claimedAtMs" content="已领取的不能撤回：撤回已领取等于扣款" placement="top">
              <el-button size="small" disabled>撤回</el-button>
            </el-tooltip>
            <el-button v-else size="small" type="danger" plain @click="withdraw(row)">撤回</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card shadow="never" class="panel">
      <template #header><span class="name">按邮件 id 查询</span></template>
      <div class="form-row">
        <el-input v-model="lookupId" placeholder="outboxId" clearable style="width: 260px" @keyup.enter="findById" />
        <el-button @click="findById">查询</el-button>
      </div>

      <el-alert v-if="lookupError" :title="lookupError" type="error" show-icon :closable="false"
                style="margin-top: 12px" />

      <el-descriptions v-if="found" :column="2" border style="margin-top: 12px">
        <el-descriptions-item label="受理 id"><span class="mono">{{ found.outboxId }}</span></el-descriptions-item>
        <el-descriptions-item label="收件人">{{ found.userId }}</el-descriptions-item>
        <el-descriptions-item label="类型">{{ found.type }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag size="small" :type="statusOf(found).type" effect="light">{{ statusOf(found).text }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="标题" :span="2">{{ found.title }}</el-descriptions-item>
        <el-descriptions-item label="正文" :span="2">{{ found.body || "（无正文）" }}</el-descriptions-item>
        <el-descriptions-item label="附件" :span="2">{{ attachmentsText(found.attachments) }}</el-descriptions-item>
        <el-descriptions-item label="发送时间">{{ formatMs(found.createdAtMs) }}</el-descriptions-item>
        <el-descriptions-item label="过期时间">{{ formatMs(found.expireAtMs) }}</el-descriptions-item>
        <el-descriptions-item label="已读时间">{{ formatMs(found.readAtMs) }}</el-descriptions-item>
        <el-descriptions-item label="领取时间">{{ formatMs(found.claimedAtMs) }}</el-descriptions-item>
        <el-descriptions-item label="撤回时间">{{ formatMs(found.withdrawnAtMs) }}</el-descriptions-item>
        <el-descriptions-item label="操作员 / 原因">{{ found.operator }} · {{ found.reason }}</el-descriptions-item>
      </el-descriptions>
    </el-card>
  </div>
</template>
