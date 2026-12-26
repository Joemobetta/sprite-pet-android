// Unit tests for the Sprite Pet relay Worker.
// Run: node --test relay/test/   (or: cd relay && npm test)
import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import worker, { SpritePetRoom, validateCommand } from "../src/index.js";

const OWNER_KEY = "test-owner-key"; // env.AGENT_KEY: owner/admin key
const AGENT_KEY = "test-agent-key"; // key of a seeded agent, used on /agent/*
const DEVICE_KEY = "test-device-key";
const sha = (k) => createHash("sha256").update(k).digest("hex");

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
  // one enabled agent ("agent-1") whose key is AGENT_KEY; only its sha256 hash is stored
  storage.map.set("ag:agent-1", { id: "agent-1", name: "Test Agent", hash: sha(AGENT_KEY), enabled: true, createdAt: 1000, lastUsedAt: null });
  const env = {
    AGENT_KEY: OWNER_KEY,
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
  let r = await callJson(env, "POST", "/admin/agents", { key: "x", body: { name: "a" } });
  assert.equal(r.status, 500);
  assert.match(r.json.error, /AGENT_KEY/);
  const e2 = makeEnv({ DEVICE_KEY: "" }).env;
  r = await callJson(e2, "GET", "/phone/poll?deviceId=android-1", { key: "x" });
  assert.equal(r.status, 500);
  assert.match(r.json.error, /DEVICE_KEY/);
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

test("agents: owner creates and lists, key works, unknown 401, hash stored only", async () => {
  const { env, storage } = makeEnv();
  const admin = (method, path, opts = {}) => callJson(env, method, path, { key: OWNER_KEY, ...opts });

  // only the owner key may use /admin/*
  assert.equal((await callJson(env, "POST", "/admin/agents", { body: { name: "Bogey" } })).status, 401);
  assert.equal((await callJson(env, "POST", "/admin/agents", { key: AGENT_KEY, body: { name: "Bogey" } })).status, 401);
  assert.equal((await callJson(env, "POST", "/admin/agents", { key: DEVICE_KEY, body: { name: "Bogey" } })).status, 401);
  assert.equal((await callJson(env, "GET", "/admin/agents", { key: AGENT_KEY })).status, 401);
  assert.equal((await callJson(env, "GET", "/admin/agents", { key: DEVICE_KEY })).status, 401);
  const noKey = await callJson(env, "GET", "/admin/agents", { key: AGENT_KEY });
  assert.equal(noKey.json.ok, false);
  assert.equal(noKey.json.error, "owner key only");

  // validation
  assert.equal((await admin("POST", "/admin/agents", { body: {} })).status, 400);
  assert.equal((await admin("POST", "/admin/agents", { body: { name: "   " } })).status, 400);
  assert.equal((await admin("POST", "/admin/agents", { body: { name: "x".repeat(65) } })).status, 400);
  assert.equal((await admin("PUT", "/admin/agents")).status, 405);

  // create returns the plain key once, with a clear note
  const created = await admin("POST", "/admin/agents", { body: { name: "  Bogey  " } });
  assert.equal(created.status, 200);
  assert.equal(created.json.ok, true);
  assert.equal(created.json.name, "Bogey");
  assert.ok(created.json.id);
  assert.match(created.json.key, /^spk_agent_[0-9a-f]{48}$/);
  assert.match(created.json.note, /Copy this key now/);
  const key = created.json.key;

  // storage keeps the sha256 hash only, never the plain key
  const rec = await storage.get("ag:" + created.json.id);
  assert.equal(rec.hash, sha(key));
  assert.equal(rec.name, "Bogey");
  assert.equal(rec.enabled, true);
  assert.ok(rec.createdAt > 0);
  assert.equal(rec.lastUsedAt, null);
  assert.ok(!JSON.stringify(rec).includes(key), "plain key must not be stored");

  // list shows the fields the owner needs, never the key or its hash
  const list = await admin("GET", "/admin/agents");
  assert.equal(list.status, 200);
  assert.equal(list.json.ok, true);
  assert.equal(list.json.agents.length, 2);
  const row = list.json.agents.find((a) => a.id === created.json.id);
  assert.equal(row.name, "Bogey");
  assert.equal(row.enabled, true);
  assert.equal(row.lastUsedAt, null);
  const raw = JSON.stringify(list.json);
  assert.ok(!raw.includes(key) && !raw.includes(rec.hash) && !raw.includes('"hash"'), "list must not leak keys or hashes");

  // the new agent's key works on /agent/*
  const cmds = await callJson(env, "GET", "/agent/commands?deviceId=android-1", { key });
  assert.equal(cmds.status, 200);
  const cmd = await callJson(env, "POST", "/agent/command", { key, body: { deviceId: "android-1", action: "ping" } });
  assert.equal(cmd.status, 200);
  assert.equal(cmd.json.status, "queued");
  assert.equal((await callJson(env, "POST", "/agent/command", { key, body: { deviceId: "android-1", action: "dance" } })).status, 400);

  // unknown keys, the owner key, the device key and the seeded agent key rules
  assert.equal((await callJson(env, "GET", "/agent/commands?deviceId=android-1", { key: "spk_agent_unknown" })).status, 401);
  assert.equal((await callJson(env, "GET", "/agent/commands?deviceId=android-1", { key: OWNER_KEY })).status, 401);
  assert.equal((await callJson(env, "GET", "/agent/commands?deviceId=android-1", { key: DEVICE_KEY })).status, 401);
  const unknown = await callJson(env, "GET", "/agent/commands?deviceId=android-1", { key: "spk_agent_unknown" });
  assert.equal(unknown.json.ok, false);
  assert.match(unknown.json.error, /unknown/);

  // many agents at once: a second key does not disturb the first
  const second = await admin("POST", "/admin/agents", { body: { name: "Scout" } });
  assert.equal(second.status, 200);
  assert.notEqual(second.json.key, key);
  assert.equal((await callJson(env, "GET", "/agent/commands?deviceId=android-1", { key })).status, 200);
  assert.equal((await callJson(env, "GET", "/agent/commands?deviceId=android-1", { key: second.json.key })).status, 200);
});

test("agents: lastUsedAt updates on successful agent calls only", async () => {
  const { env, storage } = makeEnv();
  const rec0 = await storage.get("ag:agent-1");
  assert.equal(rec0.lastUsedAt, null);

  // reads and commands both count as use
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: AGENT_KEY })).status, 200);
  const t1 = (await storage.get("ag:agent-1")).lastUsedAt;
  assert.ok(t1 > 0);

  await new Promise((r) => setTimeout(r, 8));
  assert.equal((await callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { deviceId: "android-1", action: "ping" } })).status, 200);
  const t2 = (await storage.get("ag:agent-1")).lastUsedAt;
  assert.ok(t2 > t1, "lastUsedAt must move forward");

  // unknown key does nothing
  await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: "spk_agent_nope" });
  assert.equal((await storage.get("ag:agent-1")).lastUsedAt, t2);

  // the list shows the updated lastUsedAt, but not the hash
  const list = await callJson(env, "GET", "/admin/agents", { key: OWNER_KEY });
  const row = list.json.agents.find((a) => a.id === "agent-1");
  assert.equal(row.lastUsedAt, t2);
  assert.equal(row.hash, undefined);
  assert.equal(row.key, undefined);
});

