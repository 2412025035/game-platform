<script setup lang="ts">
/**
 * 根组件：没有房间时是大厅，进房后切到牌桌。
 *
 * 用「是否已有房间」而不是路由来切：牌桌必须常驻（Pixi 应用重建代价大），
 * 而大厅只是一个入口页，不需要浏览器历史。
 *
 * <p>资源热更的提示也在这里：启动时的更新在大厅里静默生效（下次进入）；
 * 离开房间后再检查一次，有新版就提示「刷新后生效」，但绝不在牌桌里刷新。
 */
import { computed, ref, watch } from 'vue';

import LobbyPage from './views/LobbyPage.vue';
import TablePage from './views/TablePage.vue';
import { session } from './state/session';
import { bootstrapUpdates } from './hotupdate/bootstrap';

const inRoom = computed(() => session.roomId !== '');

/** 已下载但尚未生效的更新。 */
const pendingUpdate = ref(false);
const checking = ref(false);

async function check(): Promise<void> {
  if (checking.value) {
    return;
  }
  checking.value = true;
  try {
    const outcome = await bootstrapUpdates(['doudizhu'], session.roomId);
    if (outcome !== null && ((outcome.shell?.updated ?? false) || Object.values(outcome.apps).some((a) => a.updated))) {
      pendingUpdate.value = true;
    }
  } finally {
    checking.value = false;
  }
}

// 离开房间（回到大厅）时再查一次：牌桌里不打断，回到大厅才提示。
watch(inRoom, (inside) => {
  if (!inside) {
    void check();
  }
});

function reload(): void {
  if (!inRoom.value) {
    location.reload();
  }
}
</script>

<template>
  <div v-if="pendingUpdate" class="update-bar">
    <span>{{ inRoom ? '有新版本已下载，本局结束后刷新生效' : '有新版本已下载，刷新后生效' }}</span>
    <button v-if="!inRoom" class="update-action" @click="reload">立即刷新</button>
    <button class="update-dismiss" @click="pendingUpdate = false">稍后</button>
  </div>
  <TablePage v-if="inRoom" />
  <LobbyPage v-else />
</template>

<style scoped>
.update-bar {
  position: sticky;
  top: 0;
  z-index: 10;
  display: flex;
  gap: 12px;
  align-items: center;
  padding: 8px 16px;
  font-size: 14px;
  color: #0b2a18;
  background: #ffe9a8;
}
.update-action,
.update-dismiss {
  border: none;
  border-radius: 12px;
  padding: 4px 12px;
  font-size: 13px;
  cursor: pointer;
}
.update-action {
  background: #1f6f3f;
  color: #fff;
}
.update-dismiss {
  margin-left: auto;
  background: transparent;
  color: #4a3b00;
  text-decoration: underline;
}
</style>
