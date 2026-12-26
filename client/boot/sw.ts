/**
 * Service Worker 接线（构建产物固定名 {@code /h5/sw.js}，注册类型为 module）。
 *
 * <p>纯逻辑在 {@code src/hotupdate/swCore.ts}；这里只负责：
 * install → skipWaiting；activate → clients.claim；message → 接收生效状态；
 * fetch → 交给 {@link createSwHandler}（按 build 桶服务 / 导航回引导页）。
 */
import {
  SW_MESSAGE_SET_ACTIVE,
  createSwHandler,
  loadSwState,
  normalizeSwState,
  saveSwState,
  type SwState,
} from '../src/hotupdate/swCore';

interface ExtendableEventLike {
  waitUntil(promise: Promise<unknown>): void;
}

interface FetchEventLike extends ExtendableEventLike {
  request: Request;
  respondWith(response: Promise<Response>): void;
}

interface MessageEventLike extends ExtendableEventLike {
  data: unknown;
}

interface SwGlobal {
  location: { href: string };
  caches: CacheStorage;
  addEventListener(type: string, listener: (event: never) => void): void;
  skipWaiting(): Promise<void>;
  clients: { claim(): Promise<void> };
}

const sw = self as unknown as SwGlobal;
const scopePath = new URL('./', sw.location.href).pathname;

let cachedState: Promise<SwState> | null = null;

function state(): Promise<SwState> {
  if (cachedState === null) {
    cachedState = loadSwState(sw.caches);
  }
  return cachedState;
}

const handler = createSwHandler({
  caches: sw.caches,
  fetchImpl: (input, init) => fetch(input, init),
  getState: state,
  scopePath,
});

sw.addEventListener('install', () => {
  void sw.skipWaiting();
});

sw.addEventListener('activate', (event: ExtendableEventLike) => {
  event.waitUntil(sw.clients.claim());
});

sw.addEventListener('message', (event: MessageEventLike) => {
  const data = event.data;
  if (data === null || typeof data !== 'object') {
    return;
  }
  const message = data as { type?: unknown; state?: unknown };
  if (message.type !== SW_MESSAGE_SET_ACTIVE) {
    return;
  }
  const next = normalizeSwState(message.state);
  cachedState = Promise.resolve(next);
  event.waitUntil(saveSwState(sw.caches, next));
});

sw.addEventListener('fetch', (event: FetchEventLike) => {
  const request = event.request;
  if (request.method !== 'GET') {
    return;
  }
  const url = new URL(request.url);
  if (url.origin !== new URL(sw.location.href).origin) {
    return;
  }
  event.respondWith(handler(request));
});
