// Sprite Pet relay: Cloudflare Worker + one SQLite Durable Object.
// /admin/* : owner key (env.AGENT_KEY); agent registry admin only.
// /agent/* : per-agent keys looked up by sha256 hash; only hashes are stored.
// /phone/* : device key (env.DEVICE_KEY); can list and toggle agents, not create or delete.
// Bindings: RELAY (DO), AGENT_KEY, DEVICE_KEY, PAGE_HTML. Single quotes and no backslashes.

const A = ['ping', 'state', 'anim', 'say', 'move', 'size', 'show', 'hide', 'pack', 'look', 'listen', 'camera', 'chat', 'bubble'];
const MEDIA = { screen: [400000, 'image/jpeg'], camera: [600000, 'image/jpeg'], audio: [200000, 'audio/mp4'] };
const OPS = { '/agent/state': ['GET', 's'], '/agent/latest': ['GET', 'l'], '/agent/commands': ['GET', 'g'], '/agent/chat': ['GET', 'gc'] };
const POPS = { '/phone/result': 'r', '/phone/state': 't', '/phone/media': 'm', '/phone/chat': 'pc' };
const J = (s, b) => new Response(JSON.stringify(b), { status: s, headers: { 'content-type': 'application/json' } });
const E = (s, e) => J(s, { ok: false, error: e });
const isObj = (v) => v !== null && typeof v === 'object' && !Array.isArray(v);
const isId = (v) => typeof v === 'string' && /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(v);
const isNum = (v) => typeof v === 'number' && Number.isFinite(v);
const str = (v) => (typeof v === 'string' ? v.trim() : '');
const isUrl = (v) => /^https?:/i.test(v);
const MT = (v) => (typeof v === 'string' && Object.hasOwn(MEDIA, v) ? v : '');
const B64 = /^[A-Za-z0-9+/]+={0,2}$/;
const hx = (b) => [...new Uint8Array(b)].map((x) => x.toString(16).padStart(2, '0')).join('');
const sha = async (s) => hx(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(s)));
const DKEY = 'device key can only list and toggle agents';
// bubble settings ranges: width/height (dp), textSize (sp), opacity, seconds
const BUB = [['width', 120, 600], ['height', 60, 700], ['textSize', 11, 32], ['opacity', 0.3, 1], ['seconds', 2, 120]];
const ag = (r) => ({ id: r.id, name: r.name, enabled: r.enabled, createdAt: r.createdAt, lastUsedAt: r.lastUsedAt || null });

function parseJson(t) {
  try { const v = JSON.parse(t || '{}'); return isObj(v) ? v : E(400, 'need JSON object'); }
  catch { return E(400, 'bad JSON'); }
}

