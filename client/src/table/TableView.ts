/**
 * PixiJS 牌桌渲染（纯展示 + 选牌输入，不含任何权威判定）。
 *
 * <h2>布局</h2>
 * <pre>
 *   ┌──────────────────────────────┐
 *   │  [左家 17]        [右家 17]   │
 *   │           底牌               │
 *   │         出牌区               │
 *   │                              │
 *   │    ─────我的扇形手牌─────    │
 *   └──────────────────────────────┘
 * </pre>
 *
 * <h2>为什么牌桌不自己维护手牌</h2>
 * 手牌的唯一来源是 {@link TableModel}（由会话状态投影而来）。牌桌只负责
 * 「画出来 + 把点击变成选中集合」，任何一条推送到达时由上层重建模型、再 {@link TableView.render}。
 */
import { Application, Container, Graphics, Rectangle, Text, TextStyle } from 'pixi.js';

import { rankText, isRed, rankOf } from '../rules/cards';

/** 牌桌上展示所需的最小模型。 */
export interface TableModel {
  /** 自己的座位（0..2）。 */
  mySeat: number;
  /** 自己的手牌（升序）。 */
  hand: number[];
  /** 底牌（只有地主看得到）。 */
  bottom: number[];
  /** 每个座位的公开信息，按 seat 索引。 */
  players: { seat: number; handCount: number; landlord: boolean; trustee: boolean }[];
  /** 桌面最后一手。 */
  table: { seat: number; cards: number[]; pattern: string } | null;
  /** 当前轮到谁。 */
  turnSeat: number;
  /** 当前阶段：BIDDING / PLAYING / SETTLED。 */
  stage: string;
  /** 地主座位（-1 = 未定）。 */
  landlordSeat: number;
  /** 已被选中的牌。 */
  selected: ReadonlySet<number>;
  /** 提示牌（可高亮）。 */
  hint: readonly number[];
}

const CARD_W = 64;
const CARD_H = 92;
const HAND_STEP = 52;
const TABLE_STEP = 30;

const COLOR_BG = 0x123524;
const COLOR_TABLE = 0x1d4a33;
const COLOR_CARD = 0xfdfdf6;
const COLOR_CARD_EDGE = 0x9a9a8a;
const COLOR_SELECTED = 0xffd54a;
const COLOR_HINT = 0x5fd4ff;
const COLOR_BACK = 0x24486e;

/**
 * 一张牌的绘制。
 *
 * @param faceDown 背面（其他玩家的手牌）
 */
function drawCard(card: number | null, selected: boolean, hinted: boolean): Container {
  const node = new Container();
  const bg = new Graphics();
  if (card === null) {
    bg.roundRect(0, 0, CARD_W, CARD_H, 6).fill(COLOR_BACK).stroke({ width: 2, color: 0x0e1c2e });
    node.addChild(bg);
    const mark = new Text({
      text: '🂠',
      style: new TextStyle({ fontSize: 26, fill: 0x8fa9c6 }),
    });
    mark.anchor.set(0.5);
    mark.position.set(CARD_W / 2, CARD_H / 2);
    node.addChild(mark);
    return node;
  }
  bg.roundRect(0, 0, CARD_W, CARD_H, 6).fill(COLOR_CARD);
  if (selected) {
    bg.stroke({ width: 4, color: COLOR_SELECTED });
  } else if (hinted) {
    bg.stroke({ width: 4, color: COLOR_HINT });
  } else {
    bg.stroke({ width: 1.5, color: COLOR_CARD_EDGE });
  }
  node.addChild(bg);

  const red = isRed(card);
  const big = rankText(card);
  const isJoker = card >= 52;
  const label = new Text({
    text: big,
    style: new TextStyle({
      fontFamily: 'system-ui, sans-serif',
      fontSize: isJoker ? 22 : big.length > 1 ? 24 : 28,
      fontWeight: 'bold',
      fill: red ? 0xcf2b2b : 0x1d1d1d,
    }),
  });
  label.anchor.set(0.5, 0);
  label.position.set(CARD_W / 2, 8);
  node.addChild(label);

  if (!isJoker) {
    const small = new Text({
      text: rankText(card),
      style: new TextStyle({
        fontFamily: 'system-ui, sans-serif',
        fontSize: 18,
        fill: red ? 0xcf2b2b : 0x1d1d1d,
      }),
    });
    small.anchor.set(0.5, 1);
    small.position.set(CARD_W / 2, CARD_H - 8);
    small.scale.set(-1, -1); // 倒置，像真实扑克牌的角标
    node.addChild(small);
  }
  return node;
}

