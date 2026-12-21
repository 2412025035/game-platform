/**
 * WebSocket 长连接：分帧、心跳、断线重连。
 *
 * <h2>为什么重连由这一层做，而不是页面做</h2>
 * 「连接又断了」应该只影响一处状态机：页面订阅 {@link ConnectionState}，
 * 重连成功后由上层重放登录与进房（都是幂等的：{@code 0_1 reconnect=true}、{@code 2_1} 幂等加入）。
 * 页面自己管定时器，迟早出现两个重连循环一起跑。
 *
 * <h2>会话没有恢复语义</h2>
 * 引擎的会话绑定在连接上，重连就是新会话：必须重新登录。
 * 房间侧的断线宽限由服务端计时，只要在宽限内用同一账号重新登录并 {@code 2_1} 进房，
 * 全量 {@code 2_100} 会把局面恢复到客户端。
 */
import {
  MessageType,
  PbWireMode,
  decodeCmdFrame,
  decodeFrame,
  decodePong,
  encodeCmdFrame,
  encodeFrame,
  encodePing,
} from './frame';

/** 连接状态。 */
export type ConnectionState = 'idle' | 'connecting' | 'open' | 'reconnecting' | 'closed';

/** 一条下行 CmdPb 消息。 */
export interface IncomingCmd {
  cmd: string;
  payload: Uint8Array;
}

/** 连接参数。 */
export interface ConnectionOptions {
  url: string;
  /** 帧内是否带序号；必须与服务端 {@code enableXtPBResponseWithSeq} 一致。 */
  wireMode?: PbWireMode;
  /** 心跳间隔（毫秒），0 = 不发心跳。 */
  heartbeatMs?: number;
  /** 重连退避的起始与上限（毫秒）。 */
  reconnectBaseMs?: number;
  reconnectMaxMs?: number;
}

export type CmdListener = (message: IncomingCmd) => void;
export type StateListener = (state: ConnectionState) => void;

export class GameConnection {
  private readonly options: Required<ConnectionOptions>;
  private socket: WebSocket | null = null;
  private state: ConnectionState = 'idle';
  private readonly cmdListeners = new Set<CmdListener>();
  private readonly stateListeners = new Set<StateListener>();
  private heartbeatTimer: ReturnType<typeof setInterval> | null = null;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private reconnectAttempt = 0;
  private wantOpen = false;

  constructor(options: ConnectionOptions) {
    this.options = {
      wireMode: PbWireMode.NO_SEQ,
      heartbeatMs: 15000,
      reconnectBaseMs: 500,
      reconnectMaxMs: 10000,
      ...options,
    };
  }

  get connectionState(): ConnectionState {
    return this.state;
  }

  /** 订阅下行 CmdPb 消息。 */
  onCmd(listener: CmdListener): () => void {
    this.cmdListeners.add(listener);
    return () => this.cmdListeners.delete(listener);
  }

  /** 订阅连接状态。 */
  onState(listener: StateListener): () => void {
    this.stateListeners.add(listener);
    return () => this.stateListeners.delete(listener);
  }

  /** 打开连接；断开后会自动重连，直到 {@link close}。 */
  open(): void {
    this.wantOpen = true;
    if (this.state === 'open' || this.state === 'connecting') {
      return;
    }
    this.connect(this.reconnectAttempt > 0);
  }

  /** 主动关闭：不再重连。 */
  close(): void {
    this.wantOpen = false;
    this.clearTimers();
    this.socket?.close();
    this.socket = null;
    this.setState('closed');
  }

  /** 发送一条 CmdPb 请求。离线时抛错（由调用方的重连流程兜底）。 */
  send(cmd: string, payload: Uint8Array): void {
    if (this.socket === null || this.state !== 'open') {
      throw new Error(`连接未就绪，无法发送 ${cmd}`);
    }
    this.socket.send(encodeFrame(MessageType.CMD_PB_NO_SEQ, encodeCmdFrame(cmd, payload, this.options.wireMode)));
  }

  // ---------------------------------------------------------------- 内部

  private connect(reconnecting: boolean): void {
    this.setState(reconnecting ? 'reconnecting' : 'connecting');
    const socket = new WebSocket(this.options.url);
    socket.binaryType = 'arraybuffer';
    this.socket = socket;
    socket.onopen = () => {
      this.reconnectAttempt = 0;
      this.setState('open');
      this.startHeartbeat();
    };
    socket.onmessage = (event) => this.onMessage(event);
    socket.onclose = () => this.onClose(socket);
    socket.onerror = () => {
      // onerror 之后一定会 onclose；统一在那里处理重连。
    };
  }

  private onMessage(event: MessageEvent): void {
    const data: unknown = event.data;
    if (!(data instanceof ArrayBuffer)) {
      return; // 服务端只发二进制帧，文本帧忽略
    }
    const bytes = new Uint8Array(data);
    let cursor = 0;
    // 一个 WebSocket 消息可能装着多帧（长度前缀分帧），全部切完。
    while (cursor < bytes.length) {
      const { frame, consumed } = decodeFrame(bytes.subarray(cursor));
      cursor += consumed;
      if (frame.type === MessageType.CMD_PB_NO_SEQ || frame.type === MessageType.CMD_PB_WITH_SEQ) {
        const mode = frame.type === MessageType.CMD_PB_WITH_SEQ ? PbWireMode.WITH_SEQ : PbWireMode.NO_SEQ;
        const { cmd, payload } = decodeCmdFrame(frame.body, mode);
        for (const listener of this.cmdListeners) {
          listener({ cmd, payload });
        }
      } else if (frame.type === MessageType.PING_PONG) {
        decodePong(frame.body); // 目前只用于调试；延迟统计放在调用方
      }
    }
  }

  private onClose(socket: WebSocket): void {
    if (this.socket !== socket) {
      return;
    }
    this.socket = null;
    this.stopHeartbeat();
    if (!this.wantOpen) {
      this.setState('closed');
      return;
    }
    this.setState('reconnecting');
    const delay = Math.min(this.options.reconnectMaxMs, this.options.reconnectBaseMs * 2 ** this.reconnectAttempt);
    this.reconnectAttempt += 1;
    this.reconnectTimer = setTimeout(() => this.connect(true), delay);
  }

  private startHeartbeat(): void {
    if (this.options.heartbeatMs <= 0) {
      return;
    }
    this.stopHeartbeat();
    this.heartbeatTimer = setInterval(() => {
      if (this.socket !== null && this.state === 'open') {
        this.socket.send(encodeFrame(MessageType.PING_PONG, encodePing(Date.now())));
      }
    }, this.options.heartbeatMs);
  }

  private stopHeartbeat(): void {
    if (this.heartbeatTimer !== null) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = null;
    }
  }

  private clearTimers(): void {
    this.stopHeartbeat();
    if (this.reconnectTimer !== null) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
  }

  private setState(state: ConnectionState): void {
    if (this.state === state) {
      return;
    }
    this.state = state;
    for (const listener of this.stateListeners) {
      listener(state);
    }
  }
}
