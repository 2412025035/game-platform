/**
 * 规则包与服务端同构的回归用例。
 *
 * 向量来自服务端 {@code doudizhu} 模块的同名用例（CardPatternTest / PlayValidatorTest），
 * 两端对同一手牌必须得出同一结论：否则客户端会在本地拦下服务端认为合法的牌。
 * 牌编号约定与服务端一致：{@code id = suit*13 + (rank-3)}，所以某点数的第一张是 {@code rank-3}。
 */
import { describe, expect, it } from 'vitest';

import { PatternType, cardName, holds, rankOf, sortHand, suitOf } from '../src/rules/cards';
import { beats, parsePattern, validatePlay } from '../src/rules/pattern';
import { smallestBeating, suggest } from '../src/rules/suggest';

/** 某点数的第 n 张（不同花色即不同的 n）。 */
function card(rank: number, n = 0): number {
  return rank - 3 + n * 13;
}

function parse(...ids: number[]) {
  const pattern = parsePattern(ids);
  expect(pattern, `应识别为合法牌型: ${ids.join(',')}`).not.toBeNull();
  return pattern!;
}

function assertInvalid(...ids: number[]) {
  expect(parsePattern(ids), `不应识别为合法牌型: ${ids.join(',')}`).toBeNull();
}

describe('牌编号换算', () => {
  it('点数与花色与 Java 端一致', () => {
    expect(rankOf(0)).toBe(3);
    expect(rankOf(12)).toBe(15); // 2
    expect(rankOf(13)).toBe(3); // 第二花色
    expect(rankOf(52)).toBe(16); // 小王
    expect(rankOf(53)).toBe(17); // 大王
    expect(suitOf(0)).toBe(0);
    expect(suitOf(13)).toBe(1);
    expect(suitOf(52)).toBe(-1);
    expect(cardName(card(14))).toBe('♠A');
    expect(cardName(53)).toBe('大王');
  });

  it('持有检查按张数而不是引用', () => {
    expect(holds([card(3, 0), card(3, 1)], [card(3, 0), card(3, 1)])).toBe(true);
    expect(holds([card(3, 0), card(3, 1)], [card(3, 0), card(3, 2)])).toBe(false);
  });

  it('手牌排序升序', () => {
    expect(sortHand([5, 1, 3])).toEqual([1, 3, 5]);
  });
});

describe('牌型识别', () => {
  it('单张 / 对子 / 三张', () => {
    expect(parse(card(5)).type).toBe(PatternType.SINGLE);
    expect(parse(card(5, 0), card(5, 1)).type).toBe(PatternType.PAIR);
    expect(parse(card(5, 0), card(5, 1), card(5, 2)).type).toBe(PatternType.TRIPLE);
  });

  it('三带一 / 三带二', () => {
    expect(parse(card(5, 0), card(5, 1), card(5, 2), card(9)).type).toBe(PatternType.TRIPLE_SINGLE);
    expect(parse(card(5, 0), card(5, 1), card(5, 2), card(9, 0), card(9, 1)).type).toBe(PatternType.TRIPLE_PAIR);
    assertInvalid(card(5, 0), card(5, 1), card(5, 2), card(9), card(7));
  });

  it('顺子边界：长度 / 2 与王', () => {
    expect(parse(card(3), card(4), card(5), card(6), card(7)).type).toBe(PatternType.STRAIGHT);
    assertInvalid(card(3), card(4), card(5), card(6));
    expect(parse(card(10), card(11), card(12), card(13), card(14)).type).toBe(PatternType.STRAIGHT);
    assertInvalid(card(11), card(12), card(13), card(14), card(15));
    assertInvalid(card(11), card(12), card(13), card(14), 52);
    assertInvalid(card(3), card(4), card(5), card(6), card(8));
  });

  it('连对边界', () => {
    expect(parse(card(3, 0), card(3, 1), card(4, 0), card(4, 1), card(5, 0), card(5, 1)).type).toBe(
      PatternType.STRAIGHT_PAIR,
    );
    assertInvalid(card(3, 0), card(3, 1), card(4, 0), card(4, 1));
    assertInvalid(card(13, 0), card(13, 1), card(14, 0), card(14, 1), card(15, 0), card(15, 1));
  });

  it('飞机（不带 / 带单 / 带对）', () => {
    expect(parse(card(3, 0), card(3, 1), card(3, 2), card(4, 0), card(4, 1), card(4, 2)).type).toBe(
      PatternType.PLANE,
    );
    expect(
      parse(card(3, 0), card(3, 1), card(3, 2), card(4, 0), card(4, 1), card(4, 2), card(9), card(10)).type,
    ).toBe(PatternType.PLANE_SINGLE);
    expect(
      parse(
        card(3, 0), card(3, 1), card(3, 2), card(4, 0), card(4, 1), card(4, 2),
        card(9, 0), card(9, 1), card(10, 0), card(10, 1),
      ).type,
    ).toBe(PatternType.PLANE_PAIR);
    assertInvalid(card(3, 0), card(3, 1), card(3, 2), card(5, 0), card(5, 1), card(5, 2));
  });

  it('四带二 / 炸弹 / 王炸', () => {
    expect(parse(card(5, 0), card(5, 1), card(5, 2), card(5, 3), card(9), card(10)).type).toBe(
      PatternType.FOUR_SINGLE,
    );
    expect(
      parse(card(5, 0), card(5, 1), card(5, 2), card(5, 3), card(9, 0), card(9, 1), card(10, 0), card(10, 1)).type,
    ).toBe(PatternType.FOUR_PAIR);
    assertInvalid(card(5, 0), card(5, 1), card(5, 2), card(5, 3), card(9, 0), card(9, 1), card(9, 2), card(10));
    expect(parse(card(5, 0), card(5, 1), card(5, 2), card(5, 3)).type).toBe(PatternType.BOMB);
    expect(parse(52, 53).type).toBe(PatternType.ROCKET);
    assertInvalid(52, card(5));
  });

  it('同一张牌出现两次必须抛', () => {
    expect(() => parsePattern([card(5), card(5)])).toThrow();
  });
});