/** 牌桌视图：一个 Pixi 应用 + 一次 render 重建整个场景。 */
export class TableView {
  private readonly app = new Application();
  private readonly root = new Container();
  private model: TableModel | null = null;
  private onToggle: ((card: number) => void) | null = null;
  private initialized = false;

  /** 挂到宿主元素上并完成初始化。 */
  async mount(host: HTMLElement): Promise<void> {
    if (!this.initialized) {
      await this.app.init({
        background: COLOR_BG,
        resizeTo: host,
        antialias: true,
        resolution: window.devicePixelRatio,
        autoDensity: true,
      });
      host.appendChild(this.app.canvas);
      this.app.stage.addChild(this.root);
      this.initialized = true;
    }
    if (this.model !== null) {
      this.render(this.model);
    }
  }

  /** 卸载（组件销毁时调用）。 */
  destroy(): void {
    if (this.initialized) {
      this.app.destroy(true, { children: true });
      this.initialized = false;
    }
  }

  /** 选牌回调：点一张牌时触发（由上层维护选中集合）。 */
  onCardToggle(callback: (card: number) => void): void {
    this.onToggle = callback;
  }

  /** 用新模型重建场景。 */
  render(model: TableModel): void {
    this.model = model;
    if (!this.initialized) {
      return;
    }
    this.root.removeChildren().forEach((child) => child.destroy({ children: true }));

    const width = this.app.screen.width;
    const height = this.app.screen.height;
    const table = new Graphics();
    table.roundRect(width * 0.08, height * 0.16, width * 0.84, height * 0.56, 48).fill(COLOR_TABLE);
    this.root.addChild(table);

    this.drawOpponent(width, 90, model, this.leftSeat(model));
    this.drawOpponent(width, height - 90, model, this.rightSeat(model));
    this.drawBottom(width, height * 0.2, model);
    this.drawTablePlay(width, height * 0.46, model);
    this.drawHand(width, height, model);
    this.drawSeatBadges(width, height, model);
    this.drawTurnIndicator(width, height, model);
  }

  // ---------------------------------------------------------------- 分区

  private leftSeat(model: TableModel): number {
    return (model.mySeat + 1) % 3;
  }

  private rightSeat(model: TableModel): number {
    return (model.mySeat + 2) % 3;
  }

  private drawOpponent(width: number, y: number, model: TableModel, seat: number): void {
    const player = model.players.find((p) => p.seat === seat);
    const count = player?.handCount ?? 0;
    // 背面牌最多叠 17 张，宽度受限。
    const shown = Math.min(count, 10);
    for (let i = 0; i < shown; i++) {
      const card = drawCard(null, false, false);
      card.scale.set(0.62);
      card.position.set(width - 120 - i * 22, y - CARD_H * 0.31);
      this.root.addChild(card);
    }
    const label = new Text({
      text: `${seat === this.leftSeat(model) ? '上家' : '下家'} · ${count} 张${player?.landlord ? ' · 地主' : ''}${player?.trustee ? ' · 托管' : ''}`,
      style: new TextStyle({ fontSize: 16, fill: 0xe8f4ea }),
    });
    label.anchor.set(1, 0.5);
    label.position.set(width - 120 - shown * 22 - 12, y);
    this.root.addChild(label);
  }