test("agents: disable and enable one agent from admin and from the phone, delete", async () => {
  const { env } = makeEnv();
  const owner = (method, path, opts = {}) => callJson(env, method, path, { key: OWNER_KEY, ...opts });
  const phone = (method, path, opts = {}) => callJson(env, method, path, { key: DEVICE_KEY, ...opts });

  const a = await owner("POST", "/admin/agents", { body: { name: "Bogey" } });
  const b = await owner("POST", "/admin/agents", { body: { name: "Scout" } });
  const keyA = a.json.key, keyB = b.json.key, idA = a.json.id, idB = b.json.id;

  // a fresh agent works
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: keyA })).status, 200);

  // admin toggle: switch A off, B stays on
  assert.equal((await owner("POST", `/admin/agents/${idA}/enabled`, { body: { enabled: "no" } })).status, 400);
  assert.equal((await owner("POST", `/admin/agents/nope/enabled`, { body: { enabled: false } })).status, 404);
  let r = await owner("POST", `/admin/agents/${idA}/enabled`, { body: { enabled: false } });
  assert.equal(r.status, 200);
  assert.equal(r.json.enabled, false);
  assert.equal(r.json.name, "Bogey");

  // disabled agent: 403 with the exact error, on every /agent/* route
  r = await callJson(env, "POST", "/agent/command", { key: keyA, body: { deviceId: "android-1", action: "ping" } });
  assert.equal(r.status, 403);
  assert.deepEqual(r.json, { ok: false, error: "agent disabled" });
  for (const path of ["/agent/state?deviceId=android-1", "/agent/commands?deviceId=android-1", "/agent/latest?deviceId=android-1&type=screen"]) {
    assert.equal((await callJson(env, "GET", path, { key: keyA })).status, 403, path);
  }

  // other agents are untouched
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: keyB })).status, 200);
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: AGENT_KEY })).status, 200);

  // the commands list shows A disabled and B enabled, without secrets
  const listed = await owner("GET", "/admin/agents");
  assert.equal(listed.json.agents.find((x) => x.id === idA).enabled, false);
  assert.equal(listed.json.agents.find((x) => x.id === idB).enabled, true);
  assert.ok(!JSON.stringify(listed.json).includes(keyA));
  assert.ok(!JSON.stringify(listed.json).includes(keyB));

  // phone view: list with the device key, same fields, no keys/hashes
  assert.equal((await phone("GET", "/phone/agents")).status, 200);
  assert.equal((await callJson(env, "GET", "/phone/agents", { key: OWNER_KEY })).status, 401);
  assert.equal((await callJson(env, "GET", "/phone/agents")).status, 401);
  const pList = await phone("GET", "/phone/agents");
  assert.equal(pList.json.agents.find((x) => x.id === idA).enabled, false);
  assert.equal(pList.json.agents.find((x) => x.id === idA).name, "Bogey");
  assert.ok(pList.json.agents.every((x) => "lastUsedAt" in x && !("hash" in x) && !("key" in x)));
  assert.ok(!JSON.stringify(pList.json).includes(keyA) && !JSON.stringify(pList.json).includes(sha(keyA)));

  // phone toggle: switch A back on with the device key
  r = await phone("POST", `/phone/agents/${idA}/enabled`, { body: { enabled: true } });
  assert.equal(r.status, 200);
  assert.equal(r.json.enabled, true);
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: keyA })).status, 200);

  // phone toggle off again, then confirm only A is affected
  r = await phone("POST", `/phone/agents/${idA}/enabled`, { body: { enabled: false } });
  assert.equal(r.status, 200);
  assert.equal(r.json.enabled, false);
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: keyA })).status, 403);
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: keyB })).status, 200);
  assert.equal((await phone("POST", `/phone/agents/${idA}/enabled`, { body: {} })).status, 400);
  assert.equal((await phone("POST", "/phone/agents/nope/enabled", { body: { enabled: false } })).status, 404);

  // the device key cannot create or delete agents
  r = await phone("POST", "/phone/agents", { body: { name: "Sneaky" } });
  assert.equal(r.status, 403);
  assert.equal(r.json.ok, false);
  r = await phone("DELETE", `/phone/agents/${idA}`);
  assert.equal(r.status, 403);
  r = await callJson(env, "DELETE", `/admin/agents/${idA}`, { key: DEVICE_KEY });
  assert.equal(r.status, 401);
  r = await callJson(env, "POST", "/admin/agents", { key: DEVICE_KEY, body: { name: "Sneaky" } });
  assert.equal(r.status, 401);
  assert.equal((await phone("GET", "/phone/agents")).json.agents.length, 3);
  assert.ok((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: keyA })).status !== 200);

  // owner deletes A: its key stops working, B stays
  r = await owner("DELETE", `/admin/agents/${idA}`);
  assert.equal(r.status, 200);
  assert.equal(r.json.deleted, true);
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: keyA })).status, 401);
  assert.equal((await callJson(env, "GET", "/agent/state?deviceId=android-1", { key: keyB })).status, 200);
  assert.equal((await owner("DELETE", `/admin/agents/${idA}`)).status, 404);
  const names = (await owner("GET", "/admin/agents")).json.agents.map((x) => x.name);
  assert.deepEqual(names.sort(), ["Scout", "Test Agent"]);

  // phone cannot delete either, and unknown admin paths are 404
  assert.equal((await phone("DELETE", `/phone/agents/${idB}`)).status, 403);
  assert.equal((await owner("DELETE", "/admin/nope")).status, 404);
  assert.equal((await owner("GET", "/admin/agents/x/enabled")).status, 405);
});

