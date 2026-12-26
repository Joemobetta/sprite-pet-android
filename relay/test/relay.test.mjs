// Unit tests for the Sprite Pet relay Worker.
// Run: node --test relay/test/   (or: cd relay && npm test)
import test from "node:test";
import assert from "node:assert/strict";
import worker, { SpritePetRoom, validateCommand } from "../src/index.js";

const AGENT_KEY = "test-agent-key";
const DEVICE_KEY = "test-device-key";

/** In-memory stand-in for Durable Object storage (get/put/delete/list). */
class FakeStorage {
  constructor() {
    this.map = new Map();
  }
  async get(key) {
    if (Array.isArray(key)) return key.map((k) => this.map.get(k));
    const v = this.map.get(key);
    return v === undefined ? undefined : structuredClone(v);
  }
  async put(keyOrObj, value) {
    if (typeof keyOrObj === "string") {
      // Durable Object storage deletes a key when the value is null.
      if (value === null) this.map.delete(keyOrObj);
      else this.map.set(keyOrObj, structuredClone(value));
      return;
    }
    for (const [k, v] of Object.entries(keyOrObj)) {
      if (v === null) this.map.delete(k);
      else this.map.set(k, structuredClone(v));
    }
  }
  async delete(keyOrKeys) {
    if (Array.isArray(keyOrKeys)) {
      let n = 0;
      for (const k of keyOrKeys) if (this.map.delete(k)) n++;
      return n;
    }
    return this.map.delete(keyOrKeys);
  }
  async list(opts = {}) {
    const prefix = opts.prefix || "";
    const out = new Map();
    for (const k of [...this.map.keys()].sort()) {
      if (k.startsWith(prefix)) out.set(k, structuredClone(this.map.get(k)));
    }
    return out;
  }
}

function makeEnv(overrides = {}) {
  const storage = new FakeStorage();
  const env = {
    AGENT_KEY,
    DEVICE_KEY,
    PAGE_HTML: "<!doctype html><title>Sprite Pet relay</title><h1>Sprite Pet relay</h1><p>page-marker</p>",
    RELAY: {
      idFromName: (name) => name,
      get: () => ({ fetch: (input, init) => relay.fetch(input instanceof Request ? input : new Request(input, init)) }),
    },
    ...overrides,
  };
  const relay = new SpritePetRoom({ storage }, env);
  return { env, relay, storage };
}

function call(env, method, path, { key, body, headers = {} } = {}) {
  const h = { ...headers };
  if (key) h["authorization"] = `Bearer ${key}`;
  let payload;
  if (body !== undefined) {
    h["content-type"] = "application/json";
    payload = typeof body === "string" ? body : JSON.stringify(body);
  }
  return worker.fetch(new Request("https://relay.test" + path, { method, headers: h, body: payload }), env);
}

async function callJson(env, method, path, opts) {
  const res = await call(env, method, path, opts);
  const json = await res.json();
  return { status: res.status, json };
}

async function enqueue(env, action, args, deviceId = "android-1") {
  const r = await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { deviceId, action, args } });
  assert.equal(r.status, 200, JSON.stringify(r.json));
  return r.json.id;
}

test("health and setup page need no key", async () => {
  const { env } = makeEnv();
  const health = await callJson(env, "GET", "/health");
  assert.equal(health.status, 200);
  assert.equal(health.json.ok, true);
  assert.equal(health.json.service, "sprite-pet-relay");

  const page = await call(env, "GET", "/");
  assert.equal(page.status, 200);
  assert.match(page.headers.get("content-type"), /text\/html/);
  const html = await page.text();
  assert.match(html, /Sprite Pet relay/);
  assert.match(html, /page-marker/);
  assert.ok(!html.includes(AGENT_KEY) && !html.includes(DEVICE_KEY), "page must not contain keys");
});

