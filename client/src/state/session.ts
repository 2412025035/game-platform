/**
 * 客户端会话状态（Vue 的 reactive 单例）。
 *
 * <h2>职责</h2>
 * <ul>
 *   <li>持有连接、登录凭据与房间/斗地主两份视图；</li>
 *   <li>把下行 cmd 解码后写回视图（{@code 2_100} 全量同步是唯一恢复路径）；</li>
 *   <li>重连后重放「登录 → 进房」：两者都是幂等的，不需要额外的会话恢复协议。</li>
 * </ul>
 *
 * <h2>为什么不信任本地视图</h2>
 * 所有状态都来自服务端推送；本地规则包只用于按钮可用性与选牌提示，
 * 任何出牌最终由服务端判定（错误走 {@code 3_200}）。
 */
import { reactive } from 'vue';

import { GameConnection, type ConnectionState } from '../sdk/connection';
import { DdzCmd, RequestType, ResponseType, RoomCmd, UserCmd } from '../sdk/commands';
import { syncCanaryGroupFromLogin } from '../sdk/loginGateway';
import { clearAuthTicket, setAuthTicket } from '../sdk/authTicket';
import { reportClientMetrics } from '../hotupdate/metricsReporter';
import { decodePb, encodePb } from '../sdk/pb';
import type { CardPattern } from '../rules/cards';
import { parsePattern } from '../rules/pattern';
import { sortHand } from '../rules/cards';

/** 座位视图（{@code SeatView}）。 */
export interface SeatView {
  index: number;
  userId: number;
  state: string;
  offlineSinceMs: number;
}

/** 房间元信息（{@code RoomInfo}）。 */
export interface RoomInfo {
  roomId: string;
  roomType: string;
  gameType: string;
  phase: string;
  round: number;
  stateVersion: number;
  deadlineMs: number;
  maxSeats: number;
}

/** 座位公开信息（{@code DdzPlayerView}）。 */
export interface DdzPlayerView {
  seat: number;
  userId: number;
  handCount: number;
  landlord: boolean;
  acted: boolean;
  trustee: boolean;
}

/** 桌面最后一手（{@code DdzTablePlay}）。 */
export interface DdzTablePlay {
  seat: number;
  cards: number[];
  pattern: string;
}

/** 自己的全量游戏视图（{@code DdzView}）。 */
export interface DdzView {
  seat: number;
  hand: number[];
  bottom: number[];
  landlordSeat: number;
  stage: string;
  turnSeat: number;
  deadlineMs: number;
  players: DdzPlayerView[];
  table: DdzTablePlay | null;
  myBid: number;
}

interface State {
  connection: ConnectionState;
  loggedIn: boolean;
  userId: number;
  roomId: string;
  room: RoomInfo | null;
  seats: SeatView[];
  ddz: DdzView | null;
  /** 最后一条错误/提示文本（3_200 / 2_200）。 */
  error: string;
  settlement: { round: number; scoreDeltas: { seat: number; delta: number }[]; winnerSeat: number; summary: string } | null;
  /** 提示牌（3_3 回包），由牌桌高亮。 */
  hint: number[];
  /** 匹配等待态（2_104 回执）：null = 没在匹配。 */
  matching: { roomType: string; status: string; position: number } | null;
  /** 最近一次匹配结果（2_103）：凑齐一桌后由服务端推来。 */
  matchResult: { roomId: string; roomType: string; linkMode: string; route: string; userIds: number[] } | null;
}

const state = reactive<State>({
  connection: 'idle',
  loggedIn: false,
  userId: 0,
  roomId: '',
  room: null,
  seats: [],
  ddz: null,
  error: '',
  settlement: null,
  hint: [],
  matching: null,
  matchResult: null,
});

/** 客户端版本（同时用于灰度分组与登录上报）。 */
export const CLIENT_VERSION = 'h5-ddz-0.1';

let connection: GameConnection | null = null;
let credentials: { sessionId: string; zoneId: number } | null = null;

/** 只读视图（组件直接用它）。 */
export const session = state;

