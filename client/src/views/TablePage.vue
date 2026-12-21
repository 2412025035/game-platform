<script setup lang="ts">
/**
 * 斗地主牌桌：PixiJS 画牌桌，HTML 覆盖层放按钮与倒计时。
 *
 * 分工：牌与桌面交给 PixiJS（交互密集、需要重绘），按钮 / 倒计时 / 弹窗用普通 DOM
 * （可访问性、样式与本地化都更容易）。
 */
import { computed, onBeforeUnmount, ref, useTemplateRef } from 'vue';

import { PatternName } from '../rules/cards';
import { session } from '../state/session';
import { useTable } from '../table/useTable';

const host = useTemplateRef<HTMLElement>('host');

const {
  selectedPattern,
  selectedName,
  myTurn,
  isBidding,
  canPass,
  errorText,
  submitPlay,
  submitPass,
  submitBid,
  submitHint,
  ready,
  nextRound,
  leaveRoom,
} = useTable(host);

/** 倒计时剩余毫秒（每秒刷新）。 */
const now = ref(Date.now());
const timer = setInterval(() => (now.value = Date.now()), 500);
onBeforeUnmount(() => clearInterval(timer));

const remainingMs = computed(() => Math.max(0, (session.ddz?.deadlineMs ?? 0) - now.value));
const remainingSec = computed(() => Math.ceil(remainingMs.value / 1000));

const mySeat = computed(() => session.ddz?.seat ?? -1);
const mySeatState = computed(() => session.seats.find((s) => s.userId === session.userId)?.state ?? '');
const canReady = computed(() => session.room?.phase === 'WAITING' || session.room?.phase === undefined);

const bidding = computed(() => session.ddz?.stage === 'BIDDING');

/**
 * 叫分候选。
 *
 * 注意：{@code DdzView} 目前不下发「当前最高叫分」，所以客户端无法在本地把已经叫过的分置灰，
 * 由服务端在 {@code 3_200} 里裁决「必须高于当前最高分」。要改善体验需要在 DdzView 里补一个字段。
 */
const bidOptions = [0, 1, 2, 3];

const settlement = computed(() => session.settlement);
const dismissSettlement = () => (session.settlement = null);
</script>

<template>
  <div class="table-page">
    <div ref="host" class="canvas-host" />

    <!-- 顶部状态条 -->
    <div class="topbar">
      <span class="room">房间 {{ session.roomId || '--' }}</span>
      <span class="phase">{{ session.room?.phase ?? '未进房' }} · 第 {{ session.room?.round ?? 0 }} 局</span>
      <span class="conn" :class="session.connection">{{ session.connection }}</span>
      <button class="ghost" @click="leaveRoom">离开</button>
    </div>

    <!-- 倒计时 -->
    <div v-if="myTurn && remainingMs > 0" class="countdown" :class="{ urgent: remainingSec <= 5 }">
      {{ remainingSec }}s
    </div>

    <!-- 操作区 -->
    <div class="actions">
      <template v-if="session.ddz === null">
        <button v-if="canReady" class="primary" :disabled="mySeatState === 'READY'" @click="ready">
          {{ mySeatState === 'READY' ? '已准备' : '准备' }}
        </button>
        <button v-else class="primary" @click="nextRound">再来一局</button>
      </template>

      <template v-else-if="bidding">
        <button v-for="score in bidOptions" :key="score" class="primary"
                :disabled="!myTurn"
                @click="submitBid(score)">
          {{ score === 0 ? '不叫' : `${score} 分` }}
        </button>
      </template>

      <template v-else>
        <button class="ghost" :disabled="!myTurn" @click="submitHint">提示</button>
        <button class="primary" :disabled="!myTurn || selectedPattern === null" @click="submitPlay">
          出牌{{ selectedName ? `（${selectedName}）` : '' }}
        </button>
        <button class="ghost" :disabled="!canPass" @click="submitPass">过牌</button>
      </template>
    </div>

    <!-- 错误 / 提示 -->
    <div v-if="errorText" class="toast error" @click="errorText = ''">{{ errorText }}</div>

    <!-- 结算 -->
    <div v-if="settlement" class="modal-mask" @click.self="dismissSettlement">
      <div class="modal">
        <h3>第 {{ settlement.round }} 局结束</h3>
        <p class="summary">{{ settlement.summary }}</p>
        <ul class="deltas">
          <li v-for="d in settlement.scoreDeltas" :key="d.seat" :class="{ mine: d.seat === mySeat }">
            座位 {{ d.seat }}：{{ d.delta > 0 ? '+' : '' }}{{ d.delta }}
            <span v-if="d.seat === settlement.winnerSeat" class="winner">胜</span>
          </li>
        </ul>
        <div class="modal-actions">
          <button class="primary" @click="nextRound(); dismissSettlement()">再来一局</button>
          <button class="ghost" @click="dismissSettlement">关闭</button>
        </div>
      </div>
    </div>

    <!-- 调试：牌型名 -->
    <div class="debug-pattern" v-if="selectedPattern">
      已选：{{ PatternName[selectedPattern.type] }} · {{ selectedPattern.rank }}
    </div>
    <div class="debug-pattern" v-else-if="!isBidding && session.ddz !== null && session.ddz.table">
      桌面：{{ session.ddz.table.pattern || '过牌' }}
    </div>
  </div>