test("auth: agent and phone routes reject missing, wrong, or swapped keys", async () => {
  const { env } = makeEnv();
  const agentBody = { deviceId: "android-1", action: "ping" };

  assert.equal((await callJson(env, "POST", "/agent/command", { body: agentBody })).status, 401);
  assert.equal((await callJson(env, "POST", "/agent/command", { key: "wrong", body: agentBody })).status, 401);
  assert.equal((await callJson(env, "POST", "/agent/command", { key: DEVICE_KEY, body: agentBody })).status, 401);
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1")).status, 401);
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: DEVICE_KEY })).status, 401);
  assert.equal((await callJson(env, "GET", "/agent/commands")).status, 401);

  assert.equal((await callJson(env, "GET", "/phone/poll?deviceId=android-1")).status, 401);
  assert.equal((await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: "wrong" })).status, 401);
  assert.equal((await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: AGENT_KEY })).status, 401);
  assert.equal((await callJson(env, "POST", "/phone/result", { body: { deviceId: "android-1", id: "x" } })).status, 401);
  assert.equal((await callJson(env, "POST", "/phone/state", { body: {} })).status, 401);

  const ok = await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: agentBody });
  assert.equal(ok.status, 200);
});

test("auth: missing secrets on the worker give a clear 500", async () => {
  const { env } = makeEnv({ AGENT_KEY: "" });
  const r = await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { deviceId: "android-1", action: "ping" } });
  assert.equal(r.status, 500);
  assert.match(r.json.error, /AGENT_KEY/);
});

test("validation of actions and args", async () => {
  const { env } = makeEnv();
  const send = (action, args) =>
    callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { deviceId: "android-1", action, args } });

  assert.equal((await send("say", { text: "hi" })).status, 200);
  assert.equal((await send("say", { text: "hi", seconds: 2.5 })).status, 200);
  assert.equal((await send("say", {})).status, 400);
  assert.equal((await send("say", { text: "   " })).status, 400);
  assert.equal((await send("say", { text: "x".repeat(201) })).status, 400);
  assert.equal((await send("say", { text: "hi", seconds: -1 })).status, 400);

  assert.equal((await send("anim", { name: "walk" })).status, 200);
  assert.equal((await send("anim", {})).status, 400);

  assert.equal((await send("move", { x: 10, y: 20 })).status, 200);
  assert.equal((await send("move", { dx: -5 })).status, 200);
  assert.equal((await send("move", {})).status, 400);
  assert.equal((await send("move", { x: 1, dx: 2 })).status, 400);
  assert.equal((await send("move", { x: "10" })).status, 400);

  assert.equal((await send("size", { dp: 80 })).status, 200);
  assert.equal((await send("size", { dp: 0 })).status, 400);
  assert.equal((await send("size", {})).status, 400);

  assert.equal((await send("pack", { baseUrl: "https://example.com/packs/hero/" })).status, 200);
  assert.equal((await send("pack", { jsonUrl: "http://example.com/sprite.json" })).status, 200);
  assert.equal((await send("pack", { jsonUrl: "http://example.com/sprite.json", sheetUrl: "http://example.com/sheet.png" })).status, 200);
  assert.equal((await send("pack", {})).status, 400);
  assert.equal((await send("pack", { baseUrl: "ftp://example.com/x" })).status, 400);
  assert.equal((await send("pack", { baseUrl: "https://example.com/", jsonUrl: "https://example.com/sprite.json" })).status, 400);

  for (const action of ["ping", "state", "show", "hide"]) {
    assert.equal((await send(action)).status, 200, action);
  }

  const bad = await send("dance", {});
  assert.equal(bad.status, 400);
  assert.match(bad.json.error, /unknown action/);

  assert.equal((await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { action: "ping" } })).status, 400);
  assert.equal((await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { deviceId: "bad id!", action: "ping" } })).status, 400);
  assert.equal((await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: "{not json" })).status, 400);
  assert.equal((await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: "[]" })).status, 400);
});

test("validateCommand is pure and trims values", () => {
  assert.deepEqual(validateCommand("SAY", { text: "  hello  ", seconds: 2 }), { action: "say", args: { text: "hello", seconds: 2 } });
  assert.deepEqual(validateCommand("show", null), { action: "show", args: {} });
  assert.ok(validateCommand("move", { x: 1, dx: 2 }).error);
});

