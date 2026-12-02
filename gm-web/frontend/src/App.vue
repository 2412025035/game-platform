<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import {
  api,
  clearCredentials,
  describeError,
  hasCredentials,
  setCredentials,
} from "./api.js";
import InfoView from "./views/InfoView.vue";
import AuditView from "./views/AuditView.vue";
import ItemsView from "./views/ItemsView.vue";
import GrantView from "./views/GrantView.vue";
import ParamsView from "./views/ParamsView.vue";
import MailsView from "./views/MailsView.vue";

const active = ref("info");
const info = ref(null);
const error = ref(null);

const authed = ref(hasCredentials());
const username = ref("");
const password = ref("");
const loginError = ref(null);
const loggingIn = ref(false);

const views = {
  info: InfoView,
  audit: AuditView,
  items: ItemsView,
  grant: GrantView,
  params: ParamsView,
  mails: MailsView,
};

const titles = {
  info: "概览",
  audit: "操作记录",
  items: "用户物品",
  grant: "物品发放",
  params: "运营参数",
  mails: "邮件",
};

const current = computed(() => views[active.value]);
const title = computed(() => titles[active.value]);

async function loadInfo() {
  try {
    info.value = await api.info();
    error.value = null;
  } catch (e) {
    error.value = describeError(e);
  }
}

async function login() {
  loginError.value = null;
  loggingIn.value = true;
  try {
    // 先用输入的凭据探一次 /api/gm/info：口令错、角色不足、跨域没配都会在这里暴露，
    // 而不是等进入页面后每个卡片各报一次错。
    setCredentials(username.value.trim(), password.value);
    info.value = await api.info();
    authed.value = true;
    password.value = "";
  } catch (e) {
    clearCredentials();
    loginError.value = describeError(e);
  } finally {
    loggingIn.value = false;
  }
}

function logout() {
  clearCredentials();
  authed.value = false;
  info.value = null;
  error.value = null;
}

// api.js 在任意请求拿到 401 时会广播这个事件：凭据在别处失效（改口令、过期）时
// 直接把界面切回登录页，而不是让用户对着一堆「未授权」卡片猜。
function onUnauthorized() {
  authed.value = false;
  info.value = null;
}

onMounted(() => {
  window.addEventListener("gm:unauthorized", onUnauthorized);
  if (authed.value) {
    loadInfo();
  }
});

onBeforeUnmount(() => {
  window.removeEventListener("gm:unauthorized", onUnauthorized);
});
</script>

<template>
  <div v-if="!authed" class="login-wrap">
    <el-card class="login" shadow="never">
      <div class="brand"><span class="logo">GM</span><span>GM 管理端</span></div>
      <div class="muted login-note">
        前端与后端分开部署：这里输入的操作员口令按 HTTP Basic 随每个请求发送，
        只保存在本标签页的 sessionStorage 里。
      </div>
      <el-form @submit.prevent="login">
        <el-form-item label="操作员">
          <el-input v-model="username" autocomplete="username" placeholder="gm.security.operators 里的 username" />
        </el-form-item>
        <el-form-item label="口令">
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
          登录
        </el-button>
      </el-form>
      <div class="hint">
        后端地址由部署目录里的 config.js 决定（<span class="mono">window.__GM_API_BASE__</span>）；
        前端与后端同源（反向代理）时留空。
      </div>
    </el-card>
  </div>

  <div v-else class="shell">
    <aside class="side">
      <div class="brand"><span class="logo">GM</span><span>GM 管理端</span></div>
      <el-menu class="menu" :default-active="active" @select="(key) => (active = key)">
        <el-menu-item index="info">概览</el-menu-item>
        <el-menu-item index="audit">操作记录</el-menu-item>
        <el-menu-item index="items">用户物品</el-menu-item>
        <el-menu-item index="grant">物品发放</el-menu-item>
        <el-menu-item index="params">运营参数</el-menu-item>
        <el-menu-item index="mails">邮件</el-menu-item>
      </el-menu>
      <div class="foot">
        <div v-if="info">{{ info.name }} {{ info.version }}</div>
        <div class="mono" v-if="info">JDK {{ info.jdk }}</div>
        <div class="muted">口令走 HTTP Basic；发放需要 GM_OPERATOR 角色</div>
      </div>
    </aside>

    <div class="main">
      <div class="topbar">
        <span class="title">{{ title }}</span>
        <span class="spacer"></span>
        <el-tag v-if="info" type="info" effect="plain" round>构建 {{ info.version }}</el-tag>
        <el-button size="small" @click="logout">退出</el-button>
      </div>
      <div class="content">
        <el-alert v-if="error" :title="error" type="error" show-icon :closable="false"
                  style="margin-bottom: 16px" />
        <component :is="current" />
      </div>
    </div>
  </div>
</template>