test("chat: auth, store on agent chat and phone reply, read with since cursor", async () => {
  const { env } = makeEnv();
  const agent = (method, path, opts = {}) => callJson(env, method, path, { key: AGENT_KEY, ...opts });
  const phone = (method, path, opts = {}) => callJson(env, method, path, { key: DEVICE_KEY, ...opts });
  const chat = (text) => agent("POST", "/agent/command", { body: { deviceId: "android-1", action: "chat", args: { text } } });

  // auth: no key / wrong side keys are rejected on both chat paths
  assert.equal((await callJson(env, "GET", "/agent/chat?deviceId=android-1")).status, 401);
  assert.equal((await callJson(env, "GET", "/agent/chat?deviceId=android-1", { key: DEVICE_KEY })).status, 401);
  assert.equal((await callJson(env, "GET", "/agent/chat?deviceId=android-1", { key: OWNER_KEY })).status, 401);
  assert.equal((await callJson(env, "POST", "/phone/chat", { body: { deviceId: "android-1", text: "hi" } })).status, 401);
  assert.equal((await callJson(env, "POST", "/phone/chat", { key: AGENT_KEY, body: { deviceId: "android-1", text: "hi" } })).status, 401);
  assert.equal((await callJson(env, "POST", "/phone/chat", { key: OWNER_KEY, body: { deviceId: "android-1", text: "hi" } })).status, 401);
  assert.equal((await agent("POST", "/agent/command", { body: { deviceId: "android-1", action: "chat", args: { text: "x" } }, key: DEVICE_KEY })).status, 401);

  // empty history
  let r = await agent("GET", "/agent/chat?deviceId=android-1");
  assert.equal(r.status, 200);
  assert.deepEqual(r.json.messages, []);
  assert.equal(r.json.next, null);

  // validation of chat args
  assert.equal((await chat("")).status, 400);
  assert.equal((await chat("   ")).status, 400);
  assert.equal((await chat("x".repeat(1001))).status, 400);
  assert.equal((await agent("POST", "/agent/command", { body: { deviceId: "android-1", action: "chat", args: { text: "hi", from: "owner" } } })).status, 400);
  assert.equal((await phone("POST", "/phone/chat", { body: { deviceId: "android-1", text: "" } })).status, 400);
  assert.equal((await phone("POST", "/phone/chat", { body: { deviceId: "bad id!", text: "hi" } })).status, 400);
  assert.equal((await phone("POST", "/phone/chat", { body: { deviceId: "android-1", text: "x".repeat(1001) } })).status, 400);

  // agent sends chat -> stored as a message from "agent" and queued for the phone
  r = await chat("Hello Joseph");
  assert.equal(r.status, 200);
  assert.equal(r.json.status, "queued");
  const poll = await phone("GET", "/phone/poll?deviceId=android-1");
  const cmd = poll.json.commands.find((c) => c.action === "chat");
  assert.equal(cmd.args.text, "Hello Joseph");
  assert.equal(cmd.args.from, "agent");

  // read back from the agent side
  r = await agent("GET", "/agent/chat?deviceId=android-1");
  assert.equal(r.json.count, 1);
  assert.equal(r.json.messages[0].from, "agent");
  assert.equal(r.json.messages[0].text, "Hello Joseph");
  assert.ok(r.json.messages[0].id && r.json.messages[0].ts > 0);
  const first = r.json.messages[0];
  assert.equal(r.json.next, first.id);

  // phone replies with the device key -> stored as "owner"
  await new Promise((res) => setTimeout(res, 5));
  r = await phone("POST", "/phone/chat", { body: { deviceId: "android-1", text: "Hi Bogey, can you see me?" } });
  assert.equal(r.status, 200);
  assert.equal(r.json.message.from, "owner");
  assert.equal(r.json.message.text, "Hi Bogey, can you see me?");
  const reply = r.json.message;

  // poll with since=<id>: only the newer message, next cursor moves to it
  r = await agent("GET", "/agent/chat?deviceId=android-1&since=" + encodeURIComponent(first.id));
  assert.equal(r.status, 200);
  assert.equal(r.json.count, 1);
  assert.equal(r.json.messages[0].id, reply.id);
  assert.equal(r.json.next, reply.id);
  assert.equal((await agent("GET", "/agent/chat?deviceId=android-1&since=" + encodeURIComponent(reply.id))).json.count, 0);

  // since=<ISO time>: messages after that time
  r = await agent("GET", "/agent/chat?deviceId=android-1&since=" + encodeURIComponent(new Date(first.ts - 1).toISOString()));
  assert.equal(r.json.count, 2);
  r = await agent("GET", "/agent/chat?deviceId=android-1&since=" + encodeURIComponent(new Date(first.ts).toISOString()));
  assert.equal(r.json.count, 1);
  assert.equal((await agent("GET", "/agent/chat?deviceId=android-1&since=not-a-time")).status, 400);

  // other devices have their own separate history
  assert.equal((await agent("GET", "/agent/chat?deviceId=android-2")).json.count, 0);
  await agent("POST", "/agent/command", { body: { deviceId: "android-2", action: "chat", args: { text: "other device" } } });
  assert.equal((await agent("GET", "/agent/chat?deviceId=android-2")).json.count, 1);
  assert.equal((await agent("GET", "/agent/chat?deviceId=android-1")).json.count, 2);
});

