<script setup lang="ts">
/**
 * 大厅：连接、登录、建房 / 加入房间。
 *
 * 登录用 sessionId（令牌）而不是账号密码：正式链路是 HTTP 登录网关换取
 * loginTicket，再带着它连游戏服；本页面接受任意已拿到的 sessionId，便于联调。
 */
import { computed, ref } from 'vue';

import { cancelMatch, connect, createRoom, disconnect, joinRoom, login, session, startMatch } from '../state/session';

const wsUrl = ref(`ws://${location.hostname}:9000/ws`);
const sessionId = ref('');
const zoneId = ref(1);
const roomId = ref('');
const localError = ref('');

const connected = computed(() => session.connection === 'open');

function doConnect(): void {
  localError.value = '';
  connect(wsUrl.value);
}

function doLogin(): void {
  if (sessionId.value.trim() === '') {
    localError.value = '请填写 sessionId';
    return;
  }
  void login(sessionId.value.trim(), zoneId.value);
}

async function doCreate(): Promise<void> {
  localError.value = '';
  await createRoom();
}

async function doJoin(): Promise<void> {
  if (roomId.value.trim() === '') {
    localError.value = '请填写房间号';
    return;
  }
  await joinRoom(roomId.value.trim());
}

function doLeave(): void {
  disconnect();
}

async function doQuickMatch(): Promise<void> {
  localError.value = '';
  await startMatch('doudizhu', 0);
}

async function doCancelMatch(): Promise<void> {
  await cancelMatch('doudizhu', 0);
}
</script>

<template>
  <div class="lobby">
    <h1>斗地主</h1>
    <p class="subtitle">H5 客户端 · Vue 大厅 + PixiJS 牌桌</p>

    <section class="panel">
      <h2>连接</h2>
      <div class="row">
        <label>WebSocket</label>
        <input v-model="wsUrl" :disabled="connected" placeholder="ws://127.0.0.1:9000/ws" />
        <button v-if="!connected" class="primary" @click="doConnect">连接</button>
        <button v-else class="ghost" @click="doLeave">断开</button>
        <span class="status" :class="session.connection">{{ session.connection }}</span>
      </div>
    </section>

    <section class="panel">
      <h2>登录</h2>
      <div class="row">
        <label>sessionId</label>
        <input v-model="sessionId" :disabled="session.loggedIn" placeholder="登录网关下发的 loginTicket" />
      </div>
      <div class="row">
        <label>区服</label>
        <input v-model.number="zoneId" type="number" min="1" :disabled="session.loggedIn" />
        <button v-if="!session.loggedIn" class="primary" :disabled="!connected" @click="doLogin">登录</button>
        <span v-else class="status open">已登录 · userId {{ session.userId }}</span>
      </div>
    </section>

    <section class="panel">
      <h2>房间</h2>
      <div class="row">
        <button class="primary" :disabled="!session.loggedIn" @click="doCreate">创建房间</button>
      </div>
      <div class="row">
        <label>房间号</label>
        <input v-model="roomId" placeholder="例如 100001" />
        <button class="primary" :disabled="!session.loggedIn" @click="doJoin">加入</button>
      </div>
      <p v-if="session.roomId" class="current">当前房间：{{ session.roomId }}</p>
    </section>

    <section class="panel">
      <h2>快速匹配</h2>
      <div class="row">
        <button class="primary" :disabled="!session.loggedIn || session.matching !== null" @click="doQuickMatch">
          开始匹配
        </button>
        <button class="ghost" :disabled="session.matching === null" @click="doCancelMatch">取消匹配</button>
        <span v-if="session.matching !== null" class="current">
          {{ session.matching.status }} · 排队第 {{ session.matching.position }} 位
        </span>
      </div>
    </section>

    <p v-if="localError" class="error">{{ localError }}</p>
    <p v-if="session.error" class="error">{{ session.error }}</p>
  </div>
</template>

<style scoped>
.lobby {
  max-width: 560px;
  margin: 0 auto;
  padding: 32px 16px 48px;
  color: #e8f4ea;
}
h1 {
  margin: 0;
  font-size: 32px;
}
.subtitle {
  color: #9fc7aa;
  margin-top: 4px;
}
.panel {
  margin-top: 20px;
  padding: 16px;
  border-radius: 12px;
  background: #1b2f24;
}
.panel h2 {
  margin: 0 0 12px;
  font-size: 16px;
  color: #cfe8d6;
}
.row {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 10px;
}
.row label {
  width: 84px;
  color: #9fc7aa;
  font-size: 14px;
}
input {
  flex: 1;
  min-width: 0;
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid #33523f;
  background: #12231a;
  color: #e8f4ea;
}
button {
  border: none;
  border-radius: 16px;
  padding: 8px 18px;
  font-size: 14px;
  color: #fff;
  cursor: pointer;
}
button.primary {
  background: #e0a526;
}
button.ghost {
  background: #2c5c40;
}
button:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}
.status {
  font-size: 13px;
  padding: 2px 8px;
  border-radius: 10px;
  background: #3a3a3a;
}
.status.open {
  background: #1f6f3f;
}
.error {
  color: #ff9d9d;
}
.current {
  color: #ffe9a8;
}
</style>
