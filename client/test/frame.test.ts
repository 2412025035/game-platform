/**
 * 帧编解码：与引擎 {@code AbstractCmdPbRequest} / {@code AbstractCmdPbResponse} 的线格式对齐。
 *
 * 这些断言就是「客户端能和服务端互通」的最小证据：长度前缀的算法、
 * cmd 的 1 字节前缀、带 / 不带序号两种帧体。
 */
import { describe, expect, it } from 'vitest';

import {
  MessageType,
  PbWireMode,
  decodeCmdFrame,
  decodeFrame,
  decodePong,
  encodeCmdFrame,
  encodeFrame,
  encodePing,
} from '../src/sdk/frame';

describe('外层帧', () => {
  it('4 字节大端长度 + 类型 + 消息体，长度不含头 4 字节', () => {
    const frame = encodeFrame(MessageType.CMD_PB_NO_SEQ, new Uint8Array([0xaa, 0xbb]));
    expect(Array.from(frame)).toEqual([0, 0, 0, 3, 2, 0xaa, 0xbb]);
    const { frame: decoded, consumed } = decodeFrame(frame);
    expect(consumed).toBe(7);
    expect(decoded.type).toBe(MessageType.CMD_PB_NO_SEQ);
    expect(Array.from(decoded.body)).toEqual([0xaa, 0xbb]);
  });

  it('一个缓冲里的多帧按 consumed 依次切开', () => {
    const a = encodeFrame(MessageType.PING_PONG, new Uint8Array([1]));
    const b = encodeFrame(MessageType.PING_PONG, new Uint8Array([2, 3]));
    const joined = new Uint8Array([...a, ...b]);
    const first = decodeFrame(joined);
    const second = decodeFrame(joined.subarray(first.consumed));
    expect(Array.from(first.frame.body)).toEqual([1]);
    expect(Array.from(second.frame.body)).toEqual([2, 3]);
  });

  it('不完整帧报错而不是静默截断', () => {
    expect(() => decodeFrame(new Uint8Array([0, 0, 0, 9, 2]))).toThrow(/不完整/);
    expect(() => decodeFrame(new Uint8Array([0, 0]))).toThrow(/不完整/);
  });
});

describe('CmdPb 帧体', () => {
  const payload = new Uint8Array([0x08, 0x01]);

  it('无序号：[cmd 长度][cmd][载荷]', () => {
    const body = encodeCmdFrame('2_1', payload);
    expect(body[0]).toBe(3);
    expect(new TextDecoder().decode(body.subarray(1, 4))).toBe('2_1');
    const decoded = decodeCmdFrame(body, PbWireMode.NO_SEQ);
    expect(decoded.cmd).toBe('2_1');
    expect(decoded.seq).toBe(0);
    expect(Array.from(decoded.payload)).toEqual([0x08, 0x01]);
  });

  it('带序号：[4 字节序号][cmd 长度][cmd][载荷]，上行序号恒 0', () => {
    const body = encodeCmdFrame('3_1', payload, PbWireMode.WITH_SEQ);
    expect(Array.from(body.subarray(0, 4))).toEqual([0, 0, 0, 0]);
    expect(body[4]).toBe(3);
    const decoded = decodeCmdFrame(body, PbWireMode.WITH_SEQ);
    expect(decoded.cmd).toBe('3_1');
    expect(Array.from(decoded.payload)).toEqual([0x08, 0x01]);
  });

  it('cmd 超长在发送前就失败', () => {
    expect(() => encodeCmdFrame('x'.repeat(256), payload)).toThrow(/cmd 过长/);
  });
});

describe('心跳', () => {
  it('8 字节大端 double 往返', () => {
    const ping = encodePing(1234.5);
    const view = new DataView(ping.buffer);
    expect(view.getFloat64(0, false)).toBe(1234.5);
  });

  it('回包解析 clientTimestamp 与 serverTimestamp', () => {
    const body = new Uint8Array(16);
    const view = new DataView(body.buffer);
    view.setFloat64(0, 100, false);
    view.setFloat64(8, 200, false);
    expect(decodePong(body)).toEqual({ clientTimestamp: 100, serverTimestamp: 200 });
    expect(decodePong(new Uint8Array(0))).toBeNull();
  });
});
