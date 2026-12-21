<script setup lang="ts">
/**
 * 根组件：没有房间时是大厅，进房后切到牌桌。
 *
 * 用「是否已有房间」而不是路由来切：牌桌必须常驻（Pixi 应用重建代价大），
 * 而大厅只是一个入口页，不需要浏览器历史。
 */
import { computed } from 'vue';

import LobbyPage from './views/LobbyPage.vue';
import TablePage from './views/TablePage.vue';
import { session } from './state/session';

const inRoom = computed(() => session.roomId !== '');
</script>

<template>
  <TablePage v-if="inRoom" />
  <LobbyPage v-else />
</template>