/** 建立连接并开始接收消息。 */
export function connect(url: string): void {
  if (connection !== null) {
    return;
  }
  connection = new GameConnection({ url });
  connection.onState((s) => {
    state.connection = s;
    if (s === 'open' && credentials !== null) {
      // 重连：重新登录；进房在登录成功之后重放。
      void login(credentials.sessionId, credentials.zoneId);
    }
  });
  connection.onCmd((message) => {
    void onIncoming(message.cmd, message.payload);
  });
  connection.open();
}

export function disconnect(): void {
  connection?.close();
  connection = null;
  state.connection = 'closed';
}

/** 发送一条请求（自动查 RequestType）。 */
async function send(cmd: string, value: Record<string, unknown>): Promise<void> {
  const fullName = RequestType[cmd];
  if (fullName === undefined) {
    throw new Error(`未知上行命令: ${cmd}`);
  }
  if (connection === null) {
    throw new Error('尚未连接服务器');
  }
  const payload = await encodePb(fullName, value);
  connection.send(cmd, payload);
}

// ---------------------------------------------------------------- 上行动作

export async function login(sessionId: string, zoneId: number): Promise<void> {
  credentials = { sessionId, zoneId };
  // 登录票据同时用于灰度同步与指标上报鉴权（只存内存，不落盘）。
  setAuthTicket(sessionId);
  await send(UserCmd.LOGIN, {
    sessionId,
    zoneId,
    reconnect: state.loggedIn,
    clientVersion: CLIENT_VERSION,
    deviceInfo: navigator.userAgent,
    os: 'web',
  });
}

export async function createRoom(roomType = 'doudizhu'): Promise<void> {
  await send(RoomCmd.CREATE, { roomType });
}

export async function joinRoom(roomId: string): Promise<void> {
  await send(RoomCmd.JOIN, { roomId });
}

export async function leaveRoom(): Promise<void> {
  if (state.roomId !== '') {
    await send(RoomCmd.LEAVE, { roomId: state.roomId });
  }
}

export async function ready(): Promise<void> {
  await send(RoomCmd.READY, { roomId: state.roomId });
}

export async function nextRound(): Promise<void> {
  await send(RoomCmd.NEXT_ROUND, { roomId: state.roomId });
}

/** 快速匹配：入队，等待 2_103 推送结果。 */
export async function startMatch(roomType = 'doudizhu', rating = 0): Promise<void> {
  await send(RoomCmd.MATCH, { roomType, rating });
}

/** 取消匹配（幂等）。 */
export async function cancelMatch(roomType = 'doudizhu', ratingBucket = 0): Promise<void> {
  await send(RoomCmd.MATCH_CANCEL, { roomType, ratingBucket });
}

export async function bid(score: number): Promise<void> {
  await send(DdzCmd.BID, { roomId: state.roomId, score });
}

export async function play(cards: number[]): Promise<void> {
  await send(DdzCmd.PLAY, { roomId: state.roomId, cards });
}

export async function pass(): Promise<void> {
  await send(DdzCmd.PASS, { roomId: state.roomId });
}

export async function hint(): Promise<void> {
  await send(DdzCmd.HINT, { roomId: state.roomId });
}

// ---------------------------------------------------------------- 下行处理