  private drawBottom(width: number, y: number, model: TableModel): void {
    const visible = model.bottom.length > 0;
    for (let i = 0; i < 3; i++) {
      const card = drawCard(visible ? (model.bottom[i] ?? null) : null, false, false);
      card.scale.set(0.6);
      card.position.set(width / 2 - 3 * 40 + i * 40 + 12, y);
      this.root.addChild(card);
    }
    const label = new Text({
      text: visible ? '底牌' : '底牌（地主可见）',
      style: new TextStyle({ fontSize: 14, fill: 0xcfe8d6 }),
    });
    label.anchor.set(0.5, 1);
    label.position.set(width / 2, y - 6);
    this.root.addChild(label);
  }

  private drawTablePlay(width: number, y: number, model: TableModel): void {
    if (model.table === null) {
      return;
    }
    const cards = model.table.cards;
    const total = (cards.length - 1) * TABLE_STEP + CARD_W;
    cards.forEach((card, i) => {
      const node = drawCard(card, false, false);
      node.scale.set(0.8);
      node.position.set(width / 2 - total / 2 + i * TABLE_STEP, y);
      this.root.addChild(node);
    });
    const who = new Text({
      text: `座位 ${model.table.seat} · ${model.table.pattern || '过牌'}`,
      style: new TextStyle({ fontSize: 15, fill: 0xcfe8d6 }),
    });
    who.anchor.set(0.5, 1);
    who.position.set(width / 2, y - 6);
    this.root.addChild(who);
  }

  private drawHand(width: number, height: number, model: TableModel): void {
    const hand = model.hand;
    const step = hand.length > 12 ? Math.min(HAND_STEP, (width * 0.8 - CARD_W) / (hand.length - 1)) : HAND_STEP;
    const total = (hand.length - 1) * step + CARD_W;
    const startX = width / 2 - total / 2;
    const baseY = height - CARD_H - 28;
    hand.forEach((card, i) => {
      const selected = model.selected.has(card);
      const hinted = model.hint.includes(card);
      const node = drawCard(card, selected, hinted);
      node.position.set(startX + i * step, baseY - (selected ? 24 : 0));
      node.eventMode = 'static';
      node.cursor = 'pointer';
      node.hitArea = new Rectangle(0, 0, CARD_W, CARD_H);
      node.on('pointertap', () => this.onToggle?.(card));
      this.root.addChild(node);
    });
  }

  private drawSeatBadges(width: number, height: number, model: TableModel): void {
    for (const player of model.players) {
      if (player.seat === model.mySeat) {
        continue;
      }
      const isLeft = player.seat === this.leftSeat(model);
      const text = new Text({
        text: `${player.landlord ? '地主' : '农民'} · 剩 ${player.handCount}`,
        style: new TextStyle({ fontSize: 14, fill: 0xffe9a8 }),
      });
      text.anchor.set(1, 1);
      text.position.set(width - 24, (isLeft ? 150 : height - 30) + 8);
      this.root.addChild(text);
    }
  }

  private drawTurnIndicator(width: number, height: number, model: TableModel): void {
    const text = new Text({
      text:
        model.stage === 'BIDDING'
          ? `叫分中 · 轮到座位 ${model.turnSeat}`
          : model.stage === 'SETTLED'
            ? '本局结束'
            : `出牌中 · 轮到座位 ${model.turnSeat}`,
      style: new TextStyle({ fontSize: 18, fill: model.turnSeat === model.mySeat ? 0xffd54a : 0xe8f4ea }),
    });
    text.anchor.set(0.5, 0);
    text.position.set(width / 2, height * 0.74);
    this.root.addChild(text);

    if (model.landlordSeat >= 0) {
      const badge = new Text({
        text: `地主：座位 ${model.landlordSeat}`,
        style: new TextStyle({ fontSize: 14, fill: 0xcfe8d6 }),
      });
      badge.anchor.set(0.5, 0);
      badge.position.set(width / 2, height * 0.74 + 26);
      this.root.addChild(badge);
    }
  }
}

/** 手牌里某个点数的张数（给「按点数选牌」等交互用）。 */
export function countByRank(hand: readonly number[], rank: number): number {
  return hand.filter((card) => rankOf(card) === rank).length;
}