/** Validate {action, args}. Returns {action, args} or {error}. */
export function validateCommand(action, args) {
  if (typeof action !== 'string' || !action.trim()) return { error: 'need action' };
  const a = action.trim().toLowerCase();
  if (!A.includes(a)) return { error: 'unknown action: ' + action };
  const s = args == null ? {} : args;
  if (!isObj(s)) return { error: 'bad args' };
  const o = {};
  if (a === 'anim') {
    const n = str(s.name);
    if (!n || n.length > 64) return { error: 'need args.name' };
    o.name = n;
  } else if (a === 'say') {
    const t = str(s.text);
    if (!t || t.length > 200) return { error: 'need args.text' };
    o.text = t;
    if (s.seconds != null) {
      if (!isNum(s.seconds) || s.seconds <= 0) return { error: 'seconds > 0' };
      o.seconds = s.seconds;
    }
  } else if (a === 'move') {
    for (const k of ['x', 'y', 'dx', 'dy']) if (isNum(s[k])) o[k] = s[k];
    const ab = o.x != null || o.y != null, rl = o.dx != null || o.dy != null;
    if (!ab && !rl) return { error: 'need x/y or dx/dy' };
    if (ab && rl) return { error: 'not both' };
  } else if (a === 'size') {
    if (!isNum(s.dp) || s.dp <= 0) return { error: 'need dp' };
    o.dp = s.dp;
  } else if (a === 'pack') {
    const b = str(s.baseUrl), j = str(s.jsonUrl), sh = str(s.sheetUrl);
    if (b && j) return { error: 'one url only' };
    if (b) { if (!isUrl(b)) return { error: 'bad url' }; o.baseUrl = b; }
    else if (j) {
      if (!isUrl(j) || (sh && !isUrl(sh))) return { error: 'bad url' };
      o.jsonUrl = j;
      if (sh) o.sheetUrl = sh;
    } else return { error: 'need baseUrl' };
  } else if (a === 'listen' && s.seconds != null) {
    if (!isNum(s.seconds) || s.seconds < 2 || s.seconds > 15) return { error: 'seconds 2-15' };
    o.seconds = s.seconds;
  } else if (a === 'chat') {
    const t = str(s.text);
    if (!t || t.length > 1000) return { error: 'need args.text (1-1000 chars)' };
    if (s.from != null && s.from !== 'agent') return { error: 'from must be agent' };
    o.text = t;
    o.from = 'agent';
  } else if (a === 'bubble') {
    for (const [k, lo, hi] of BUB) {
      if (s[k] == null) continue;
      if (!isNum(s[k]) || s[k] < lo || s[k] > hi) return { error: k + ' ' + lo + '-' + hi };
      o[k] = s[k];
    }
    if (s.position != null) {
      if (s.position !== 'top' && s.position !== 'bottom') return { error: 'position top or bottom' };
      o.position = s.position;
    }
    if (s.dark != null) {
      if (typeof s.dark !== 'boolean') return { error: 'dark true or false' };
      o.dark = s.dark;
    }
  }
  return { action: a, args: o };
}

/** Durable Object: queue, commands, newest media per type, last state, agent registry. */
export class SpritePetRoom {
  constructor(ctx) { this.$ = ctx.storage; }

  async fetch(req) {
    try {
      const b = await parseJson(await req.text());
      if (b instanceof Response) return b;
      // Agent auth: find the registry row whose sha256 hash matches the bearer key.
      if (b.k !== undefined) {
        const h = await sha(str(b.k));
        const r = [...(await this.$.list({ prefix: 'ag:' })).values()].find((x) => x.hash === h);
        if (!r) return E(401, 'unknown agent key');
        if (!r.enabled) return E(403, 'agent disabled');
        r.lastUsedAt = Date.now();
        await this.$.put({ ['ag:' + r.id]: r });
        delete b.k;
      }
      const f = this[b.op];
      if (typeof f !== 'function' || b.op === 'fetch') return E(404, 'not found');
      if (b.op.length === 1 && b.op !== 'g' && !isId(b.deviceId)) return E(400, 'bad deviceId');
      return await f.call(this, b);
    } catch (e) { return E(500, String(e)); }
  }

  // ---- agent registry: ac create, al list, ae enable/disable, ad delete ----

  async ac(b) {
    const n = str(b.name);
    if (!n || n.length > 64) return E(400, 'need name (1-64 chars)');
    if ((await this.$.list({ prefix: 'ag:' })).size >= 50) return E(400, 'too many agents (max 50)');
    const id = crypto.randomUUID();
    const key = 'spk_agent_' + hx(crypto.getRandomValues(new Uint8Array(24)));
    const r = { id, name: n, hash: await sha(key), enabled: true, createdAt: Date.now(), lastUsedAt: null };
    await this.$.put({ ['ag:' + id]: r });
    return J(200, { ok: true, id, name: n, key, note: 'Copy this key now: it is shown only once, the relay stores only its hash.' });
  }

  async al() {
    const rs = [...(await this.$.list({ prefix: 'ag:' })).values()].sort((x, y) => x.createdAt - y.createdAt);
    return J(200, { ok: true, agents: rs.map(ag) });
  }

