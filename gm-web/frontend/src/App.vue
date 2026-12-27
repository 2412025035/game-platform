<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import {
  api,
  describeError,
  login as loginRequest,
  logout as logoutRequest,
} from "./api.js";
import InfoView from "./views/InfoView.vue";
import AuditView from "./views/AuditView.vue";
import ItemsView from "./views/ItemsView.vue";
import GrantView from "./views/GrantView.vue";
import ApprovalView from "./views/ApprovalView.vue";
import ApprovalRulesView from "./views/ApprovalRulesView.vue";
import ParamsView from "./views/ParamsView.vue";
import MailsView from "./views/MailsView.vue";
import ConfigTablesView from "./views/ConfigTablesView.vue";
import PermitsView from "./views/PermitsView.vue";
import WarZoneView from "./views/WarZoneView.vue";
import CrossServerView from "./views/CrossServerView.vue";
import RiskView from "./views/RiskView.vue";
import AssetReleaseView from "./views/AssetReleaseView.vue";
import CanaryDashboardView from "./views/CanaryDashboardView.vue";
import { elementLocale, locale, localeOptions, setLocale, t } from "./i18n.js";

const active = ref("info");
const info = ref(null);
const error = ref(null);

const authed = ref(false);
const username = ref("");
const password = ref("");
const loginError = ref(null);
const loggingIn = ref(false);

const views = {
  info: InfoView,
  audit: AuditView,
  items: ItemsView,
  grant: GrantView,
  approval: ApprovalView,
  approvalRules: ApprovalRulesView,
  params: ParamsView,
  mails: MailsView,
  tables: ConfigTablesView,
  permits: PermitsView,
  warzone: WarZoneView,
  crossServer: CrossServerView,
  risk: RiskView,
  assetRelease: AssetReleaseView,
  canaryDashboard: CanaryDashboardView,
};

const titleKeys = {
  info: "nav.info",
  audit: "nav.audit",
  items: "nav.items",
  grant: "nav.grant",
  approval: "nav.approval",
  approvalRules: "nav.approvalRules",
  params: "nav.params",
  mails: "nav.mails",
  tables: "nav.tables",
  permits: "nav.permits",
  warzone: "nav.warzone",
  crossServer: "nav.crossServer",
  risk: "nav.risk",
  assetRelease: "nav.assetRelease",
  canaryDashboard: "nav.canaryDashboard",
};

const current = computed(() => views[active.value]);
const title = computed(() => t(titleKeys[active.value]));
const canOperateItems = computed(() => Boolean(info.value?.roles?.includes("ROLE_GM_OPERATOR")));
const currentProps = computed(() => {
  if (active.value === "grant" || active.value === "canaryDashboard") {
    return { canOperate: canOperateItems.value };
  }
  return {};
});

// 刷新后没有内存登录态：靠服务端会话再探一次。401 时 api.js 会广播 gm:unauthorized，
// 界面保持登录页；成功则直接进入。
async function restoreSession() {
  try {
    info.value = await api.info();
    authed.value = true;
    error.value = null;
  } catch (e) {
    authed.value = false;
  }
}

async function login() {
  loginError.value = null;
  loggingIn.value = true;
  try {
    // 先登录再探一次 /api/gm/info：口令错、角色不足、跨域没配都会在这里暴露，
    // 而不是等进入页面后每个卡片各报一次错。
    await loginRequest(username.value.trim(), password.value);
    info.value = await api.info();
    authed.value = true;
    password.value = "";
  } catch (e) {
    loginError.value = describeError(e);
  } finally {
    loggingIn.value = false;
  }
}

async function logout() {
  try {
    await logoutRequest();
  } finally {
    authed.value = false;
    info.value = null;
    error.value = null;
  }
}

// api.js 在任意请求拿到 401 时会广播这个事件：凭据在别处失效（改口令、过期）时
// 直接把界面切回登录页，而不是让用户对着一堆「未授权」卡片猜。
function onUnauthorized() {
  authed.value = false;
  info.value = null;
}

onMounted(() => {
  window.addEventListener("gm:unauthorized", onUnauthorized);
  // 刷新页面后前端内存里没有登录态，但服务端会话可能仍然有效：
  // 试一次 /api/gm/info，成功就直接进界面，401 会由 api.js 广播回登录页。
  restoreSession();
});

