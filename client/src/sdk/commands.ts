/**
 * 命令码与消息全限定名（与 {@code proto/} 下 {@code mapping/*.xml} 一致）。
 *
 * 只列出客户端真正用到的：登录、通用房间（2_*）、斗地主（3_*）。
 * 映射 xml 是服务端与客户端的共同出处；这里写错的表现是「发了没人回」，
 * 所以常量集中在文件里、按协议面分组。
 */

/** 通用房间协议（2_*）。 */
export const RoomCmd = {
  CREATE: '2_0',
  JOIN: '2_1',
  LEAVE: '2_2',
  READY: '2_3',
  NEXT_ROUND: '2_4',
  MATCH: '2_5',
  MATCH_CANCEL: '2_6',
  STATE: '2_100',
  SETTLEMENT: '2_101',
  DISMISSED: '2_102',
  MATCH_RESULT: '2_103',
  MATCH_ACK: '2_104',
  ERROR: '2_200',
} as const;

/** 斗地主协议（3_*）。 */
export const DdzCmd = {
  BID: '3_0',
  PLAY: '3_1',
  PASS: '3_2',
  HINT: '3_3',
  DEAL: '3_100',
  TURN: '3_101',
  PLAYED: '3_102',
  TRUSTEE: '3_103',
  ERROR: '3_200',
} as const;

/** 登录协议（0_*）。 */
export const UserCmd = {
  LOGIN: '0_1',
  ID_CARD_AUTH: '0_2',
  KICK_OUT: '0_A',
  KICK_OUT_ADDICTION: '0_B',
} as const;

const ROOM_PKG = 'com.zyd.game.gameserver.module.room';
const DDZ_PKG = 'com.zyd.game.gameserver.module.doudizhu';
const USER_PKG = 'com.zyd.game.gameserver.user';

/** 上行请求的全限定名：cmd → package.Message。 */
export const RequestType: Record<string, string> = {
  [RoomCmd.CREATE]: `${ROOM_PKG}.CreateRoomReq`,
  [RoomCmd.JOIN]: `${ROOM_PKG}.JoinRoomReq`,
  [RoomCmd.LEAVE]: `${ROOM_PKG}.LeaveRoomReq`,
  [RoomCmd.READY]: `${ROOM_PKG}.ReadyReq`,
  [RoomCmd.NEXT_ROUND]: `${ROOM_PKG}.NextRoundReq`,
  [RoomCmd.MATCH]: `${ROOM_PKG}.MatchReq`,
  [RoomCmd.MATCH_CANCEL]: `${ROOM_PKG}.MatchCancelReq`,
  [DdzCmd.BID]: `${DDZ_PKG}.BidReq`,
  [DdzCmd.PLAY]: `${DDZ_PKG}.PlayReq`,
  [DdzCmd.PASS]: `${DDZ_PKG}.PassReq`,
  [DdzCmd.HINT]: `${DDZ_PKG}.HintReq`,
  [UserCmd.LOGIN]: `${USER_PKG}.LoginRequest`,
  [UserCmd.ID_CARD_AUTH]: `${USER_PKG}.idCardAuthReq`,
};

/** 下行消息的全限定名：cmd → package.Message。 */
export const ResponseType: Record<string, string> = {
  [RoomCmd.CREATE]: `${ROOM_PKG}.CreateRoomResp`,
  [RoomCmd.JOIN]: `${ROOM_PKG}.JoinRoomResp`,
  [RoomCmd.LEAVE]: `${ROOM_PKG}.LeaveRoomResp`,
  [RoomCmd.READY]: `${ROOM_PKG}.ReadyResp`,
  [RoomCmd.NEXT_ROUND]: `${ROOM_PKG}.NextRoundResp`,
  [RoomCmd.MATCH]: `${ROOM_PKG}.MatchResp`,
  [RoomCmd.MATCH_CANCEL]: `${ROOM_PKG}.MatchCancelResp`,
  [RoomCmd.STATE]: `${ROOM_PKG}.RoomStateNotify`,
  [RoomCmd.SETTLEMENT]: `${ROOM_PKG}.SettlementNotify`,
  [RoomCmd.DISMISSED]: `${ROOM_PKG}.RoomDismissedNotify`,
  [RoomCmd.MATCH_RESULT]: `${ROOM_PKG}.MatchResultNotify`,
  [RoomCmd.MATCH_ACK]: `${ROOM_PKG}.MatchAckNotify`,
  [RoomCmd.ERROR]: `${ROOM_PKG}.RoomErrorNotify`,
  [DdzCmd.BID]: `${DDZ_PKG}.BidResp`,
  [DdzCmd.PLAY]: `${DDZ_PKG}.PlayResp`,
  [DdzCmd.PASS]: `${DDZ_PKG}.PassResp`,
  [DdzCmd.HINT]: `${DDZ_PKG}.HintResp`,
  [DdzCmd.DEAL]: `${DDZ_PKG}.DealNotify`,
  [DdzCmd.TURN]: `${DDZ_PKG}.TurnNotify`,
  [DdzCmd.PLAYED]: `${DDZ_PKG}.PlayedNotify`,
  [DdzCmd.TRUSTEE]: `${DDZ_PKG}.TrusteeNotify`,
  [DdzCmd.ERROR]: `${DDZ_PKG}.DdzErrorNotify`,
  [UserCmd.LOGIN]: `${USER_PKG}.LoginResponse`,
  [UserCmd.ID_CARD_AUTH]: `${USER_PKG}.idCardAuthResp`,
  [UserCmd.KICK_OUT]: `${USER_PKG}.KickOutNotify`,
  [UserCmd.KICK_OUT_ADDICTION]: `${USER_PKG}.KickOut4AddictionNotify`,
};