  async ae(b) {
    if (typeof b.enabled !== 'boolean') return E(400, 'need enabled true or false');
    const k = 'ag:' + b.id, r = await this.$.get(k);
    if (!r) return E(404, 'unknown agent');
    r.enabled = b.enabled;
    await this.$.put({ [k]: r });
    return J(200, { ok: true, ...ag(r) });
  }

  async ad(b) {
    const k = 'ag:' + b.id;
    if (!(await this.$.get(k))) return E(404, 'unknown agent');
    await this.$.delete(k);
    return J(200, { ok: true, id: b.id, deleted: true });
  }

  async c(b) {
    const v = validateCommand(b.action, b.args);
    if (v.error) return E(400, v.error);
    const now = Date.now(), qk = 'q:' + b.deviceId, q = (await this.$.get(qk)) || [];
    if (q.length >= 50) return E(429, 'queue is full');
    const id = crypto.randomUUID();
    q.push({ id, action: v.action, args: v.args, createdAt: now });
    await this.$.put({ [qk]: q, ['cmd:' + id]: { id, deviceId: b.deviceId, action: v.action, args: v.args, status: 'queued', createdAt: now } });
    // chat is also kept in the per-device chat history (history is stored when the agent sends it)
    const msg = v.action === 'chat' ? await this.addChat(b.deviceId, 'agent', v.args.text) : null;
    return J(200, { ok: true, id, status: 'queued', ...(msg ? { chat: msg } : {}) });
  }

  // ---- chat history per device: 200 messages max, oldest dropped ----

  async addChat(d, from, text) {
    const k = 'chat:' + d, list = (await this.$.get(k)) || [], now = Date.now();
    const m = { id: crypto.randomUUID(), from, text, ts: now, at: new Date(now).toISOString() };
    list.push(m);
    while (list.length > 200) list.shift();
    await this.$.put({ [k]: list });
    return m;
  }

  // POST /phone/chat: the owner replies from the phone (device key)
  async pc(b) {
    if (!isId(b.deviceId)) return E(400, 'bad deviceId');
    const t = str(b.text);
    if (!t || t.length > 1000) return E(400, 'need text (1-1000 chars)');
    const m = await this.addChat(b.deviceId, 'owner', t);
    return J(200, { ok: true, deviceId: b.deviceId, message: m });
  }

  // GET /agent/chat?deviceId=&since= (agent key): newest 50 without since, else messages after the cursor
  async gc(b) {
    const d = b.deviceId, list = (await this.$.get('chat:' + d)) || [], since = b.since || '';
    let out;
    if (!since) {
      out = list.slice(-50);
    } else {
      const i = list.findIndex((m) => m.id === since);
      if (i >= 0) out = list.slice(i + 1);
      else {
        const t = /^\d+$/.test(since) ? parseInt(since, 10) : Date.parse(since);
        if (isNaN(t)) return E(400, 'bad since: need a message id or an ISO time');
        out = list.filter((m) => m.ts > t);
      }
    }
    return J(200, { ok: true, deviceId: d, count: out.length, total: list.length, messages: out, next: out.length ? out[out.length - 1].id : (since || null) });
  }

  async p(b) {
    const d = b.deviceId, now = Date.now(), qk = 'q:' + d, q = (await this.$.get(qk)) || [], batch = q.splice(0, 20);
    const puts = {}, dels = [];
    if (batch.length) {
      if (q.length) puts[qk] = q; else dels.push(qk);
      for (const c of batch) {
        const r = await this.$.get('cmd:' + c.id);
        if (r) { r.status = 'taken'; r.takenAt = now; puts['cmd:' + c.id] = r; }
      }
    }
    const seen = (await this.$.get('seen:' + d)) || 0;
    if (now - seen >= 30000) puts['seen:' + d] = now;
    await this.$.delete(dels);
    await this.$.put(puts);
    return J(200, { ok: true, deviceId: d, commands: batch, pending: q.length, pollAfterMs: 2000 });
  }

