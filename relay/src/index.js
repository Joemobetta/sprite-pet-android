// Sprite Pet relay: Cloudflare Worker + one SQLite Durable Object.
// Agent side /agent/* uses AGENT_KEY; phone side /phone/* uses DEVICE_KEY.
// Bindings: RELAY (DO), AGENT_KEY, DEVICE_KEY, PAGE_HTML (setup page).
// Single quotes and no backslashes keep the minified build escape-free.

const A = ['ping', 'state', 'anim', 'say', 'move', 'size', 'show', 'hide', 'pack'];
const J = (s, b) => new Response(JSON.stringify(b), { status: s, headers: { 'content-type': 'application/json' } });
const E = (s, e) => J(s, { ok: false, error: e });
const isObj = (v) => v !== null && typeof v === 'object' && !Array.isArray(v);
const isId = (v) => typeof v === 'string' && /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(v);
const isNum = (v) => typeof v === 'number' && Number.isFinite(v);
const str = (v) => (typeof v === 'string' ? v.trim() : '');
const isUrl = (v) => /^https?:/i.test(v);

function parseJson(t) {
  try { const v = JSON.parse(t || '{}'); return isObj(v) ? v : E(400, 'body must be a JSON object'); }
  catch { return E(400, 'body is not valid JSON'); }
}

/** Validate {action, args}. Returns {action, args} or {error}. */
export function validateCommand(action, args) {
  if (typeof action !== 'string' || !action.trim()) return { error: 'need action' };
  const a = action.trim().toLowerCase();
  if (!A.includes(a)) return { error: `unknown action: ${action}` };
  const s = args == null ? {} : args;
  if (!isObj(s)) return { error: 'args must be an object' };
  const o = {};
  if (a === 'anim') {
    const n = str(s.name);
    if (!n || n.length > 64) return { error: 'need args.name (max 64)' };
    o.name = n;
  } else if (a === 'say') {
    const t = str(s.text);
    if (!t || t.length > 200) return { error: 'need args.text (max 200)' };
    o.text = t;
    if (s.seconds != null) {
      if (!isNum(s.seconds) || s.seconds <= 0) return { error: 'args.seconds must be > 0' };
      o.seconds = s.seconds;
    }
  } else if (a === 'move') {
    for (const k of ['x', 'y', 'dx', 'dy']) if (isNum(s[k])) o[k] = s[k];
    const ab = o.x != null || o.y != null, rl = o.dx != null || o.dy != null;
    if (!ab && !rl) return { error: 'move needs x/y or dx/dy' };
    if (ab && rl) return { error: 'move: not both x/y and dx/dy' };
  } else if (a === 'size') {
    if (!isNum(s.dp) || s.dp <= 0) return { error: 'size needs args.dp > 0' };
    o.dp = s.dp;
  } else if (a === 'pack') {
    const b = str(s.baseUrl), j = str(s.jsonUrl), sh = str(s.sheetUrl);
    if (b && j) return { error: 'pack: send baseUrl or jsonUrl, not both' };
    if (b) { if (!isUrl(b)) return { error: 'baseUrl must be http(s)' }; o.baseUrl = b; }
    else if (j) {
      if (!isUrl(j) || (sh && !isUrl(sh))) return { error: 'jsonUrl/sheetUrl must be http(s)' };
      o.jsonUrl = j;
      if (sh) o.sheetUrl = sh;
    } else return { error: 'need args.baseUrl or jsonUrl' };
  }
  return { action: a, args: o };
}

/** Durable Object: queue, command records, last state per device. */
export class SpritePetRoom {
  constructor(ctx) { this.storage = ctx.storage; }

  async fetch(req) {
    try {
      const b = parseJson(await req.text());
      if (b instanceof Response) return b;
      const op = this[b.op];
      if (typeof op !== 'function' || b.op === 'fetch' || b.op === 'constructor') return E(404, 'not found');
      return await op.call(this, b);
    } catch (e) { return E(500, String(e)); }
  }

  async command(b) {
    if (!isId(b.deviceId)) return E(400, 'bad deviceId');
    const v = validateCommand(b.action, b.args);
    if (v.error) return E(400, v.error);
    const now = Date.now(), qk = 'q:' + b.deviceId, q = (await this.storage.get(qk)) || [];
    if (q.length >= 50) return E(429, 'queue is full');
    const id = crypto.randomUUID();
    q.push({ id, action: v.action, args: v.args, createdAt: now });
    await this.storage.put({ [qk]: q, ['cmd:' + id]: { id, deviceId: b.deviceId, action: v.action, args: v.args, status: 'queued', createdAt: now } });
    return J(200, { ok: true, id, status: 'queued' });
  }