describe('压牌比较', () => {
  it('同类型同张数比主点数', () => {
    const low = parse(card(5));
    expect(beats(parse(card(9)), low)).toBe(true);
    expect(beats(low, parse(card(9)))).toBe(false);
    expect(beats(parse(card(5, 1)), low)).toBe(false);
  });

  it('不同类型或张数压不住', () => {
    expect(beats(parse(card(5, 0), card(5, 1)), parse(card(5)))).toBe(false);
    expect(beats(parse(card(9, 0), card(9, 1), card(9, 2), card(3)), parse(card(5, 0), card(5, 1), card(5, 2)))).toBe(
      false,
    );
  });

  it('炸弹压普通牌，只有更大的炸弹能压炸弹', () => {
    const straight = parse(card(3), card(4), card(5), card(6), card(7));
    const smallBomb = parse(card(5, 0), card(5, 1), card(5, 2), card(5, 3));
    const bigBomb = parse(card(9, 0), card(9, 1), card(9, 2), card(9, 3));
    const rocket = parse(52, 53);
    expect(beats(smallBomb, straight)).toBe(true);
    expect(beats(straight, smallBomb)).toBe(false);
    expect(beats(bigBomb, smallBomb)).toBe(true);
    expect(beats(smallBomb, bigBomb)).toBe(false);
    expect(beats(rocket, bigBomb)).toBe(true);
    expect(beats(bigBomb, rocket)).toBe(false);
    expect(beats(rocket, rocket)).toBe(false);
  });

  it('自由出牌接受任何合法牌型', () => {
    expect(beats(parse(card(3)), null)).toBe(true);
  });

  it('顺子比较最高点数', () => {
    const low = parse(card(3), card(4), card(5), card(6), card(7));
    const high = parse(card(4), card(5), card(6), card(7), card(8));
    expect(low.rank).toBe(7);
    expect(beats(high, low)).toBe(true);
  });
});

describe('出牌校验', () => {
  const hand = [
    card(3, 0), card(3, 1),
    card(5, 0), card(5, 1), card(5, 2),
    card(9),
    card(12, 0), card(12, 1),
    52, 53,
  ];

  it('必须持有每一张牌', () => {
    expect(validatePlay(hand, [card(3, 0)], null)).not.toBeNull();
    expect(validatePlay(hand, [card(3, 0), card(3, 1), card(3, 2)], null)).toBeNull();
  });

  it('必须压得住上一手', () => {
    const previous = parse(card(12));
    expect(validatePlay(hand, [card(9)], previous)).toBeNull();
    expect(validatePlay(hand, [52], previous)).not.toBeNull();
    expect(validatePlay(hand, [52], parse(card(15)))).not.toBeNull();
    expect(validatePlay(hand, [52], parse(53))).toBeNull();
  });

  it('非法牌型被拒', () => {
    expect(validatePlay(hand, [card(3), card(5)], null)).toBeNull();
  });
});

describe('可压牌建议', () => {
  const hand = [
    card(3, 0), card(3, 1),
    card(5, 0), card(5, 1), card(5, 2),
    card(9),
    card(12, 0), card(12, 1),
    52, 53,
  ];

  it('优先最小的普通牌', () => {
    const move = smallestBeating(hand, parse(card(3, 0), card(3, 1)));
    expect(move).not.toBeNull();
    const pattern = parsePattern(move!)!;
    expect(pattern.type).toBe(PatternType.PAIR);
    expect(pattern.rank).toBe(5);
  });

  it('普通牌压不住时退到炸弹 / 王炸', () => {
    const move = smallestBeating(hand, parse(card(14, 0), card(14, 1)));
    expect(move).not.toBeNull();
    expect(['BOMB', 'ROCKET']).toContain(parsePattern(move!)!.type);
  });

  it('所有建议都合法且递增', () => {
    const previous = parse(card(3));
    const moves = suggest(hand, previous, 5);
    expect(moves.length).toBeGreaterThan(0);
    expect(moves.length).toBeLessThanOrEqual(5);
    let previousRank = 0;
    for (const move of moves) {
      const pattern = validatePlay(hand, move, previous);
      expect(pattern, `建议必须合法: ${move.join(',')}`).not.toBeNull();
      expect(pattern!.rank).toBeGreaterThanOrEqual(previousRank);
      previousRank = pattern!.rank;
    }
  });

  it('压不住时没有建议', () => {
    expect(smallestBeating([card(3)], parse(card(14)))).toBeNull();
  });

  it('自由出牌建议最小的单张', () => {
    const move = smallestBeating(hand, null);
    expect(move).not.toBeNull();
    expect(move!.length).toBe(1);
    expect(rankOf(move![0]!)).toBe(3);
  });
});