test("queue -> poll -> result flow", async () => {
  const { env } = makeEnv();
  const id = await enqueue(env, "say", { text: "hi from bogey", seconds: 4 });

  // command shows as queued
  let cmds = await callJson(env, "GET", "/agent/commands?deviceId=android-1", { key: AGENT_KEY });
  assert.equal(cmds.json.commands[0].id, id);
  assert.equal(cmds.json.commands[0].status, "queued");

  // phone polls and takes it
  let poll = await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });
  assert.equal(poll.status, 200);
  assert.equal(poll.json.commands.length, 1);
  assert.equal(poll.json.commands[0].id, id);
  assert.equal(poll.json.commands[0].action, "say");
  assert.deepEqual(poll.json.commands[0].args, { text: "hi from bogey", seconds: 4 });
  assert.equal(poll.json.pending, 0);
  assert.equal(poll.json.pollAfterMs, 2000);

  // queue is now empty and status is taken
  poll = await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });
  assert.equal(poll.json.commands.length, 0);
  cmds = await callJson(env, "GET", "/agent/commands?id=" + encodeURIComponent(id), { key: AGENT_KEY });
  assert.equal(cmds.json.command.status, "taken");
  assert.ok(cmds.json.command.takenAt > 0);

  // another device's poll does not see it
  const other = await callJson(env, "GET", "/phone/poll?deviceId=android-2", { key: DEVICE_KEY });
  assert.equal(other.json.commands.length, 0);

  // phone posts the result
  const res = await callJson(env, "POST", "/phone/result", {
    key: DEVICE_KEY,
    body: { deviceId: "android-1", id, ok: true, result: { ok: true, text: "hi from bogey", seconds: 4 } },
  });
  assert.equal(res.status, 200);
  assert.equal(res.json.status, "done");

  cmds = await callJson(env, "GET", "/agent/commands?deviceId=android-1", { key: AGENT_KEY });
  assert.equal(cmds.json.commands[0].status, "done");
  assert.deepEqual(cmds.json.commands[0].result, { ok: true, text: "hi from bogey", seconds: 4 });
  assert.ok(cmds.json.commands[0].doneAt > 0);

  // duplicate result is accepted without changing anything
  const dup = await callJson(env, "POST", "/phone/result", { key: DEVICE_KEY, body: { deviceId: "android-1", id, ok: false, error: "late" } });
  assert.equal(dup.status, 200);
  assert.equal(dup.json.duplicate, true);
  assert.equal(dup.json.status, "done");

  // unknown id / wrong device
  assert.equal((await callJson(env, "POST", "/phone/result", { key: DEVICE_KEY, body: { deviceId: "android-1", id: "nope", ok: true } })).status, 404);
  assert.equal((await callJson(env, "POST", "/phone/result", { key: DEVICE_KEY, body: { deviceId: "android-2", id, ok: true } })).status, 403);
  assert.equal((await callJson(env, "POST", "/phone/result", { key: DEVICE_KEY, body: { deviceId: "android-1", ok: true } })).status, 400);
});

test("failed command stores error status", async () => {
  const { env } = makeEnv();
  const id = await enqueue(env, "anim", { name: "dance" });
  await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });
  const res = await callJson(env, "POST", "/phone/result", {
    key: DEVICE_KEY,
    body: { deviceId: "android-1", id, ok: false, error: "unknown animation 'dance'" },
  });
  assert.equal(res.json.status, "error");
  const cmds = await callJson(env, "GET", "/agent/commands?id=" + encodeURIComponent(id), { key: AGENT_KEY });
  assert.equal(cmds.json.command.status, "error");
  assert.equal(cmds.json.command.error, "unknown animation 'dance'");
});

test("commands keep FIFO order, poll takes at most 20, and pending is reported", async () => {
  const { env } = makeEnv();
  const ids = [];
  for (let i = 0; i < 22; i++) ids.push(await enqueue(env, "say", { text: "msg " + i }));

  const first = await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });
  assert.equal(first.json.commands.length, 20);
  assert.equal(first.json.pending, 2);
  assert.deepEqual(first.json.commands.map((c) => c.id), ids.slice(0, 20));
  assert.deepEqual(first.json.commands.map((c) => c.args.text), Array.from({ length: 20 }, (_, i) => "msg " + i));

  const second = await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });
  assert.equal(second.json.commands.length, 2);
  assert.deepEqual(second.json.commands.map((c) => c.id), ids.slice(20));
  assert.equal(second.json.pending, 0);
});

