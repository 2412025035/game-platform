/**
 * 牌型识别与压牌比较（与服务端 {@code com.zyd.game.doudizhu.CardPattern} 同构）。
 *
 * 两端同构的意义：客户端能在点「出牌」之前就告诉玩家「牌型不合法 / 压不住」，
 * 而不是发出去等 {@code 3_200}。但两边判定必须一致，否则合法牌会被客户端拦住 ——
 * 所以这里逐条照抄服务端的判定顺序，并用同一批向量测试。
 */
import {
  BIG_JOKER_RANK,
  MAX_SEQUENCE_RANK,
  PatternType,
  SMALL_JOKER_RANK,
  rankOf,
  type CardPattern,
} from './cards';

/** 按点数分组：点数 → 张数。 */
function countByRank(cards: readonly number[]): Map<number, number> {
  const counts = new Map<number, number>();
  for (const id of cards) {
    const rank = rankOf(id);
    counts.set(rank, (counts.get(rank) ?? 0) + 1);
  }
  return counts;
}

/** 升序的点数列表。 */
function sortedRanks(counts: Map<number, number>): number[] {
  return [...counts.keys()].sort((a, b) => a - b);
}

function consecutive(sorted: readonly number[]): boolean {
  for (let i = 1; i < sorted.length; i++) {
    if (sorted[i] !== sorted[i - 1]! + 1) {
      return false;
    }
  }
  return true;
}

function allCounts(counts: Map<number, number>, expected: number): boolean {
  for (const c of counts.values()) {
    if (c !== expected) {
      return false;
    }
  }
  return true;
}

function maxRank(counts: Map<number, number>): number {
  let max = 0;
  for (const rank of counts.keys()) {
    max = Math.max(max, rank);
  }
  return max;
}

function ranksWithCount(counts: Map<number, number>, count: number): number[] {
  const ranks: number[] = [];
  for (const [rank, c] of counts) {
    if (c === count) {
      ranks.push(rank);
    }
  }
  return ranks;
}

/**
 * 识别牌型。
 *
 * @param ids 打出的牌（0..53，允许乱序，不允许重复）
 * @returns 牌型；不是合法牌型时返回 {@code null}
 * @throws Error 编号越界、重复或为空（调用方通常已保证，这里只做防御）
 */