async function onIncoming(cmd: string, payload: Uint8Array): Promise<void> {
  const fullName = ResponseType[cmd];
  if (fullName === undefined) {
    return; // 未使用的下行
  }
  const message = await decodePb(fullName, payload);
  switch (cmd) {
    case UserCmd.LOGIN: {
      const resultConst = Number(message.resultConst ?? -1);
      if (resultConst !== 0) {
        state.error = `登录失败(${resultConst}): ${String(message.resultMsg ?? '')}`;
        credentials = null;
        clearAuthTicket();
        return;
      }
      state.loggedIn = true;
      state.userId = Number(message.userId ?? 0);
      state.error = '';
      // 登录成功后向登录网关同步本次分流命中的灰度组（未配置网关时不请求，失败不影响登录）。
      if (credentials !== null) {
        void syncCanaryGroupFromLogin(credentials.sessionId, CLIENT_VERSION);
        // 拿到票据后补报一次客户端指标（启动时未登录所以跳过，这里补上）。
        void reportClientMetrics('login');
      }
      if (state.roomId !== '') {
        await joinRoom(state.roomId); // 重连：登录后重放进房
      }
      return;
    }
    case RoomCmd.CREATE: {
      const resultConst = Number(message.resultConst ?? -1);
      if (resultConst !== 0) {
        state.error = `建房失败(${resultConst}): ${String(message.resultMsg ?? '')}`;
        return;
      }
      state.roomId = String(message.roomId ?? '');
      return;
    }
    case RoomCmd.JOIN: {
      const resultConst = Number(message.resultConst ?? -1);
      if (resultConst !== 0) {
        state.error = `进房失败(${resultConst}): ${String(message.resultMsg ?? '')}`;
        return;
      }
      state.roomId = String(message.roomId ?? state.roomId);
      return;
    }
    case RoomCmd.STATE: {
      state.room = (message.room as RoomInfo | undefined) ?? null;
      state.seats = (message.seats as SeatView[] | undefined) ?? [];
      if (state.room !== null) {
        state.roomId = state.room.roomId;
      }
      const gameView = message.gameView;
      if (gameView instanceof Uint8Array && gameView.length > 0) {
        state.ddz = normalizeDdzView(
          await decodePb('com.zyd.game.gameserver.module.doudizhu.DdzView', gameView),
        );
      } else if (state.room?.phase === 'WAITING') {
        state.ddz = null;
      }
      return;
    }
    case RoomCmd.SETTLEMENT: {
      state.settlement = {
        round: Number(message.round ?? 0),
        scoreDeltas: (message.scoreDeltas as { seat: number; delta: number }[] | undefined) ?? [],
        winnerSeat: Number(message.winnerSeat ?? -1),
        summary: String(message.summary ?? ''),
      };
      return;
    }
    case RoomCmd.DISMISSED: {
      state.roomId = '';
      state.room = null;
      state.seats = [];
      state.ddz = null;
      return;
    }
    case RoomCmd.MATCH: {
      const resultConst = Number(message.resultConst ?? -1);
      if (resultConst !== 0) {
        state.error = `匹配失败(${resultConst}): ${String(message.resultMsg ?? '')}`;
        state.matching = null;
      }
      return;
    }
    case RoomCmd.MATCH_CANCEL: {
      state.matching = null;
      return;
    }
    case RoomCmd.MATCH_ACK: {
      state.matching = {
        roomType: String(message.roomType ?? ''),
        status: String(message.status ?? ''),
        position: Number(message.position ?? 0),
      };
      return;
    }
    case RoomCmd.MATCH_RESULT: {
      state.matching = null;
      state.matchResult = {
        roomId: String(message.roomId ?? ''),
        roomType: String(message.roomType ?? ''),
        linkMode: String(message.linkMode ?? ''),
        route: String(message.route ?? ''),
        userIds: ((message.userIds as number[] | undefined) ?? []).map(Number),
      };
      // 服务端凑齐一桌并建好跨服房间后推 2_103：客户端立刻发 2_1 进房（进房幂等，重连可重放）。
      if (state.matchResult.roomId !== '') {
        await joinRoom(state.matchResult.roomId);
      }
      return;
    }
    case RoomCmd.ERROR:
    case DdzCmd.ERROR: {
      state.error = String(message.resultMsg ?? '') || `错误码 ${String(message.resultConst ?? '')}`;
      return;
    }
    case DdzCmd.DEAL: {
      if (state.ddz === null) {
        return;
      }
      state.ddz.hand = sortHand((message.hand as number[] | undefined) ?? []);
      state.ddz.bottom = sortHand((message.bottom as number[] | undefined) ?? []);
      state.ddz.landlordSeat = Number(message.landlordSeat ?? -1);
      state.ddz.seat = Number(message.seat ?? 0);
      state.ddz.stage = state.ddz.landlordSeat < 0 ? 'BIDDING' : 'PLAYING';
      state.hint = [];
      return;
    }
    case DdzCmd.TURN: {
      if (state.ddz === null) {
        return;
      }
      state.ddz.turnSeat = Number(message.seat ?? 0);
      state.ddz.deadlineMs = Number(message.deadlineMs ?? 0);
      state.ddz.stage = String(message.stage ?? state.ddz.stage);
      const target = message.target as DdzTablePlay | undefined;
      if (target !== undefined) {
        state.ddz.table = target;
      }
      state.hint = [];
      return;
    }
    case DdzCmd.PLAYED: {
      if (state.ddz === null) {
        return;
      }
      const cards = (message.cards as number[] | undefined) ?? [];
      const pattern = String(message.pattern ?? '');
      const newTrick = Boolean(message.newTrick);
      const seat = Number(message.seat ?? 0);
      if (cards.length > 0) {
        state.ddz.table = { seat, cards: [...cards], pattern };
      } else if (newTrick) {
        state.ddz.table = null;
      } else if (state.ddz.table !== null) {
        // 只是过牌：桌面保持上一手，但记下谁过了（展示用 acted 已由 players 带回）。
        state.ddz.table = { ...state.ddz.table };
      }
      state.ddz.players = (message.players as DdzPlayerView[] | undefined) ?? state.ddz.players;
      return;
    }
    case DdzCmd.TRUSTEE: {
      if (state.ddz === null) {
        return;
      }
      const seat = Number(message.seat ?? -1);
      const trustee = Boolean(message.trustee);
      state.ddz.players = state.ddz.players.map((p) => (p.seat === seat ? { ...p, trustee } : p));
      return;
    }
    case DdzCmd.HINT: {
      state.hint = [...((message.cards as number[] | undefined) ?? [])];
      return;
    }
    case UserCmd.KICK_OUT:
    case UserCmd.KICK_OUT_ADDICTION: {
      state.error = `已被踢下线: ${String(message.reason ?? message.resultMsg ?? '')}`;
      state.loggedIn = false;
      return;
    }
    default:
      return;
  }
}

