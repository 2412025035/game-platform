/**
 * 牌桌页面：把会话状态投影成 {@link TableModel}，接住玩家操作后再回写会话。
 *
 * <h2>选中集合为什么在这里</h2>
 * 它是纯 UI 状态（点了哪几张），不进会话；任何一次出牌/推送到达后由这里决定是否清空。
 * 手牌本身来自会话，所以「服务端说手牌变了」时选中集合里已不存在的牌会被自动忽略。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch, type Ref } from 'vue';

import { session, bid, hint, isMyTurn, leaveRoom, nextRound, pass, play, ready, tablePattern } from '../state/session';
import { TableView, type TableModel } from '../table/TableView';
import { validatePlay } from '../rules/pattern';
import { smallestBeating } from '../rules/suggest';
import { PatternName } from '../rules/cards';

/** 牌桌组件状态。 */
export function useTable(host: Readonly<Ref<HTMLElement | null>>) {
  const selected = ref<Set<number>>(new Set());
  const tableView = new TableView();
  const canPlay = ref(false);
  const errorText = ref('');

  const model = computed<TableModel>(() => {
    const ddz = session.ddz;
    return {
      mySeat: ddz?.seat ?? 0,
      hand: ddz?.hand ?? [],
      bottom: ddz?.bottom ?? [],
      players: ddz?.players ?? [],
      table: ddz?.table ?? null,
      turnSeat: ddz?.turnSeat ?? 0,
      stage: ddz?.stage ?? 'WAITING',
      landlordSeat: ddz?.landlordSeat ?? -1,
      selected: selected.value,
      hint: session.hint,
    };
  });

  /** 选中的牌按当前牌型是否可出（本地预校验，服务端仍会复核）。 */
  const selectedPattern = computed(() => {
    const cards = [...selected.value];
    if (cards.length === 0 || session.ddz === null) {
      return null;
    }
    return validatePlay(session.ddz.hand, cards, tablePattern());
  });

  const myTurn = computed(() => isMyTurn());
  const isBidding = computed(() => session.ddz?.stage === 'BIDDING');
  const canPass = computed(() => myTurn.value && !isBidding.value && tablePattern() !== null);

  function toggle(card: number): void {
    const next = new Set(selected.value);
    if (next.has(card)) {
      next.delete(card);
    } else {
      next.add(card);
    }
    selected.value = next;
    canPlay.value = selectedPattern.value !== null;
  }

  async function submitPlay(): Promise<void> {
    if (selectedPattern.value === null) {
      errorText.value = '牌型不合法或压不住';
      return;
    }
    errorText.value = '';
    await play([...selected.value]);
    selected.value = new Set();
  }

  async function submitPass(): Promise<void> {
    await pass();
    selected.value = new Set();
  }

  async function submitBid(score: number): Promise<void> {
    await bid(score);
  }

  async function submitHint(): Promise<void> {
    await hint();
    // 本地也先给一个估计，服务端回包后会用 3_3 覆盖。
    const local = smallestBeating(session.ddz?.hand ?? [], tablePattern());
    if (local !== null) {
      selected.value = new Set(local);
    }
  }

  watch(
    () => session.ddz?.hand,
    (hand) => {
      if (hand === undefined) {
        return;
      }
      const present = new Set(hand);
      selected.value = new Set([...selected.value].filter((card) => present.has(card)));
    },
  );

  watch(
    () => session.hint,
    (cards) => {
      if (cards.length > 0) {
        selected.value = new Set(cards);
      }
    },
  );

  watch(
    () => session.error,
    (text) => {
      if (text !== '') {
        errorText.value = text;
      }
    },
  );

  watch(
    model,
    (value) => tableView.render(value),
    { deep: true },
  );

  onMounted(async () => {
    if (host.value !== null) {
      tableView.onCardToggle(toggle);
      await tableView.mount(host.value);
      tableView.render(model.value);
    }
  });

  onBeforeUnmount(() => tableView.destroy());

  const selectedName = computed(() => (selectedPattern.value === null ? '' : PatternName[selectedPattern.value.type]));

  return {
    model,
    session,
    selected,
    selectedPattern,
    selectedName,
    myTurn,
    isBidding,
    canPlay,
    canPass,
    errorText,
    toggle,
    submitPlay,
    submitPass,
    submitBid,
    submitHint,
    ready,
    nextRound,
    leaveRoom,
    tablePattern,
  };
}
