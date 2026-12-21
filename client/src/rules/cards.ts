/**
 * 规则包的公共类型与牌的换算（与服务端 {@code doudizhu} 模块的 {@code Card} 同构）。
 *
 * 客户端规则只做两件事：本地预校验（按钮置灰 / 牌型提示）与展示分组。
 * <b>权威判定永远在服务端</b>：这里判合法的出牌，服务端仍然会再校验一次。
 */

/** 牌型种类。顺序即强弱，与服务端 {@code PatternType} 一一对应（名字也相同，用于展示）。 */
export enum PatternType {
  SINGLE = 'SINGLE',
  PAIR = 'PAIR',
  TRIPLE = 'TRIPLE',
  TRIPLE_SINGLE = 'TRIPLE_SINGLE',
  TRIPLE_PAIR = 'TRIPLE_PAIR',
  STRAIGHT = 'STRAIGHT',
  STRAIGHT_PAIR = 'STRAIGHT_PAIR',
  PLANE = 'PLANE',
  PLANE_SINGLE = 'PLANE_SINGLE',
  PLANE_PAIR = 'PLANE_PAIR',
  FOUR_SINGLE = 'FOUR_SINGLE',
  FOUR_PAIR = 'FOUR_PAIR',
  BOMB = 'BOMB',
  ROCKET = 'ROCKET',
}

/** 牌型的中文名（展示用；服务端只回枚举名，客户端负责翻译）。 */
export const PatternName: Record<PatternType, string> = {
  [PatternType.SINGLE]: '单张',
  [PatternType.PAIR]: '对子',
  [PatternType.TRIPLE]: '三张',
  [PatternType.TRIPLE_SINGLE]: '三带一',
  [PatternType.TRIPLE_PAIR]: '三带二',
  [PatternType.STRAIGHT]: '顺子',
  [PatternType.STRAIGHT_PAIR]: '连对',
  [PatternType.PLANE]: '飞机',
  [PatternType.PLANE_SINGLE]: '飞机带单',
  [PatternType.PLANE_PAIR]: '飞机带对',
  [PatternType.FOUR_SINGLE]: '四带二',
  [PatternType.FOUR_PAIR]: '四带二对',
  [PatternType.BOMB]: '炸弹',
  [PatternType.ROCKET]: '王炸',
};

/** 一次出牌的牌型：种类 + 主点数 + 牌。 */
export interface CardPattern {
  type: PatternType;
  /** 主点数：单张/对子等取该点数；顺子/连对/飞机取最高的那组；王炸取大王。 */
  rank: number;
  cards: number[];
}

/** 可以进顺子 / 连对 / 飞机的最大点数（A）；2 与大小王不能进。 */
export const MAX_SEQUENCE_RANK = 14;

/** 最小点数（3）。 */
export const MIN_RANK = 3;
/** 最大普通点数（2）。 */
export const MAX_RANK = 15;
/** 小王点数。 */
export const SMALL_JOKER_RANK = 16;
/** 大王点数。 */
export const BIG_JOKER_RANK = 17;

/** 点数：编号 0..51 → 3..15；52 → 16（小王）；53 → 17（大王）。 */
export function rankOf(cardId: number): number {
  return cardId >= 52 ? cardId - 36 : (cardId % 13) + 3;
}

/** 花色：0..3；王返回 -1。 */
export function suitOf(cardId: number): number {
  return cardId >= 52 ? -1 : Math.floor(cardId / 13);
}

/** 是不是王。 */
export function isJoker(cardId: number): boolean {
  return cardId >= 52;
}

const SUITS = ['♠', '♥', '♣', '♦'];
const RANKS = ['3', '4', '5', '6', '7', '8', '9', '10', 'J', 'Q', 'K', 'A', '2'];

/** 展示名：{@code "♠A"} / {@code "小王"} / {@code "大王"}。 */
export function cardName(cardId: number): string {
  if (cardId === 52) {
    return '小王';
  }
  if (cardId === 53) {
    return '大王';
  }
  return `${SUITS[suitOf(cardId)]}${RANKS[rankOf(cardId) - 3]}`;
}

/** 展示用的点数文本（红桃/方块按红色渲染）。 */
export function rankText(cardId: number): string {
  if (cardId === 52) {
    return '小王';
  }
  if (cardId === 53) {
    return '大王';
  }
  return RANKS[rankOf(cardId) - 3]!;
}

/** 红牌（♥ / ♦；大王按红、小王按黑）。 */
export function isRed(cardId: number): boolean {
  if (cardId === 53) {
    return true;
  }
  if (cardId === 52) {
    return false;
  }
  const suit = suitOf(cardId);
  return suit === 1 || suit === 3;
}

/** 手牌升序排序（与服务端下发顺序一致，按牌编号）。 */
export function sortHand(cards: readonly number[]): number[] {
  return [...cards].sort((a, b) => a - b);
}

/** 手牌里是否有这些牌（按张数，不按引用）。 */
export function holds(hand: readonly number[], played: readonly number[]): boolean {
  const available = new Map<number, number>();
  for (const id of hand) {
    available.set(id, (available.get(id) ?? 0) + 1);
  }
  for (const id of played) {
    const left = available.get(id) ?? 0;
    if (left === 0) {
      return false;
    }
    available.set(id, left - 1);
  }
  return true;
}