/**
 * 把 {@code DdzView} 的解码结果补全成 {@link DdzView}。
 *
 * protobufjs 的 {@code toObject(defaults:false)} 会省略空 repeated 字段与默认值字段，
 * 直接断言成接口类型会让页面到处写 {@code ?? []}。在这里一次补齐，页面只面对完整形状。
 */
function normalizeDdzView(raw: Record<string, unknown>): DdzView {
  const players = ((raw.players as DdzPlayerView[] | undefined) ?? []).map((p) => ({
    seat: Number(p.seat ?? 0),
    userId: Number(p.userId ?? 0),
    handCount: Number(p.handCount ?? 0),
    landlord: Boolean(p.landlord),
    acted: Boolean(p.acted),
    trustee: Boolean(p.trustee),
  }));
  const table = raw.table as DdzTablePlay | undefined;
  return {
    seat: Number(raw.seat ?? -1),
    hand: sortHand((raw.hand as number[] | undefined) ?? []),
    bottom: sortHand((raw.bottom as number[] | undefined) ?? []),
    landlordSeat: Number(raw.landlordSeat ?? -1),
    stage: String(raw.stage ?? 'WAITING'),
    turnSeat: Number(raw.turnSeat ?? -1),
    deadlineMs: Number(raw.deadlineMs ?? 0),
    players,
    table:
      table === undefined
        ? null
        : { seat: Number(table.seat ?? -1), cards: [...(table.cards ?? [])], pattern: String(table.pattern ?? '') },
    myBid: Number(raw.myBid ?? -1),
  };
}

/** 桌面牌型（本地解析，用于按钮可用性）。 */export function tablePattern(): CardPattern | null {
  const table = state.ddz?.table;
  if (table === null || table === undefined || table.cards.length === 0) {
    return null;
  }
  try {
    return parsePattern(table.cards);
  } catch {
    return null;
  }
}

/** 是不是轮到自己。 */
export function isMyTurn(): boolean {
  return state.ddz !== null && state.ddz.seat === state.ddz.turnSeat;
}

/** 自己的座位视图。 */
export function mySeatView(): SeatView | null {
  return state.seats.find((s) => s.userId === state.userId) ?? null;
}
