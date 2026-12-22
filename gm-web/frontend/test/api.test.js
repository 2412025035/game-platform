import assert from "node:assert/strict";
import { test } from "node:test";

test("login refreshes the CSRF cookie before authenticated writes", async (t) => {
  const { login, api } = await import("../src/api.js");
  const previousDocument = globalThis.document;
  const previousFetch = globalThis.fetch;
  const hadDocument = Object.hasOwn(globalThis, "document");
  const hadFetch = Object.hasOwn(globalThis, "fetch");
  let cookie = "";
  let csrfRequests = 0;
  const calls = [];

  Object.defineProperty(globalThis, "document", {
    configurable: true,
    value: { get cookie() { return cookie; } },
  });
  globalThis.fetch = async (url, options = {}) => {
    const path = String(url);
    const headers = new Headers(options.headers);
    calls.push({ path, method: options.method || "GET", csrf: headers.get("X-XSRF-TOKEN") });

    if (path === "/api/gm/csrf") {
      csrfRequests += 1;
      cookie = `XSRF-TOKEN=token-${csrfRequests}`;
      return new Response("{}", { status: 200 });
    }
    if (path === "/api/gm/login") {
      assert.equal(headers.get("X-XSRF-TOKEN"), "token-1");
      cookie = "";
      return new Response("{}", { status: 200 });
    }
    if (path === "/api/gm/item-commands/preview") {
      assert.equal(headers.get("X-XSRF-TOKEN"), "token-2");
      return new Response("{}", { status: 200 });
    }
    throw new Error(`Unexpected request: ${path}`);
  };

  t.after(() => {
    if (hadDocument) {
      Object.defineProperty(globalThis, "document", { configurable: true, value: previousDocument });
    } else {
      delete globalThis.document;
    }
    if (hadFetch) {
      globalThis.fetch = previousFetch;
    } else {
      delete globalThis.fetch;
    }
  });

  await login("operator", "password");
  await api.previewGrant({ userId: 1 });

  assert.deepEqual(calls.map(({ path, method }) => [path, method]), [
    ["/api/gm/csrf", "GET"],
    ["/api/gm/login", "POST"],
    ["/api/gm/csrf", "GET"],
    ["/api/gm/item-commands/preview", "POST"],
  ]);
});