test("queue is capped at 50 commands per device", async () => {
  const { env } = makeEnv();
  for (let i = 0; i < 50; i++) await enqueue(env, "ping");
  const full = await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { deviceId: "android-1", action: "ping" } });
  assert.equal(full.status, 429);
  assert.match(full.json.error, /queue is full/);
  // another device still has room
  const other = await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { deviceId: "android-2", action: "ping" } });
  assert.equal(other.status, 200);
});

test("state reporting and agent state", async () => {
  const { env, relay, storage } = makeEnv();

  // nothing reported yet
  let st = await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: AGENT_KEY });
  assert.equal(st.status, 200);
  assert.equal(st.json.online, false);
  assert.equal(st.json.state, null);
  assert.equal(st.json.lastSeenAt, null);

  // a poll makes the device count as seen
  await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });
  st = await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: AGENT_KEY });
  assert.equal(st.json.online, true);
  assert.ok(st.json.lastSeenAt > 0);

  const reported = { ok: true, pack: "builtin-blob", animation: "idle", visible: true, bubble: "", x: 100, y: 200 };
  const post = await callJson(env, "POST", "/phone/state", { key: DEVICE_KEY, body: { deviceId: "android-1", state: reported } });
  assert.equal(post.status, 200);

  st = await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: AGENT_KEY });
  assert.deepEqual(st.json.state, reported);
  assert.equal(st.json.online, true);
  assert.equal(st.json.pendingCommands, 0);
  assert.ok(st.json.stateReportedAt > 0);

  await enqueue(env, "say", { text: "queued" });
  st = await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: AGENT_KEY });
  assert.equal(st.json.pendingCommands, 1);

  assert.equal((await callJson(env, "GET", "/agent/state", { key: AGENT_KEY })).status, 400);
  assert.equal((await callJson(env, "POST", "/phone/state", { key: DEVICE_KEY, body: { deviceId: "android-1", state: "x" } })).status, 400);

  // an old last-seen time is reported as offline
  await storage.put("seen:android-3", Date.now() - 120000);
  st = await callJson(env, "GET", "/agent/state?deviceId=android-3", { key: AGENT_KEY });
  assert.equal(st.json.online, false);
});

test("GET /agent/commands sorts newest first and respects limit and filters", async () => {
  const { env } = makeEnv();
  const a = await enqueue(env, "say", { text: "one" }, "android-1");
  await new Promise((r) => setTimeout(r, 5));
  const b = await enqueue(env, "say", { text: "two" }, "android-1");
  await new Promise((r) => setTimeout(r, 5));
  const c = await enqueue(env, "say", { text: "three" }, "android-2");

  let r = await callJson(env, "GET", "/agent/commands?deviceId=android-1&limit=2", { key: AGENT_KEY });
  assert.equal(r.json.commands.length, 2);
  assert.deepEqual(r.json.commands.map((x) => x.id), [b, a]);
  assert.equal(r.json.count, 2);

  r = await callJson(env, "GET", "/agent/commands", { key: AGENT_KEY });
  assert.equal(r.json.commands.length, 3);
  assert.equal(r.json.commands[0].id, c);
  assert.equal(r.json.commands[0].deviceId, "android-2");

  r = await callJson(env, "GET", "/agent/commands?id=" + encodeURIComponent(c), { key: AGENT_KEY });
  assert.equal(r.json.command.id, c);
  assert.equal((await callJson(env, "GET", "/agent/commands?id=missing", { key: AGENT_KEY })).status, 404);
});

test("method and route errors are clear JSON", async () => {
  const { env } = makeEnv();
  let r = await callJson(env, "GET", "/agent/command", { key: AGENT_KEY });
  assert.equal(r.status, 405);
  assert.equal(r.json.ok, false);
  r = await callJson(env, "POST", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });
  assert.equal(r.status, 405);
  r = await callJson(env, "GET", "/nope", { key: AGENT_KEY });
  assert.equal(r.status, 404);
  r = await callJson(env, "GET", "/agent/nope", { key: AGENT_KEY });
  assert.equal(r.status, 404);
  r = await callJson(env, "GET", "/phone/nope", { key: DEVICE_KEY });
  assert.equal(r.status, 404);
  r = await callJson(env, "GET", "/phone/poll", { key: DEVICE_KEY });
  assert.equal(r.status, 400);
  r = await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { deviceId: "android-1", action: "say", args: { text: "x".repeat(70000) } } });
  assert.equal(r.status, 400);
});