  async r(b) {
    if (typeof b.id !== 'string' || !b.id) return E(400, 'need id');
    const rec = await this.$.get('cmd:' + b.id);
    if (!rec) return E(404, 'unknown id');
    if (rec.deviceId !== b.deviceId) return E(403, 'wrong device');
    if (rec.status === 'done' || rec.status === 'error') return J(200, { ok: true, id: b.id, status: rec.status, duplicate: true });
    if (b.ok === true) {
      rec.status = 'done';
      rec.result = b.result === undefined ? null : b.result;
      delete rec.error;
    } else {
      rec.status = 'error';
      rec.error = String(b.error ?? 'command failed').slice(0, 2000);
      delete rec.result;
    }
    rec.doneAt = Date.now();
    await this.$.put({ ['cmd:' + b.id]: rec });
    return J(200, { ok: true, id: b.id, status: rec.status });
  }

  async t(b) {
    if (!isObj(b.state)) return E(400, 'bad state');
    const now = Date.now();
    await this.$.put({ ['state:' + b.deviceId]: { state: b.state, reportedAt: now }, ['seen:' + b.deviceId]: now });
    return J(200, { ok: true, deviceId: b.deviceId, reportedAt: now });
  }

  async s(b) {
    const d = b.deviceId, now = Date.now(), st = await this.$.get('state:' + d);
    const seen = (await this.$.get('seen:' + d)) ?? null;
    const q = (await this.$.get('q:' + d)) || [];
    return J(200, { ok: true, deviceId: d, online: seen !== null && now - seen <= 45000, lastSeenAt: seen, state: st ? st.state : null, stateReportedAt: st ? st.reportedAt : null, pendingCommands: q.length });
  }

  async m(b) {
    const ty = MT(b.type);
    if (!ty) return E(400, 'bad type');
    const [cap, mime] = MEDIA[ty], raw = b.data;
    if (typeof raw !== 'string' || !raw) return E(400, 'need base64 data');
    if (raw.length > Math.ceil(cap / 3) * 4 + 8) return E(413, 'media too large: ' + ty + ' max ' + cap + ' bytes');
    if (raw.length % 4 || !B64.test(raw)) return E(400, 'need base64 data');
    const size = (raw.length / 4) * 3 - (raw.endsWith('==') ? 2 : raw.endsWith('=') ? 1 : 0);
    if (size > cap) return E(413, 'media too large: ' + ty + ' max ' + cap + ' (got ' + size + ')');
    const ts = isNum(b.ts) ? Math.floor(b.ts) : Date.now();
    await this.$.put({ ['media:' + b.deviceId + ':' + ty]: { type: ty, ts, mime, size, data: raw }, ['seen:' + b.deviceId]: Date.now() });
    return J(200, { ok: true, deviceId: b.deviceId, type: ty, ts, mime, size });
  }

  async l(b) {
    const d = b.deviceId, ty = MT(b.type);
    if (!ty) return E(400, 'bad type');
    const rec = await this.$.get('media:' + d + ':' + ty);
    if (!rec) return E(404, 'no ' + ty + ' media yet');
    return J(200, { ok: true, deviceId: d, type: ty, ts: rec.ts, mime: rec.mime, size: rec.size, data: rec.data });
  }

  async g(b) {
    const d = b.deviceId || '', id = b.id || '';
    if (id) {
      const rec = await this.$.get('cmd:' + id);
      if (!rec || (d && rec.deviceId !== d)) return E(404, 'unknown id');
      const rr = rec.result;
      if (isObj(rr) && typeof rr.mediaType === 'string' && isNum(rr.ts)) {
        const mm = await this.$.get('media:' + rec.deviceId + ':' + rr.mediaType);
        if (mm && mm.ts === rr.ts) rr.media = { type: mm.type, ts: mm.ts, mime: mm.mime, size: mm.size, data: mm.data };
      }
      return J(200, { ok: true, command: rec });
    }
    if (d && !isId(d)) return E(400, 'bad deviceId');
    let lim = parseInt(b.limit, 10);
    lim = lim > 0 ? Math.min(lim, 100) : 20;
    let items = [...(await this.$.list({ prefix: 'cmd:' })).values()].filter(Boolean);
    if (d) items = items.filter((c) => c.deviceId === d);
    items.sort((x, y) => y.createdAt - x.createdAt);
    return J(200, { ok: true, count: items.length, commands: items.slice(0, lim) });
  }
}