export function parsePattern(ids: readonly number[]): CardPattern | null {
  if (ids.length === 0) {
    throw new Error('出牌不能为空');
  }
  const cards = [...ids].sort((a, b) => a - b);
  for (let i = 0; i < cards.length; i++) {
    const id = cards[i]!;
    if (id < 0 || id > 53) {
      throw new Error(`牌编号越界: ${id}`);
    }
    if (i > 0 && cards[i - 1] === id) {
      throw new Error(`同一张牌出现两次: ${id}`);
    }
  }
  const n = cards.length;
  const counts = countByRank(cards);

  // 王炸：唯一的两张王。
  if (n === 2 && counts.size === 2 && counts.has(SMALL_JOKER_RANK) && counts.has(BIG_JOKER_RANK)) {
    return { type: PatternType.ROCKET, rank: BIG_JOKER_RANK, cards };
  }
  // 炸弹：四张同点。
  if (n === 4 && counts.size === 1) {
    return { type: PatternType.BOMB, rank: rankOf(cards[0]!), cards };
  }
  // 顺子：≥5 张连续单张，2 与王不能进。
  if (n >= 5 && allCounts(counts, 1) && consecutive(sortedRanks(counts)) && maxRank(counts) <= MAX_SEQUENCE_RANK) {
    return { type: PatternType.STRAIGHT, rank: maxRank(counts), cards };
  }
  // 连对：≥3 对连续。
  if (
    n >= 6 &&
    n % 2 === 0 &&
    allCounts(counts, 2) &&
    counts.size >= 3 &&
    consecutive(sortedRanks(counts)) &&
    maxRank(counts) <= MAX_SEQUENCE_RANK
  ) {
    return { type: PatternType.STRAIGHT_PAIR, rank: maxRank(counts), cards };
  }
  // 飞机系列：只看「恰好三张」的点数，且必须连续。
  const tripleRanks = ranksWithCount(counts, 3);
  if (
    tripleRanks.length >= 2 &&
    consecutive(tripleRanks) &&
    tripleRanks[tripleRanks.length - 1]! <= MAX_SEQUENCE_RANK
  ) {
    const k = tripleRanks.length;
    const main = tripleRanks[k - 1]!;
    if (n === 3 * k) {
      return { type: PatternType.PLANE, rank: main, cards };
    }
    if (n === 4 * k) {
      return { type: PatternType.PLANE_SINGLE, rank: main, cards };
    }
    if (n === 5 * k) {
      return { type: PatternType.PLANE_PAIR, rank: main, cards };
    }
  }
  // 四带二：一个炸弹 + 两张单 / 两对。
  const quadRanks = ranksWithCount(counts, 4);
  if (quadRanks.length === 1) {
    const main = quadRanks[0]!;
    if (n === 6) {
      return { type: PatternType.FOUR_SINGLE, rank: main, cards };
    }
    if (n === 8) {
      const rest = new Map(counts);
      rest.delete(main);
      const twoPairs = rest.size === 2 && allCounts(rest, 2);
      if (twoPairs) {
        return { type: PatternType.FOUR_PAIR, rank: main, cards };
      }
    }
  }
  // 三带系列。
  if (n === 4 && tripleRanks.length === 1) {
    return { type: PatternType.TRIPLE_SINGLE, rank: tripleRanks[0]!, cards };
  }
  if (n === 5 && tripleRanks.length === 1 && counts.size === 2) {
    const triple = tripleRanks[0]!;
    const pairRank = sortedRanks(counts).find((r) => r !== triple);
    if (pairRank !== undefined && counts.get(pairRank) === 2) {
      return { type: PatternType.TRIPLE_PAIR, rank: triple, cards };
    }
  }
  // 简单牌型。
  switch (n) {
    case 1:
      return { type: PatternType.SINGLE, rank: rankOf(cards[0]!), cards };
    case 2:
      if (counts.size === 1) {
        return { type: PatternType.PAIR, rank: rankOf(cards[0]!), cards };
      }
      break;
    case 3:
      if (counts.size === 1) {
        return { type: PatternType.TRIPLE, rank: rankOf(cards[0]!), cards };
      }
      break;
    default:
      break;
  }
  return null;
}

/** 是不是炸弹类（炸弹 / 王炸）。 */
export function isBomb(pattern: CardPattern): boolean {
  return pattern.type === PatternType.BOMB || pattern.type === PatternType.ROCKET;
}

/**
 * 本牌型能否压住 {@code previous}。
 *
 * @param previous 上一手；{@code null} 表示自由出牌
 */
export function beats(pattern: CardPattern, previous: CardPattern | null): boolean {
  if (previous === null) {
    return true;
  }
  if (pattern.type === PatternType.ROCKET) {
    return previous.type !== PatternType.ROCKET;
  }
  if (previous.type === PatternType.ROCKET) {
    return false;
  }
  if (pattern.type === PatternType.BOMB && previous.type !== PatternType.BOMB) {
    return true;
  }
  if (previous.type === PatternType.BOMB && pattern.type !== PatternType.BOMB) {
    return false;
  }
  return (
    pattern.type === previous.type &&
    pattern.cards.length === previous.cards.length &&
    pattern.rank > previous.rank
  );
}

/**
 * 校验一次出牌：牌型合法、确实持有、且压得住。
 *
 * @param hand 出牌者手牌
 * @param played 打出的牌
 * @param previous 上一手；{@code null} 表示自由出牌
 * @returns 牌型；不合法时返回 {@code null}
 */
export function validatePlay(
  hand: readonly number[],
  played: readonly number[],
  previous: CardPattern | null,
): CardPattern | null {
  let parsed: CardPattern | null;
  try {
    parsed = parsePattern(played);
  } catch {
    return null;
  }
  if (parsed === null) {
    return null;
  }
  // 持有检查与服务端同构（这里只比较张数，不比较引用）。
  const available = new Map<number, number>();
  for (const id of hand) {
    available.set(id, (available.get(id) ?? 0) + 1);
  }
  for (const id of played) {
    const left = available.get(id) ?? 0;
    if (left === 0) {
      return null;
    }
    available.set(id, left - 1);
  }
  return beats(parsed, previous) ? parsed : null;
}