  async poll(b) {
    const d = b.deviceId;
    if (!isId(d)) return E(400, 'bad deviceId');
    const now = Date.now(), qk = 'q:' + d, q = (await this.storage.get(qk)) || [], batch = q.splice(0, 20);
    const puts = {}, dels = [];
    if (batch.length) {
      if (q.length) puts[qk] = q; else dels.push(qk);
      for (const c of batch) {
        const r = await this.storage.get('cmd:' + c.id);
        if (r) { r.status = 'taken'; r.takenAt = now; puts['cmd:' + c.id] = r; }
      }
    }
    const seen = (await this.storage.get('seen:' + d)) || 0;
    if (now - seen >= 30000) puts['seen:' + d] = now;
    await this.storage.delete(dels);
    await this.storage.put(puts);
    return J(200, { ok: true, deviceId: d, commands: batch, pending: q.length, pollAfterMs: 2000 });
  }

  async result(b) {
    if (!isId(b.deviceId)) return E(400, 'bad deviceId');
    if (typeof b.id !== 'string' || !b.id) return E(400, 'need id');
    const rec = await this.storage.get('cmd:' + b.id);
    if (!rec) return E(404, 'unknown command id');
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
    await this.storage.put({ ['cmd:' + b.id]: rec });
    return J(200, { ok: true, id: b.id, status: rec.status });
  }

  async state(b) {
    if (!isId(b.deviceId)) return E(400, 'bad deviceId');
    if (!isObj(b.state)) return E(400, 'state must be an object');
    const now = Date.now();
    await this.storage.put({ ['state:' + b.deviceId]: { state: b.state, reportedAt: now }, ['seen:' + b.deviceId]: now });
    return J(200, { ok: true, deviceId: b.deviceId, reportedAt: now });
  }

  async agentState(b) {
    const d = b.deviceId;
    if (!isId(d)) return E(400, 'bad deviceId');
    const now = Date.now(), st = await this.storage.get('state:' + d);
    const seen = (await this.storage.get('seen:' + d)) || null;
    const q = (await this.storage.get('q:' + d)) || [];
    return J(200, { ok: true, deviceId: d, online: seen !== null && now - seen <= 45000, lastSeenAt: seen, state: st ? st.state : null, stateReportedAt: st ? st.reportedAt : null, pendingCommands: q.length });
  }

  async agentCommands(b) {
    const d = b.deviceId || '', id = b.id || '';
    if (id) {
      const rec = await this.storage.get('cmd:' + id);
      if (!rec || (d && rec.deviceId !== d)) return E(404, 'unknown command id');
      return J(200, { ok: true, command: rec });
    }
    if (d && !isId(d)) return E(400, 'bad deviceId');
    let lim = parseInt(b.limit, 10);
    lim = lim > 0 ? Math.min(lim, 100) : 20;
    let items = [...(await this.storage.list({ prefix: 'cmd:' })).values()].filter(Boolean);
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
      if (p === '/') return m === 'GET' ? new Response(env.PAGE_HTML || '<h1>Sprite Pet relay</h1>', { headers: { 'content-type': 'text/html; charset=utf-8' } }) : no();
      const isAgent = p.startsWith('/agent/'), isPhone = p.startsWith('/phone/');
      if (!isAgent && !isPhone) return E(404, 'not found');
      const want = isAgent ? env.AGENT_KEY : env.DEVICE_KEY;
      if (!want) return E(500, isAgent ? 'relay has no AGENT_KEY secret' : 'relay has no DEVICE_KEY secret');
      if ((req.headers.get('authorization') || '').trim() !== 'Bearer ' + want) return E(401, 'unauthorized');
      const stub = env.RELAY.get(env.RELAY.idFromName('main'));
      const rpc = (body) => stub.fetch('https://relay.internal/', { method: 'POST', body: JSON.stringify(body) });

      if (isAgent) {
        if (p === '/agent/state') return m === 'GET' ? await rpc({ op: 'agentState', deviceId: qp('deviceId') }) : no();
        if (p === '/agent/commands') return m === 'GET' ? await rpc({ op: 'agentCommands', deviceId: qp('deviceId'), id: qp('id'), limit: qp('limit') }) : no();
        if (p === '/agent/command') {
          if (m !== 'POST') return no();
          const b = parseJson(await req.text());
          if (b instanceof Response) return b;
          return await rpc({ op: 'command', deviceId: b.deviceId, action: b.action, args: b.args });
        }
        return E(404, 'not found');
      }
      if (p === '/phone/poll') return m === 'GET' ? await rpc({ op: 'poll', deviceId: qp('deviceId') }) : no();
      if (p === '/phone/result' || p === '/phone/state') {
        if (m !== 'POST') return no();
        const b = parseJson(await req.text());
        if (b instanceof Response) return b;
        return await rpc({ ...b, op: p === '/phone/result' ? 'result' : 'state' });
      }
      return E(404, 'not found');
    } catch (e) { return E(500, String(e)); }
  },
};
