<script setup>
import { computed, onMounted, ref } from "vue";
import { api, describeError } from "./api.js";
import InfoView from "./views/InfoView.vue";
import AuditView from "./views/AuditView.vue";
import ItemsView from "./views/ItemsView.vue";
import GrantView from "./views/GrantView.vue";
import ParamsView from "./views/ParamsView.vue";

const active = ref("info");
const info = ref(null);
const error = ref(null);

const views = {
  info: InfoView,
  audit: AuditView,
  items: ItemsView,
  grant: GrantView,
  params: ParamsView,
};

const titles = {
  info: "概览",
  audit: "操作记录",
  items: "用户物品",
  grant: "物品发放",
  params: "运营参数",
};

const current = computed(() => views[active.value]);
const title = computed(() => titles[active.value]);

onMounted(async () => {
  try {
    info.value = await api.info();
  } catch (e) {
    error.value = describeError(e);
  }
});
</script>

<template>
  <div class="shell">
    <aside class="side">
      <div class="brand"><span class="logo">GM</span><span>GM 管理端</span></div>
      <el-menu class="menu" :default-active="active" @select="(key) => (active = key)">
        <el-menu-item index="info">概览</el-menu-item>
        <el-menu-item index="audit">操作记录</el-menu-item>
        <el-menu-item index="items">用户物品</el-menu-item>
        <el-menu-item index="grant">物品发放</el-menu-item>
        <el-menu-item index="params">运营参数</el-menu-item>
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
      </div>
      <div class="content">
        <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 16px" />
        <component :is="current" />
      </div>
    </div>
  </div>
</template>