test("media: auth, size cap, latest wins, 404 when empty, newest only", async () => {
  const { env, relay, storage } = makeEnv();
  const b64 = (s) => Buffer.from(s).toString("base64");
  const post = (body, key = DEVICE_KEY) => callJson(env, "POST", "/phone/media", { key, body });
  const latest = (query, key = AGENT_KEY) => callJson(env, "GET", "/agent/latest?" + query, { key });

  // empty -> 404 with a clear message
  let r = await latest("deviceId=android-1&type=screen");
  assert.equal(r.status, 404);
  assert.equal(r.json.ok, false);
  assert.match(r.json.error, /no screen media/);

  // auth: missing, wrong, or swapped keys are rejected on both sides
  assert.equal((await latest("deviceId=android-1&type=screen", null)).status, 401);
  assert.equal((await latest("deviceId=android-1&type=screen", DEVICE_KEY)).status, 401);
  assert.equal((await post({ deviceId: "android-1", type: "screen", data: b64("x") }, null)).status, 401);
  assert.equal((await post({ deviceId: "android-1", type: "screen", data: b64("x") }, AGENT_KEY)).status, 401);

  // validation
  assert.equal((await post({ deviceId: "android-1", type: "video", data: b64("x") })).status, 400);
  assert.equal((await post({ deviceId: "bad id!", type: "screen", data: b64("x") })).status, 400);
  assert.equal((await post({ deviceId: "android-1", type: "screen" })).status, 400);
  assert.equal((await post({ deviceId: "android-1", type: "screen", data: "not base64!!" })).status, 400);
  assert.equal((await latest("deviceId=android-1&type=video")).status, 400);
  assert.equal((await latest("type=screen")).status, 400);

  // newest screen frame wins
  r = await post({ deviceId: "android-1", type: "screen", ts: 1000, data: b64("jpeg-one") });
  assert.equal(r.status, 200);
  assert.equal(r.json.type, "screen");
  assert.equal(r.json.ts, 1000);
  assert.equal(r.json.mime, "image/jpeg");
  assert.equal(r.json.size, 8);

  r = await latest("deviceId=android-1&type=screen");
  assert.equal(r.status, 200);
  assert.equal(r.json.ts, 1000);
  assert.equal(r.json.data, b64("jpeg-one"));

  r = await post({ deviceId: "android-1", type: "screen", ts: 2000, data: b64("jpeg-two!") });
  assert.equal(r.status, 200);
  r = await latest("deviceId=android-1&type=screen");
  assert.equal(r.json.ts, 2000);
  assert.equal(r.json.size, 9);
  assert.equal(r.json.data, b64("jpeg-two!"));

  // camera and audio are stored separately per device
  await post({ deviceId: "android-1", type: "camera", ts: 3000, data: b64("cam") });
  await post({ deviceId: "android-1", type: "audio", ts: 4000, data: b64("m4a-data") });
  r = await latest("deviceId=android-1&type=camera");
  assert.equal(r.status, 200);
  assert.equal(r.json.mime, "image/jpeg");
  assert.equal(r.json.data, b64("cam"));
  r = await latest("deviceId=android-1&type=audio");
  assert.equal(r.status, 200);
  assert.equal(r.json.mime, "audio/mp4");
  assert.equal(r.json.data, b64("m4a-data"));

  // other device still has nothing
  assert.equal((await latest("deviceId=android-2&type=screen")).status, 404);

  // only three media records are kept (one per type) for android-1
  const keys = [...(await storage.list({ prefix: "media:android-1:" })).keys()].sort();
  assert.deepEqual(keys, ["media:android-1:audio", "media:android-1:camera", "media:android-1:screen"]);

  // size cap: oversized is rejected with 413 and does not replace the newest item
  const big = Buffer.alloc(400001, 65).toString("base64");
  r = await post({ deviceId: "android-1", type: "screen", ts: 5000, data: big });
  assert.equal(r.status, 413);
  assert.equal(r.json.ok, false);
  assert.match(r.json.error, /too large/);
  const camBig = Buffer.alloc(600001, 65).toString("base64");
  assert.equal((await post({ deviceId: "android-1", type: "camera", ts: 5000, data: camBig })).status, 413);
  const audioBig = Buffer.alloc(200001, 65).toString("base64");
  assert.equal((await post({ deviceId: "android-1", type: "audio", ts: 5000, data: audioBig })).status, 413);
  r = await latest("deviceId=android-1&type=screen");
  assert.equal(r.json.ts, 2000);
  assert.equal(r.json.data, b64("jpeg-two!"));

  // exactly at the cap is accepted for audio
  const atCap = Buffer.alloc(200000, 66).toString("base64");
  assert.equal((await post({ deviceId: "android-1", type: "audio", ts: 6000, data: atCap })).status, 200);
});