onBeforeUnmount(() => {
  window.removeEventListener("gm:unauthorized", onUnauthorized);
});
</script>

<template>
  <el-config-provider :locale="elementLocale">
    <div v-if="!authed" class="login-wrap">
      <el-card class="login" shadow="never">
        <div class="brand">
          <span class="logo">GM</span><span>{{ t("app.brand") }}</span>
          <span style="flex: 1"></span>
          <el-select :model-value="locale" size="small" style="width: 104px" @change="setLocale">
            <el-option v-for="option in localeOptions" :key="option.value"
                       :label="option.label" :value="option.value" />
          </el-select>
        </div>
        <div class="muted login-note">{{ t("app.login.note") }}</div>
        <el-form @submit.prevent="login">
          <el-form-item :label="t('app.login.operator')">
            <el-input v-model="username" autocomplete="username"
                      :placeholder="t('app.login.operatorPlaceholder')" />
          </el-form-item>
          <el-form-item :label="t('app.login.password')">
            <!-- 回车由 el-form 的 submit 处理：再挂 keyup.enter 会让同一次回车发两次登录请求 -->
            <el-input
              v-model="password"
              type="password"
              show-password
              autocomplete="current-password"
            />
          </el-form-item>
          <el-alert v-if="loginError" :title="loginError" type="error" show-icon :closable="false"
                    style="margin-bottom: 12px" />
          <el-button type="primary" native-type="submit" :loading="loggingIn" style="width: 100%">
            {{ t("app.login.submit") }}
          </el-button>
        </el-form>
        <div class="hint">{{ t("app.login.hint") }}</div>
      </el-card>
    </div>

    <div v-else class="shell">
      <aside class="side">
        <div class="brand"><span class="logo">GM</span><span>{{ t("app.brand") }}</span></div>
        <el-menu class="menu" :default-active="active" @select="(key) => (active = key)">
          <el-menu-item index="info">{{ t("nav.info") }}</el-menu-item>
          <el-menu-item index="audit">{{ t("nav.audit") }}</el-menu-item>
          <el-menu-item index="items">{{ t("nav.items") }}</el-menu-item>
          <el-menu-item index="grant">{{ t("nav.grant") }}</el-menu-item>
          <el-menu-item index="approval">{{ t("nav.approval") }}</el-menu-item>
          <el-menu-item index="approvalRules">{{ t("nav.approvalRules") }}</el-menu-item>
          <el-menu-item index="params">{{ t("nav.params") }}</el-menu-item>
          <el-menu-item index="mails">{{ t("nav.mails") }}</el-menu-item>
          <el-menu-item index="tables">{{ t("nav.tables") }}</el-menu-item>
          <el-menu-item index="permits">{{ t("nav.permits") }}</el-menu-item>
          <el-menu-item index="warzone">{{ t("nav.warzone") }}</el-menu-item>
          <el-menu-item index="crossServer">{{ t("nav.crossServer") }}</el-menu-item>
          <el-menu-item index="risk">{{ t("nav.risk") }}</el-menu-item>
          <el-menu-item index="assetRelease">{{ t("nav.assetRelease") }}</el-menu-item>
          <el-menu-item index="canaryDashboard">{{ t("nav.canaryDashboard") }}</el-menu-item>
        </el-menu>
        <div class="foot">
          <div v-if="info">{{ info.name }} {{ info.version }}</div>
          <div class="mono" v-if="info">JDK {{ info.jdk }}</div>
          <div class="muted">{{ t("app.footer.hint") }}</div>
        </div>
      </aside>

      <div class="main">
        <div class="topbar">
          <span class="title">{{ title }}</span>
          <span class="spacer"></span>
          <el-select :model-value="locale" size="small" style="width: 104px" @change="setLocale">
            <el-option v-for="option in localeOptions" :key="option.value"
                       :label="option.label" :value="option.value" />
          </el-select>
          <el-tag v-if="info" type="info" effect="plain" round>{{ t("app.build", { version: info.version }) }}</el-tag>
          <el-button size="small" @click="logout">{{ t("app.logout") }}</el-button>
        </div>
        <div class="content">
          <el-alert v-if="error" :title="error" type="error" show-icon :closable="false"
                    style="margin-bottom: 16px" />
          <component :is="current" v-bind="currentProps" />
        </div>
      </div>
    </div>
  </el-config-provider>
</template>
