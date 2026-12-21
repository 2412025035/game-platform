/**
 * 可压牌的启发式建议（与服务端 {@code com.zyd.game.doudizhu.PlayValidator} 同构）。
 *
 * 服务端已经提供 {@code 3_3 HintReq}，这里的本地版本用于两种场景：
 * <ul>
 *   <li>断线/等回包时先把「手里有没有能压的牌」估出来，决定「过牌」按钮是否可点；</li>
 *   <li>用与服务端同一批向量做单测，保证两端对「最小可压牌」的理解一致。</li>
 * </ul>
 * 它是启发式而不是全枚举（与服务端一致）：给出的每一手都一定合法，但不保证覆盖全部可出牌。
 */
import { BIG_JOKER_RANK, MAX_SEQUENCE_RANK, SMALL_JOKER_RANK, rankOf, type CardPattern } from './cards';
import { beats, isBomb, parsePattern } from './pattern';

/** 按点数分组：点数 → 该点数的牌（升序）。 */
function groupByRank(hand: readonly number[]): Map<number, number[]> {
  const byRank = new Map<number, number[]>();
  for (const id of [...hand].sort((a, b) => a - b)) {
    const rank = rankOf(id);
    const list = byRank.get(rank);
    if (list === undefined) {
      byRank.set(rank, [id]);
    } else {
      list.push(id);
    }
  }
  return byRank;
}

/** 候选去重：同类型同点数同张数只留一手。 */
function add(found: CardPattern[], cards: readonly number[]): void {
  if (cards.length === 0) {
    return;
  }
  let parsed: CardPattern | null;
  try {
    parsed = parsePattern(cards);
  } catch {
    return; // 候选里有重复牌（构造错误），跳过即可
  }
  if (parsed === null) {
    return;
  }
  const exists = found.some(
    (o) => o.type === parsed.type && o.rank === parsed.rank && o.cards.length === parsed.cards.length,
  );
  if (!exists) {
    found.push(parsed);
  }
}

/** 连续 {@code len} 组、每组至少 {@code perRank} 张的牌，每个起点一手。 */
function runs(byRank: Map<number, number[]>, perRank: number, len: number): number[][] {
  const out: number[][] = [];
  const ranks = [...byRank.keys()].sort((a, b) => a - b);
  for (let start = 0; start + len <= ranks.length; start++) {
    const cards: number[] = [];
    let ok = true;
    for (let i = start; i < start + len; i++) {
      const rank = ranks[i]!;
      const group = byRank.get(rank)!;
      if (rank !== ranks[start]! + (i - start) || rank > MAX_SEQUENCE_RANK || group.length < perRank) {
        ok = false;
        break;
      }
      cards.push(...group.slice(0, perRank));
    }
    if (ok) {
      out.push(cards);
    }
  }
  return out;
}

/**
 * 从手牌里挑最小的 {@code groups} 组、每组 {@code size} 张、且不属于 {@code excludeRank} 的牌。
 *
 * @param excludeRank 排除的点数；{@code -1} 表示不排除
 */
function smallestGroups(
  byRank: Map<number, number[]>,
  excludeRank: number,
  size: number,
  groups: number,
): number[] {
  const exact: number[][] = [];
  const larger: number[][] = [];
  for (const [rank, cards] of [...byRank.entries()].sort((a, b) => a[0] - b[0])) {
    if (rank === excludeRank || cards.length < size) {
      continue;
    }
    const group = cards.slice(0, size);
    if (cards.length === size) {
      exact.push(group);
    } else {
      larger.push(group);
    }
  }
  const out: number[] = [];
  for (const pool of [exact, larger]) {
    for (const group of pool) {
      if (out.length / size >= groups) {
        break;
      }
      out.push(...group);
    }
  }
  return out.length === size * groups ? out : [];
}

/**
 * 给出若干手合法出牌，从小到大排列（炸弹 / 王炸排最后）。
 *
 * @param previous 上一手；{@code null} 表示自由出牌
 * @param limit 最多返回几手（{@code <= 0} 视为 1）
 */
export function suggest(hand: readonly number[], previous: CardPattern | null, limit: number): number[][] {
  const max = Math.max(1, limit);
  const byRank = groupByRank(hand);
  const found: CardPattern[] = [];
  // 单 / 对 / 三 / 炸
  for (const cards of byRank.values()) {
    for (let size = 1; size <= Math.min(4, cards.length); size++) {
      add(found, cards.slice(0, size));
    }
  }
  // 王炸
  const small = byRank.get(SMALL_JOKER_RANK);
  const big = byRank.get(BIG_JOKER_RANK);
  if (small !== undefined && big !== undefined) {
    add(found, [small[0]!, big[0]!]);
  }
  // 顺子 / 连对
  for (let len = 12; len >= 5; len--) {
    runs(byRank, 1, len).forEach((run) => add(found, run));
  }
  for (let len = 10; len >= 3; len--) {
    runs(byRank, 2, len).forEach((run) => add(found, run));
  }
  // 三带一 / 三带二 / 四带二
  for (const [rank, cards] of byRank) {
    if (cards.length >= 3) {
      add(found, [...cards.slice(0, 3), ...smallestGroups(byRank, rank, 1, 1)]);
      add(found, [...cards.slice(0, 3), ...smallestGroups(byRank, rank, 2, 1)]);
    }
    if (cards.length === 4) {
      add(found, [...cards, ...smallestGroups(byRank, rank, 1, 2)]);
    }
  }
  // 飞机（连续三张，不带 / 带单 / 带对）
  const tripleRanks = [...byRank.entries()]
    .filter(([rank, cards]) => cards.length >= 3 && rank <= MAX_SEQUENCE_RANK)
    .map(([rank]) => rank)
    .sort((a, b) => a - b);
  for (let start = 0; start < tripleRanks.length; start++) {
    const core: number[] = [];
    for (let i = start; i < tripleRanks.length; i++) {
      const rank = tripleRanks[i]!;
      if (rank !== tripleRanks[start]! + (i - start)) {
        break;
      }
      core.push(...byRank.get(rank)!.slice(0, 3));
      const k = i - start + 1;
      if (k >= 2) {
        add(found, core);
        add(found, [...core, ...smallestGroups(byRank, -1, 1, k)]);
        add(found, [...core, ...smallestGroups(byRank, -1, 2, k)]);
      }
    }
  }

  return found
    .filter((p) => previous === null || beats(p, previous))
    .sort((a, b) => {
      const bomb = Number(isBomb(a)) - Number(isBomb(b));
      if (bomb !== 0) {
        return bomb;
      }
      if (a.rank !== b.rank) {
        return a.rank - b.rank;
      }
      return a.cards.length - b.cards.length;
    })
    .slice(0, max)
    .map((p) => p.cards);
}

/** 最小的一手合法出牌；没有可出的牌时返回 {@code null}（此时只能「过」）。 */
export function smallestBeating(hand: readonly number[], previous: CardPattern | null): number[] | null {
  const candidates = suggest(hand, previous, 1);
  return candidates.length === 0 ? null : candidates[0]!;
}