test("chat: newest 50 without since and history cap at 200 (oldest dropped)", async () => {
  const { env } = makeEnv();
  const agent = (method, path, opts = {}) => callJson(env, method, path, { key: AGENT_KEY, ...opts });
  const phone = (method, path, opts = {}) => callJson(env, method, path, { key: DEVICE_KEY, ...opts });

  // 205 messages alternating agent and phone for android-1
  for (let i = 0; i < 205; i++) {
    if (i % 2 === 0) {
      const r = await agent("POST", "/agent/command", { body: { deviceId: "android-1", action: "chat", args: { text: "m" + i } } });
      assert.equal(r.status, 200);
      // drain the queue so it does not fill up at 50
      await phone("GET", "/phone/poll?deviceId=android-1");
    } else {
      const r = await phone("POST", "/phone/chat", { body: { deviceId: "android-1", text: "m" + i } });
      assert.equal(r.status, 200);
    }
  }

  // without since: the newest 50, oldest first, next cursor = newest
  let r = await agent("GET", "/agent/chat?deviceId=android-1");
  assert.equal(r.status, 200);
  assert.equal(r.json.total, 200);
  assert.equal(r.json.count, 50);
  assert.equal(r.json.messages[0].text, "m155");
  assert.equal(r.json.messages[49].text, "m204");
  assert.equal(r.json.next, r.json.messages[49].id);
  for (let i = 1; i < 50; i++) assert.ok(r.json.messages[i].ts >= r.json.messages[i - 1].ts);

  // cap: the 5 oldest (m0..m4) were dropped, m5 is the oldest kept
  r = await agent("GET", "/agent/chat?deviceId=android-1&since=" + encodeURIComponent(new Date(0).toISOString()));
  assert.equal(r.json.count, 200);
  assert.equal(r.json.messages[0].text, "m5");
  assert.equal(r.json.messages[199].text, "m204");
  assert.ok(!r.json.messages.some((m) => ["m0", "m1", "m2", "m3", "m4"].includes(m.text)));
});

