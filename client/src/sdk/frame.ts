/**
 * 引擎帧编解码（与 {@code engine-api} 的 {@code MessageTypes} / {@code AbstractCmdPbRequest} 对齐）。
 *
 * <h2>外层帧</h2>
 * {@code [4 字节长度(大端)][1 字节类型][消息体]}，长度 = 类型 + 消息体的字节数，
 * <b>不含</b>这 4 字节本身。TCP / WebSocket 都是同一套分帧（WebSocket 的每条二进制
 * 消息仍带这层长度前缀，见引擎的 {@code WebSocketUpgradeRoundTripTest}）。
 *
 * <h2>CmdPb 消息体</h2>
 * <pre>
 *   WITH_SEQ    : [4字节序号][cmd: 1字节长度前缀 + UTF-8][载荷]
 *   WITHOUT_SEQ : [cmd: 1字节长度前缀 + UTF-8][载荷]
 * </pre>
 * 载荷是 protobuf 二进制。服务端默认 {@code enableXtPBResponseWithSeq: false}，
 * 所以默认用 {@link PbWireMode.NO_SEQ}；两种都能解析，发送端只按配置选一种。
 */
export const MessageType = {
  ADMIN: 1,
  CMD_PB_NO_SEQ: 2,
  PING_PONG: 3,
  CMD_PB_WITH_SEQ: 4,
} as const;

export type MessageTypeValue = (typeof MessageType)[keyof typeof MessageType];

/** 一帧拆开后的样子：类型 + 消息体。 */
export interface Frame {
  type: number;
  body: Uint8Array;
}

/** CmdPb 帧体拆开后的样子。 */
export interface CmdFrame {
  seq: number;
  cmd: string;
  payload: Uint8Array;
}

export const MAX_CMD_BYTES = 0xff;

/** 把一帧编码成可以写进 WebSocket 的字节（含 4 字节长度前缀）。 */
export function encodeFrame(type: number, body: Uint8Array): Uint8Array {
  const out = new Uint8Array(4 + 1 + body.length);
  new DataView(out.buffer).setUint32(0, 1 + body.length, false);
  out[4] = type;
  out.set(body, 5);
  return out;
}

/**
 * 从字节流里切出一帧。
 *
 * @param bytes 至少包含完整一帧
 * @returns 帧与它占用的字节数
 */
export function decodeFrame(bytes: Uint8Array): { frame: Frame; consumed: number } {
  if (bytes.length < 5) {
    throw new Error(`帧不完整：至少需要 5 字节，实际 ${bytes.length}`);
  }
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const length = view.getUint32(0, false);
  if (length < 1) {
    throw new Error(`帧长度非法：${length}`);
  }
  const total = 4 + length;
  if (bytes.length < total) {
    throw new Error(`帧不完整：声明 ${total} 字节，实际 ${bytes.length}`);
  }
  return {
    frame: { type: bytes[4]!, body: bytes.subarray(5, total) },
    consumed: total,
  };
}

/** CmdPb 帧体的序号策略。 */
export enum PbWireMode {
  /** 帧内不带序号（服务端默认）。 */
  NO_SEQ = 2,
  /** 帧内带 4 字节序号。 */
  WITH_SEQ = 4,
}

const encoder = new TextEncoder();
const decoder = new TextDecoder();

/** 把 CmdPb 帧体编码出来。 */
export function encodeCmdFrame(cmd: string, payload: Uint8Array, mode: PbWireMode = PbWireMode.NO_SEQ): Uint8Array {
  const cmdBytes = encoder.encode(cmd);
  if (cmdBytes.length > MAX_CMD_BYTES) {
    throw new Error(`cmd 过长（${cmdBytes.length} 字节）: ${cmd}`);
  }
  const seqBytes = mode === PbWireMode.WITH_SEQ ? 4 : 0;
  const out = new Uint8Array(seqBytes + 1 + cmdBytes.length + payload.length);
  const view = new DataView(out.buffer);
  let offset = 0;
  if (mode === PbWireMode.WITH_SEQ) {
    view.setUint32(0, 0, false); // 与 Java 端一致：上行序号暂时恒为 0
    offset = 4;
  }
  out[offset] = cmdBytes.length;
  out.set(cmdBytes, offset + 1);
  out.set(payload, offset + 1 + cmdBytes.length);
  return out;
}

/** 把 CmdPb 帧体拆开。 */
export function decodeCmdFrame(body: Uint8Array, mode: PbWireMode): CmdFrame {
  const view = new DataView(body.buffer, body.byteOffset, body.byteLength);
  let offset = 0;
  let seq = 0;
  if (mode === PbWireMode.WITH_SEQ) {
    if (body.length < 4) {
      throw new Error('CmdPb 帧体不足 4 字节，读不出序号');
    }
    seq = view.getUint32(0, false);
    offset = 4;
  }
  if (body.length <= offset) {
    throw new Error('CmdPb 帧体没有 cmd');
  }
  const cmdLen = body[offset]!;
  offset += 1;
  if (body.length < offset + cmdLen) {
    throw new Error(`CmdPb 帧体 cmd 不完整：声明 ${cmdLen} 字节`);
  }
  const cmd = decoder.decode(body.subarray(offset, offset + cmdLen));
  return { seq, cmd, payload: body.subarray(offset + cmdLen) };
}

/** 心跳帧：8 字节大端 double 的 clientTimestamp（服务端原样回显并附 serverTimestamp）。 */
export function encodePing(clientTimestamp: number): Uint8Array {
  const out = new Uint8Array(8);
  new DataView(out.buffer).setFloat64(0, clientTimestamp, false);
  return out;
}

/** 心跳回包：clientTimestamp + serverTimestamp（各 8 字节），服务端可能只回空体。 */
export function decodePong(body: Uint8Array): { clientTimestamp: number; serverTimestamp: number } | null {
  if (body.length < 16) {
    return null;
  }
  const view = new DataView(body.buffer, body.byteOffset, body.byteLength);
  return { clientTimestamp: view.getFloat64(0, false), serverTimestamp: view.getFloat64(8, false) };
}