/** Worker entry: auth, routing, setup page. */
export default {
  async fetch(req, env) {
    const u = new URL(req.url), p = u.pathname, m = req.method.toUpperCase();
    const qp = (k) => u.searchParams.get(k) || '';
    const no = () => E(405, 'method not allowed');
    try {
      if (p === '/health') return m === 'GET' ? J(200, { ok: true, service: 'sprite-pet-relay' }) : no();
      if (p === '/') return m === 'GET' ? new Response(env.PAGE_HTML || '<h1>Sprite Pet relay</h1>', { headers: { 'content-type': 'text/html' } }) : no();
      const s = p.split('/'), area = s[1];
      if (area !== 'admin' && area !== 'agent' && area !== 'phone') return E(404, 'not found');
      const raw = (req.headers.get('authorization') || '').trim();
      const k = raw.startsWith('Bearer ') ? raw.slice(7).trim() : '';
      const stub = env.RELAY.get(env.RELAY.idFromName('main'));
      const rpc = (body) => stub.fetch('https://relay.internal/', { method: 'POST', body: JSON.stringify(body) });
      const jb = async () => { const b = await parseJson(await req.text()); if (b instanceof Response) throw b; return b; };
      if (area === 'admin') {
        if (!env.AGENT_KEY) return E(500, 'no AGENT_KEY');
        if (k !== env.AGENT_KEY) return E(401, 'owner key only');
        if (s[2] !== 'agents') return E(404, 'not found');
        if (s.length === 3) return m === 'GET' ? await rpc({ op: 'al' }) : m === 'POST' ? await rpc({ op: 'ac', name: (await jb()).name }) : no();
        if (s.length === 4) return m === 'DELETE' ? await rpc({ op: 'ad', id: s[3] }) : no();
        if (s.length === 5 && s[4] === 'enabled') return m === 'POST' ? await rpc({ op: 'ae', id: s[3], enabled: (await jb()).enabled }) : no();
        return E(404, 'not found');
      }
      if (area === 'agent') {
        if (p === '/agent/command') {
          if (m !== 'POST') return no();
          const b = await jb();
          return await rpc({ k, op: 'c', deviceId: b.deviceId, action: b.action, args: b.args });
        }
        const r = OPS[p];
        if (!r) return E(404, 'not found');
        if (m !== r[0]) return no();
        return await rpc({ k, op: r[1], deviceId: qp('deviceId'), id: qp('id'), limit: qp('limit'), type: qp('type'), since: qp('since') });
      }
      if (!env.DEVICE_KEY) return E(500, 'no DEVICE_KEY');
      if (k !== env.DEVICE_KEY) return E(401, 'unauthorized');
      if (p === '/phone/poll') return m === 'GET' ? await rpc({ op: 'p', deviceId: qp('deviceId') }) : no();
      if (p === '/phone/agents') return m === 'GET' ? await rpc({ op: 'al' }) : E(403, DKEY);
      if (s[2] === 'agents') {
        if (s.length !== 5 || s[4] !== 'enabled' || m !== 'POST') return E(403, DKEY);
        return await rpc({ op: 'ae', id: s[3], enabled: (await jb()).enabled });
      }
      const po = POPS[p];
      if (!po) return E(404, 'not found');
      if (m !== 'POST') return no();
      return await rpc({ ...(await jb()), op: po });
    } catch (e) { return e instanceof Response ? e : E(500, String(e)); }
  },
};