test("bubble action: optional settings validated, defaults empty, listed in validateCommand", async () => {
  const { env } = makeEnv();
  const send = (args) => callJson(env, "POST", "/agent/command", { key: AGENT_KEY, body: { deviceId: "android-1", action: "bubble", args } });

  assert.deepEqual(validateCommand("bubble", undefined), { action: "bubble", args: {} });
  assert.deepEqual(
    validateCommand("bubble", { width: 300, height: 220, textSize: 18, opacity: 0.8, seconds: 20, position: "bottom", dark: true }),
    { action: "bubble", args: { width: 300, height: 220, textSize: 18, opacity: 0.8, seconds: 20, position: "bottom", dark: true } }
  );

  assert.equal((await send({})).status, 200);
  assert.equal((await send({ width: 300 })).status, 200);
  assert.equal((await send({ textSize: 20, position: "top", dark: false })).status, 200);
  assert.equal((await send({ dark: true, opacity: 0.3, seconds: 120, height: 700, width: 600, textSize: 32 })).status, 200);

  assert.equal((await send({ width: 100 })).status, 400);
  assert.equal((await send({ width: "300" })).status, 400);
  assert.equal((await send({ height: 10 })).status, 400);
  assert.equal((await send({ textSize: 5 })).status, 400);
  assert.equal((await send({ textSize: 40 })).status, 400);
  assert.equal((await send({ opacity: 0.1 })).status, 400);
  assert.equal((await send({ opacity: 1.5 })).status, 400);
  assert.equal((await send({ seconds: 1 })).status, 400);
  assert.equal((await send({ seconds: 500 })).status, 400);
  assert.equal((await send({ position: "left" })).status, 400);
  assert.equal((await send({ dark: "yes" })).status, 400);

  // it is queued like other commands and the phone can take it
  const poll = await callJson(env, "GET", "/phone/poll?deviceId=android-1", { key: DEVICE_KEY });
  assert.ok(poll.json.commands.some((c) => c.action === "bubble"), "bubble command reaches the phone");
  assert.ok(!poll.json.commands.some((c) => c.action === "chat" && c.args.text === "nope"));
});