test("sense actions: validation, media result attachment and media id", async () => {
  const { env } = makeEnv();
  const b64 = (s) => Buffer.from(s).toString("base64");
  const send = (action, args) =>
    callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { deviceId: "android-1", action, args } });

  assert.equal((await send("look")).status, 200);
  assert.equal((await send("look", {})).status, 200);
  assert.equal((await send("camera")).status, 200);
  assert.equal((await send("listen")).status, 200);
  assert.equal((await send("listen", { seconds: 5 })).status, 200);
  assert.equal((await send("listen", { seconds: 2 })).status, 200);
  assert.equal((await send("listen", { seconds: 15 })).status, 200);
  assert.equal((await send("listen", { seconds: 1 })).status, 400);
  assert.equal((await send("listen", { seconds: 16 })).status, 400);
  assert.equal((await send("listen", { seconds: "5" })).status, 400);

  // drain the commands queued by the validation checks above
  await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });

  // agent queues look; phone takes its element, uploads a frame, reports the result
  const id = await enqueue(env, "look", {});
  let r = await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });
  assert.equal(r.json.commands.length, 1);
  assert.equal(r.json.commands[0].action, "look");

  r = await callJson(env, "POST", "/phone/media", { key: DEVICE_KEY, body: { deviceId: "android-1", type: "screen", ts: 777, data: b64("screen-jpeg") } });
  assert.equal(r.status, 200);
  r = await callJson(env, "POST", "/phone/result", {
    key: DEVICE_KEY,
    body: { deviceId: "android-1", id, ok: true, result: { mediaType: "screen", ts: 777, mime: "image/jpeg", size: 11, mediaId: "screen:777" } },
  });
  assert.equal(r.json.status, "done");

  // fetching the command attaches the matching media bytes
  r = await callJson(env, "GET", "/agent/commands?id=" + encodeURIComponent(id), { key: AGENT_KEY });
  assert.equal(r.status, 200);
  assert.equal(r.json.command.result.mediaId, "screen:777");
  assert.equal(r.json.command.result.media.type, "screen");
  assert.equal(r.json.command.result.media.ts, 777);
  assert.equal(r.json.command.result.media.data, b64("screen-jpeg"));

  // when the newest media no longer matches the command timestamp, no stale bytes are attached
  await callJson(env, "POST", "/phone/media", { key: DEVICE_KEY, body: { deviceId: "android-1", type: "screen", ts: 888, data: b64("newer") } });
  r = await callJson(env, "GET", "/agent/commands?id=" + encodeURIComponent(id), { key: AGENT_KEY });
  assert.equal(r.json.command.result.media, undefined);

  // the commands list does not inline media bytes
  r = await callJson(env, "GET", "/agent/commands?deviceId=android-1", { key: AGENT_KEY });
  assert.equal(r.json.commands[0].result.media, undefined);

  // a sense that is off comes back as a command error with a clear message
  const id2 = await enqueue(env, "listen", { seconds: 5 });
  await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });
  r = await callJson(env, "POST", "/phone/result", { key: DEVICE_KEY, body: { deviceId: "android-1", id: id2, ok: false, error: "ear is off" } });
  assert.equal(r.json.status, "error");
  r = await callJson(env, "GET", "/agent/commands?id=" + encodeURIComponent(id2), { key: AGENT_KEY });
  assert.equal(r.json.command.status, "error");
  assert.equal(r.json.command.error, "ear is off");

  // method checks for the new routes
  assert.equal((await callJson(env, "POST", "/agent/latest?deviceId=android-1&type=screen", { key: AGENT_KEY })).status, 405);
  assert.equal((await callJson(env, "GET", "/phone/media", { key: DEVICE_KEY })).status, 405);
});
