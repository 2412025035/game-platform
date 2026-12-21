/**
 * protobuf 消息编解码：直接用仓库根 {@code proto/} 目录下的 .proto 原文（单一出处），
 * 由 protobufjs 在浏览器里动态解析，不另外维护一份生成代码。
 *
 * 协议改动时这里不需要同步任何东西：只要 .proto 改了，客户端下次构建就跟着变。
 */
import protobuf from 'protobufjs';

import doudizhuProto from '@proto/com/zyd/game/gameserver/module/doudizhu/doudizhu.proto?raw';
import roomProto from '@proto/com/zyd/game/gameserver/module/room/room.proto?raw';
import userProto from '@proto/com/zyd/game/gameserver/user/user_messages.proto?raw';

/** 懒加载的根：三个协议面一次解析，按全限定名查类型。 */
let rootPromise: Promise<protobuf.Root> | null = null;

function root(): Promise<protobuf.Root> {
  if (rootPromise === null) {
    rootPromise = (async () => {
      const parsed = protobuf.parse(roomProto, { keepCase: true }).root;
      protobuf.parse(doudizhuProto, parsed, { keepCase: true });
      protobuf.parse(userProto, parsed, { keepCase: true });
      return parsed;
    })();
  }
  return rootPromise;
}

/** 按全限定名取消息类型（如 {@code com.zyd.game.gameserver.module.room.RoomStateNotify}）。 */
export async function messageType(fullName: string): Promise<protobuf.Type> {
  const type = (await root()).lookupType(fullName);
  if (!(type instanceof protobuf.Type)) {
    throw new Error(`不是消息类型: ${fullName}`);
  }
  return type;
}

/** 解码一条 protobuf 载荷。 */
export async function decodePb(fullName: string, payload: Uint8Array): Promise<Record<string, unknown>> {
  const type = await messageType(fullName);
  const message = type.decode(payload);
  return type.toObject(message, {
    longs: Number,
    enums: String,
    bytes: Uint8Array,
    defaults: false,
    arrays: true,
    objects: true,
  }) as Record<string, unknown>;
}

/** 编码一条 protobuf 请求。 */
export async function encodePb(fullName: string, value: Record<string, unknown>): Promise<Uint8Array> {
  const type = await messageType(fullName);
  const err = type.verify(value);
  if (err !== null) {
    throw new Error(`消息字段不合法 ${fullName}: ${err}`);
  }
  return type.encode(type.create(value)).finish();
}