</template>

<style scoped>
.table-page {
  position: relative;
  width: 100%;
  height: 100%;
  overflow: hidden;
  user-select: none;
}
.canvas-host {
  position: absolute;
  inset: 0;
}
.topbar {
  position: absolute;
  top: 12px;
  left: 16px;
  right: 16px;
  display: flex;
  gap: 16px;
  align-items: center;
  color: #d8ecdc;
  font-size: 14px;
}
.topbar .conn {
  padding: 2px 8px;
  border-radius: 10px;
  background: #3a3a3a;
}
.topbar .conn.open {
  background: #1f6f3f;
}
.topbar .conn.reconnecting,
.topbar .conn.connecting {
  background: #8a6d1d;
}
.topbar .conn.closed {
  background: #7a2a2a;
}
.ghost {
  margin-left: auto;
}
.actions {
  position: absolute;
  left: 50%;
  bottom: 14px;
  transform: translateX(-50%);
  display: flex;
  gap: 10px;
}
button {
  border: none;
  border-radius: 20px;
  padding: 10px 22px;
  font-size: 16px;
  cursor: pointer;
  color: #fff;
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
.countdown {
  position: absolute;
  top: 52px;
  left: 50%;
  transform: translateX(-50%);
  font-size: 22px;
  font-weight: bold;
  color: #ffe9a8;
}
.countdown.urgent {
  color: #ff6b6b;
}
.toast {
  position: absolute;
  top: 90px;
  left: 50%;
  transform: translateX(-50%);
  padding: 8px 16px;
  border-radius: 8px;
  background: rgba(0, 0, 0, 0.7);
  color: #ffd3d3;
  cursor: pointer;
}
.modal-mask {
  position: absolute;
  inset: 0;
  background: rgba(0, 0, 0, 0.5);
  display: flex;
  align-items: center;
  justify-content: center;
}
.modal {
  background: #f5f2e8;
  color: #222;
  border-radius: 12px;
  padding: 20px 24px;
  min-width: 280px;
}
.modal h3 {
  margin-top: 0;
}
.modal .deltas {
  list-style: none;
  padding: 0;
}
.modal .deltas li.mine {
  font-weight: bold;
}
.modal .deltas .winner {
  margin-left: 8px;
  color: #c02828;
}
.modal-actions {
  display: flex;
  gap: 10px;
  justify-content: flex-end;
}
.debug-pattern {
  position: absolute;
  right: 16px;
  bottom: 90px;
  color: #9fc7aa;
  font-size: 13px;
}
</style>
