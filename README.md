# Sprite Pet (Android)

By Mobetta (Joegetta Mobetta LLC). Version 1.4.1.

Sprite Pet puts an animated pixel-art sprite on top of all other apps. The sprite
wanders a little, can be dragged with a finger, reacts with a short reply bubble
when you single-tap it, and opens the chat text field when you double-tap it. It
can talk with a small speech bubble. A local HTTP API lets an AI agent on your
laptop change the animation, move the sprite, make it talk, hide it, or load a
new sprite pack.

No accounts. No cloud is needed for the core feature. Network is used only by
`POST /pack` (downloads a sprite pack from a URL you give it) and, if you turn
it on, the optional **cloud relay** (section 5) so a remote agent can drive the
sprite from anywhere. The relay is **off by default**.

- Package: `com.mobetta.spritepet`
- Min Android: 8.0 (API 26). Target: Android 15 (API 35).
- APK: [`dist/sprite-pet-debug.apk`](dist/sprite-pet-debug.apk) (debug signed, v1.4.1, 3,339,968 bytes, sha256 `ab84d05f80e0ed80f4c1ffe963787d9ca8fde1df22218df07a7cfaee5ad328c5`)
- Phone download link: <https://sprite-pet-9ydjfp.freebuff.site/dist/sprite-pet-debug.apk>
- Relay Worker: <https://sprite-pet-relay.joemobetta.com> (Cloudflare Worker + SQLite Durable Object)
  (simple download page: <https://sprite-pet-9ydjfp.freebuff.site/>)
- Tested phone: Samsung Galaxy S21 FE, One UI 8 (Android 15), not rooted.

---

## 1. Install on the Samsung Galaxy S21 FE

### Option A: open the link on the phone (no PC needed)

1. Open <https://sprite-pet-9ydjfp.freebuff.site/dist/sprite-pet-debug.apk> in the
   phone browser to download the APK directly (or open
   <https://sprite-pet-9ydjfp.freebuff.site/> and tap the button).
2. Open the file with **My Files** on the phone.
3. Android asks to allow installs from that app. Tap **Settings**, turn on
   **Allow from this source**, go back, tap **Install**.
4. If Play Protect shows a warning for an unknown app, tap **More details** >
   **Install anyway**. This is normal for a debug-signed APK.

### Option B: install with adb from the Ubuntu laptop

```bash
# USB debugging must be on: Settings > About phone > Software information >
# tap "Build number" 7 times, then Settings > Developer options > USB debugging
adb devices                 # accept the prompt on the phone
adb install -r dist/sprite-pet-debug.apk
```

If `adb` says `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, uninstall the old copy first:
`adb uninstall com.mobetta.spritepet`.

### First run: give the "Appear on top" permission

The overlay needs the special permission **Appear on top** (also called
"Display over other apps").

1. Open **Sprite Pet**.
2. Tap **Open "Appear on top" settings**. On Samsung this opens the
   **Special access > Appear on top** screen.
3. Turn on **Sprite Pet** (or the toggle on the list page). Go back.
4. On Android 13+ the app also asks for notification permission. Allow it, so
   the ongoing notification (with the **Stop** button) is visible.

Manual path on One UI 8: **Settings > Apps > (three dots) Special access >
Appear on top > Sprite Pet > Allow**. Or **Settings > Apps > Sprite Pet >
Appear on top**.

### Start and stop

- Tap **Start overlay**. A blue blob appears on top of everything. A low-priority
  notification "Sprite Pet" appears with a **Stop** action.
- Tap **Stop overlay** in the app, or the **Stop** action on the notification, to
  hide the sprite and stop the service.
- If One UI kills the service in the background, add Sprite Pet to
  **Settings > Battery > Background usage limits > Never sleeping apps**.

---

## 2. What the app does

- **Foreground service** (`SpriteService`) owns an overlay window. Window type
  `TYPE_APPLICATION_OVERLAY`, format `TRANSLUCENT`, flag `FLAG_NOT_FOCUSABLE`
  (it never takes keyboard focus), so you can keep typing in other apps.
- **Sprite view** (`PetView`) draws one frame at a time from the sheet PNG and
  scales it with nearest-neighbour filtering, so pixel art stays crisp. A
  Choreographer frame clock advances frames at the animation's `fps`.
- **Behaviour**: the sprite nearby wanders left and right (walk animation),
  pauses (idle animation), can be dragged with a finger, and a tap plays
  `react` once, then returns to idle.
- **Speech bubble**: a rounded box above the sprite, shown for a few seconds.
- **Sprite packs**: built-in placeholder pack, picked from the phone with the
  system file picker (SAF), or downloaded with `POST /pack`. The active pack is
  stored in the app's private files dir (`files/packs/<id>/`).
- **Local API**: HTTP server on `0.0.0.0:8790`, started together with the
  overlay. It runs only while the overlay service runs and the **Run the local
  API** switch is on (switch is on by default).

### Main screen (one page)

| Item | What it does |
| --- | --- |
| Status card | Appear on top granted?, service running?, API status, active pack |
| Open "Appear on top" settings | Opens the special-access screen |
| Start overlay / Stop overlay | Starts or stops the service |
| Run the local API switch | Starts or stops the HTTP server with the overlay |
| API key + Copy API key | Random key made on first run (copied to clipboard) |
| Pick pack (sprite.json + sheet.png) | System file picker; select both files together, or one after the other |
| Sprite size slider | 16–320 dp, applies live |
| **Relay (cloud agents)** switch | Turns the relay poller on/off (off by default); runs with the overlay service |
| Relay URL / Device id / Device key | Pre-filled with the relay URL, `android-1` and the built-in device key; tap **Save relay settings** to apply or to change them later |
| Relay status line | `Relay: off`, `Relay: connecting…`, `Relay: connected, last poll HH:MM:SS`, or `Relay: error (…) HH:MM:SS` |
| **Senses** switches: Eye, Ear, Camera | Three toggles, all **off by default** (see section 6). Each one asks for its own permission or consent |
| Sense settings (spinners) | Ear source (device sound / phone mic), clip length 2–15 s (default 5 s), eye frame rate (default 1 s = 1 frame/s), image quality (Low/Medium/High, default Medium) |
| Sense status line | `Senses: off` or `Senses: eye, ear` etc. |
| **Agents** section (v1.3.0) | Status line, **Refresh agents** button and one row per agent: name, "last seen …" and an on/off switch. Uses the device key; no keys are shown and no typing is needed (section 7) |
| Test buttons | Say "hi", Play react, Move left, Move right |

---

## 3. Sprite pack format

A pack is two files in one folder (or any folder or URL base):

```
my-pack/
  sheet.png     sprite sheet, transparent background, plain horizontal grid
  sprite.json   describes the grid and the animations
```

### `sprite.json`

```json
{
  "name": "hero",
  "image": "sheet.png",
  "frameWidth": 32,
  "frameHeight": 32,
  "scale": 3,
  "animations": {
    "idle":  { "row": 0, "frames": 4, "fps": 6,  "loop": true },
    "walk":  { "row": 1, "frames": 6, "fps": 10, "loop": true },
    "react": { "row": 2, "frames": 4, "fps": 10, "loop": false }
  }
}
```

| Field | Required | Meaning |
| --- | --- | --- |
| `name` | no | Pack name shown in the app and in `/state`. Default `"unnamed"`. |
| `image` | no | Sheet file name, relative to `sprite.json` when downloaded. Default `"sheet.png"`. |
| `frameWidth`, `frameHeight` | **yes** | Size of one frame in pixels. The sheet is a grid of frames with no spacing. |
| `scale` | no | Display scale. Default `3`. On-screen width in dp = `frameWidth * scale`. |
| `animations` | no | Map of animation name to animation object. |

Animation object:

| Field | Required | Meaning |
| --- | --- | --- |
| `row` | no | Row in the sheet, 0-based from the top. Default `0`. |
| `frames` | no | A number = count of frames from the left of the row (default: whole row). Or a list of column indices, e.g. `[0, 2, 3]`, to pick single frames from the row. |
| `fps` | no | Frames per second, 1–60. Default `8`. |
| `loop` | no | `true` = repeat, `false` = play once then return to idle. Default `true`. |

How the grid is read: `columns = sheetWidth / frameWidth`,
`rows = sheetHeight / frameHeight`, frames are numbered left to right, top to
bottom. The sheet may have empty cells in the last row.

### Rules and fallbacks (tolerant parsing)

- `frameWidth` and `frameHeight` must be positive and fit inside the sheet;
  anything else is rejected with a clear error.
- A missing animation **falls back to `idle`**. Missing `idle` falls back to the
  first animation in the file, then to a single static frame.
- `idle` always loops. `react` always plays once, even if the file says
  `"loop": true`, then returns to idle. Any other animation with
  `"loop": false` also plays once and returns to idle.
- Animation names are case-insensitive. Out-of-range `row`, `fps` and `frames`
  values are clamped. Invalid column indices in a `frames` list are skipped.
- A downloaded sheet is capped at **5 MB**, `sprite.json` at 256 KB. A pack
  picked from the phone uses the same limits.
- Only the active pack and the built-in pack are kept; older packs are deleted
  when a new one is installed.

### Built-in placeholder pack

At first run the app draws a 16x16 blob character in code and writes it to
`files/packs/builtin/` as `sheet.png` + `sprite.json` (6 columns x 3 rows,
`scale` 4, so it is 64 dp wide):

- row 0: `idle`, 4 frames, 6 fps, loop
- row 1: `walk`, 6 frames, 10 fps, loop
- row 2: `react`, 4 frames, 10 fps, once

The app works with this pack before any art is loaded. The built-in pack is
always kept in `files/packs/builtin/`; the app does not offer a button to switch
back to it, so keep your own pack close if you want to return to the blob.

### Microsprite sheets

A plain horizontal-grid sheet exported from <https://microsprite.com/editor> fits
the format directly: set `frameWidth`/`frameHeight` to the cell size, give each
row one animation, and count the frames per row.

### Loading a pack from the phone

Tap **Pick pack (sprite.json + sheet.png)**. In the file picker select both
files (or one first, then the other when asked). No broad storage permission is
used: the system picker gives the app one-time read access to the two files.
The pack is validated, copied into the app files dir, and set active. Its default
size (`frameWidth * scale` dp) is applied.

---

## 4. Local API

- Listens on `0.0.0.0:8790` (TCP, HTTP/1.1) while the overlay service runs and
  the **Run the local API** switch is on.
- Every request needs `Authorization: Bearer <key>` **except** `GET /ping`.
- The key is random (40 hex characters), made on first run, and shown in the
  app with a **Copy API key** button.
- Request and response bodies are JSON (`Content-Type: application/json`).
- Errors look like `{"ok":false,"error":"..."}` with a clear HTTP code.

### Getting a curl to the phone (no Wi-Fi setup needed)

```bash
# USB cable, USB debugging on
adb forward tcp:8790 tcp:8790

export KEY='paste the key from the app here'
curl -s http://127.0.0.1:8790/ping
```

`adb forward` makes `127.0.0.1:8790` on the laptop reach port 8790 on the phone.
If the phone and laptop are on the same Wi-Fi and the network allows it, you can
also use the phone's Wi-Fi IP directly: `http://<phone-ip>:8790/...`.

Set a short helper for the examples below:

```bash
API=http://127.0.0.1:8790
AUTH="Authorization: Bearer $KEY"
```

### Endpoints

#### GET /ping (no auth)

```bash
curl -s $API/ping
```

```json
{"ok":true,"app":"sprite-pet","version":"1.3.0"}
```

#### GET /state

Active pack name, source, current animation, sprite position (top-left, in
screen pixels), size, visibility, bubble text.

```bash
curl -s -H "$AUTH" $API/state
```

```json
{
  "ok": true, "app": "sprite-pet", "version": "1.3.0",
  "pack": "builtin-blob", "packSource": "builtin",
  "animation": "idle",
  "x": 745, "y": 1490,
  "sizeDp": 64, "widthPx": 192, "heightPx": 192,
  "visible": true,
  "bubble": "", "bubbleRemainingMs": 0,
  "screen": {"width": 1080, "height": 2400},
  "api": {"running": true, "port": 8790}
}
```

`x` and `y` are the top-left corner of the **sprite** in screen pixels.
`packSource` is `builtin`, `device`, or the URL of the downloaded sheet.

#### POST /anim — `{"name": "..."}`

Switch the animation.

- `idle` — idle animation, wandering resumes (walk pauses).
- `walk` — walk animation in place; wandering stops until another command.
- `react` — play once, then return to idle (wandering resumes).
- Any other name defined in the pack — plays that animation. If it has
  `loop:false` it plays once, then returns to idle.
- If the pack has no `walk` or `react`, the app falls back to idle.

```bash
curl -s -H "$AUTH" -H "Content-Type: application/json" \
  -d '{"name":"walk"}' $API/anim
curl -s -H "$AUTH" -H "Content-Type: application/json" \
  -d '{"name":"react"}' $API/anim
curl -s -H "$AUTH" -H "Content-Type: application/json" \
  -d '{"name":"idle"}' $API/anim
```

```json
{"ok":true,"animation":"walk"}
```

Unknown name: HTTP 400
`{"ok":false,"error":"unknown animation 'dance'","available":["idle","walk","react"]}`

#### POST /say — `{"text": "...", "seconds": 3}`

Show a speech bubble above the sprite for a few seconds.

- `text`: required, 1–200 characters.
- `seconds`: optional, 0.5–60. Default 3.5.

```bash
curl -s -H "$AUTH" -H "Content-Type: application/json" \
  -d '{"text":"hi, I am your sprite"}' $API/say
curl -s -H "$AUTH" -H "Content-Type: application/json" \
  -d '{"text":"on my way","seconds":5}' $API/say
```

```json
{"ok":true,"text":"hi, I am your sprite","seconds":3.5}
```

#### POST /move — `{"x": 400, "y": 900}` or `{"dx": 60, "dy": -40}`

Move the sprite. `x`/`y` are absolute screen pixels (top-left of the sprite);
`dx`/`dy` are relative pixels. Do not mix both forms. Values are clamped so the
sprite and its bubble stay on screen; the reply has the final position.

```bash
curl -s -H "$AUTH" -H "Content-Type: application/json" \
  -d '{"x":540,"y":1200}' $API/move
curl -s -H "$AUTH" -H "Content-Type: application/json" \
  -d '{"dx":80,"dy":0}' $API/move
```

```json
{"ok":true,"x":540,"y":1200}
```

#### POST /size — `{"dp": 96}`

Set the sprite width in dp (16–320). Values outside the range are clamped. The
height follows the frame aspect ratio.

```bash
curl -s -H "$AUTH" -H "Content-Type: application/json" \
  -d '{"dp":96}' $API/size
```

```json
{"ok":true,"sizeDp":96}
```

#### POST /show and POST /hide

Show or hide the overlay. While hidden, the sprite does not wander, but the
service and API keep running.

```bash
curl -s -X POST -H "$AUTH" $API/hide
curl -s -X POST -H "$AUTH" $API/show
```

```json
{"ok":true,"visible":false}
```

#### POST /pack — `{"baseUrl": "..."}` or `{"jsonUrl": "...", "sheetUrl": "..."}`

Download a pack, validate it, set it active, and return its parsed summary.

- `baseUrl`: folder URL. The app downloads `<baseUrl>/sprite.json` and then the
  image named in `image` (or `sheet.png`) from the same folder.
- `jsonUrl` (+ optional `sheetUrl`): direct URLs. If `sheetUrl` is omitted the
  image URL is resolved from `image` relative to `jsonUrl`.
- Limits: sheet 5 MB, JSON 256 KB. Only `http` and `https` are allowed.
  Downloads need a reachable URL: from a phone, `http://127.0.0.1:...` is the
  phone itself, so use the laptop's LAN IP or an `adb reverse` port.

```bash
# folder with sprite.json + sheet.png
curl -s -H "$AUTH" -H "Content-Type: application/json" \
  -d '{"baseUrl":"http://192.168.1.20:8000/packs/hero/"}' $API/pack

# two direct URLs
curl -s -H "$AUTH" -H "Content-Type: application/json" \
  -d '{"jsonUrl":"http://192.168.1.20:8000/hero/sprite.json","sheetUrl":"http://192.168.1.20:8000/hero/sheet.png"}' $API/pack
```

Quick local test with a folder on the laptop (same Wi-Fi):

```bash
# on the laptop, in the folder that holds packs/hero/
python3 -m http.server 8000
```

```json
{
  "ok": true,
  "pack": {
    "name": "hero", "frameWidth": 32, "frameHeight": 32, "scale": 3,
    "sheetWidth": 192, "sheetHeight": 96, "columns": 6, "rows": 3,
    "defaultSizeDp": 96,
    "animations": {
      "idle":  {"row": 0, "frames": 4, "fps": 6, "loop": true},
      "walk":  {"row": 1, "frames": 6, "fps": 10, "loop": true},
      "react": {"row": 2, "frames": 4, "fps": 10, "loop": false}
    }
  },
  "source": "http://192.168.1.20:8000/hero/sheet.png"
}
```

### Error codes

| Code | When |
| --- | --- |
| 400 | Bad JSON, missing or wrong field, unknown animation, bad pack (frame size, image, URLs) |
| 401 | Missing or wrong `Authorization: Bearer <key>` |
| 404 | Unknown path |
| 405 | Wrong method, e.g. `GET /anim` |
| 413 | Request body over 64 KB, or download too large |
| 431 | Request headers too large |
| 500 | Unexpected internal error |
| 502 | Pack download failed (network error, non-2xx answer) |
| 503 | Service is stopping or did not answer in time |

Example 401:

```json
{"ok":false,"error":"unauthorized","hint":"Send header: Authorization: Bearer <api key>"}
```

---

## 5. Cloud relay — drive the phone from anywhere

A cloud agent (for example Bogey) cannot reach `localhost:8790` on the phone.
The relay is a small Cloudflare Worker (`sprite-pet-relay`) with one SQLite
Durable Object. Each agent has its own **agent key** (v1.3.0, section 7); the
phone polls with the **device key**, runs commands with the same overlay code
as the local API, posts the result back and reports its state.

- URL: **<https://sprite-pet-relay.joemobetta.com>** (also `/health` and `/` for
the browser test page)
- Source: [`relay/`](relay/) (`relay/src/index.js`, `relay/setup-page.html`,
  `relay/test/relay.test.mjs`)
- Storage: Durable Object `SpritePetRoom` (SQLite), namespace id
  `3d42d493148d443da3c6fc93b27064de`; queue, command records (last 200+ kept),
  last state and last-seen time per device.
- Note: `sprite-pet-relay.smokeys328.workers.dev` returned Cloudflare error 1042
  because workers.dev routing is off for API-deployed Workers on this account.
  The Worker is published on the `sprite-pet-relay.joemobetta.com` hostname
  instead. (To use the workers.dev URL: Cloudflare dashboard > Workers & Pages >
  `sprite-pet-relay` > Settings > Domains & Routes > enable `workers.dev`.)

### Keys: owner key, agent keys, device key (v1.3.0)

The Worker has two secrets, set as Worker version bindings, plus the agent
registry inside the Durable Object:

| Key | Who uses it | Where it lives |
| --- | --- | --- |
| `AGENT_KEY` = **owner key** | the owner (Joseph) only, on `/admin/*`: create, list, switch on/off and delete agent keys. The owner key is not an agent key and gets 401 on `/agent/*` | **`relay/AGENT_ACCESS.md`** in this repo folder (see below) |
| per-agent **agent keys** (v1.3.0) | agents such as Bogey, one key each, on `/agent/*` (commands, state, latest media). Only the sha256 hash is stored; the plain key is shown once when the agent is created | the agent's own copy of `relay/AGENT_ACCESS.md`; the relay stores only the hash |
| `DEVICE_KEY` | the phone app only (`Authorization: Bearer <device key>` on `/phone/*`, including the phone's own agent switchboard `/phone/agents`) | built into the app as the default for device `android-1` (v1.1.1+) |

Earlier versions used the single `AGENT_KEY` directly on `/agent/*`. That key
is now the **owner key** (admin only). Agent "Bogey" has its own key; see
section 7.

**Zero typing on the phone.** The device key for `android-1` is the built-in
default in `PackStore.DEFAULT_DEVICE_KEY`, so the app opens with the Relay URL,
the device id `android-1` and the Device key field already filled. You can edit
the fields and tap **Save relay settings** at any time to use another device id,
URL or key. (Installing v1.1.1 over v1.0.0 keeps old settings; an empty Device
key field falls back to the built-in key on Save.)

**The access notes are one file.** `relay/AGENT_ACCESS.md` holds the owner key
and the key of agent "Bogey" plus the exact curl examples. It is the one thing
to hand to an agent. Because this
GitHub repo is public, `relay/AGENT_ACCESS.md` is listed in `.gitignore`
(root and `relay/`) and is **never committed**: a public repo would expose the
key to everyone. It stays only in the local project folder (and in the source
archive on the site only up to v1.1.0; newer archives skip it). Keep it out of
chats, commits and public places. To rotate a key, create a new Worker version
with a new `secret_text` binding of the same name, then update
`relay/AGENT_ACCESS.md` (and rebuild the app if you rotate the device key).

Swapping the keys does not work: `/agent/*` only accepts an enabled agent key
(401 for an unknown key, 403 `{"ok":false,"error":"agent disabled"}` when that
agent is switched off), `/admin/*` only the owner key and `/phone/*` only the
device key. The owner key and the device key both get 401 on `/agent/*`.

### Setup on the phone (first connection, no typing)

1. Install the new APK (v1.1.1) from
   <https://sprite-pet-9ydjfp.freebuff.site/>. Settings from v1.0.0 are kept.
2. Open **Sprite Pet** and tap **Open "Appear on top" settings**; turn on
   **Sprite Pet**, then go back.
3. Tap **Start overlay** (the sprite appears and the overlay service runs).
4. In the **Relay (cloud agents)** section, turn on **Connect to the relay**
   and tap **Save relay settings**. Relay URL, device id and device key are
already filled; nothing to type.
5. The status line turns `Relay: connected, last poll HH:MM:SS`. If it shows
   `Relay: error (…)`, check the phone's internet connection.

The relay poller runs inside the overlay service: it starts with the overlay
(when the switch is on), polls every 2 s (uses `pollAfterMs` from the Worker,
backs off to 10 s on errors), posts the state after each command and a
heartbeat every 60 s, and stops when the overlay stops. The local API is
unchanged.

### Worker endpoints

All error replies are JSON: `{"ok":false,"error":"…"}` with a clear HTTP code
(400 bad input, 401 bad key, 403 wrong device, 404 unknown, 405 wrong method,
429 queue full at 50, 500 storage error).

| Method and path | Key | Body / query | Result |
| --- | --- | --- | --- |
| `GET /health` | none | — | `{"ok":true,"service":"sprite-pet-relay"}` |
| `GET /` | none | — | HTML test page (agent key is typed in the page, never stored on the server) |
| `POST /agent/command` | agent | `{deviceId, action, args}` | `{"ok":true,"id":"…","status":"queued"}` |
| `GET /agent/state?deviceId=…` | agent | — | `online`, `lastSeenAt`, `state`, `stateReportedAt`, `pendingCommands` |
| `GET /agent/commands?deviceId=…&limit=20` or `?id=…` | agent | — | recent commands (newest first) with `status` `queued`/`taken`/`done`/`error`, `result` or `error`, timestamps |
| `GET /phone/poll?deviceId=…` | device | — | up to 20 commands, marks them `taken`; includes `pending`, `pollAfterMs` |
| `POST /phone/result` | device | `{deviceId, id, ok, result}` or `{deviceId, id, ok:false, error}` | `status` `done`/`error`; repeats are accepted as `duplicate` |
| `POST /phone/state` | device | `{deviceId, state}` | stores the last state and marks the device seen |
| `GET /admin/agents` | owner | — | `{"ok":true,"agents":[{id, name, enabled, createdAt, lastUsedAt}]}`; never the key or its hash |
| `POST /admin/agents` | owner | `{name}` (1–64 chars) | creates an agent; returns `{ok, id, name, key, note}` with the plain key **once** ("Copy this key now…"). Only the sha256 hash is stored. Max 50 agents |
| `POST /admin/agents/{id}/enabled` | owner | `{enabled: true\|false}` | switches one agent on or off; returns `{ok, id, name, enabled, createdAt, lastUsedAt}` |
| `DELETE /admin/agents/{id}` | owner | — | removes the agent; its key stops working (401) |
| `GET /phone/agents` | device | — | same list as `/admin/agents` (id, name, enabled, createdAt, lastUsedAt; no keys or hashes) for the app's Agents section |
| `POST /phone/agents/{id}/enabled` | device | `{enabled: true\|false}` | switches one agent on or off from the app. The device key cannot create or delete agents (403 / 404) |
| `POST /phone/media` | device | `{deviceId, type, ts?, data}` (`type` = `screen`/`audio`/`camera`, `data` = base64) | keeps only the newest item of each type for that device; `413` with a clear error when over the cap (screen 400,000 B, camera 600,000 B, audio 200,000 B) |
| `GET /agent/latest?deviceId=…&type=screen|audio|camera` | agent | — | newest item: `{ok, type, ts, mime, size, data}`; `404` when that type has no media yet |
| `POST /agent/command` action `chat` | agent | `{deviceId, action:"chat", args:{text, from?:"agent"}}` (`text` 1–1000 chars, `from` must be `agent` if given) | queues the command **and** stores the message as `from:"agent"` in that device's chat history; reply includes `chat:{id, from, text, ts, at}` |
| `GET /agent/chat?deviceId=…&since=…` | agent | `since` = a message `id` or an ISO time / epoch ms; leave it out for the newest 50 | `{ok, deviceId, count, total, messages:[{id, from, text, ts, at}], next}` (oldest first); `next` is the cursor to pass as `since` next time (last returned id, or `since`/`null` when nothing is new); a new id is matched first, else messages with `ts` after the parsed time; unreadable `since` → 400 |
| `POST /phone/chat` | device | `{deviceId, text}` (1–1000 chars) | stores Joseph's reply as `from:"owner"` in that device's chat history; reply `{ok, deviceId, message:{…}}`; an agent or owner key is rejected with 401 |
| `POST /agent/command` action `bubble` | agent | `{deviceId, action:"bubble", args:{width?, height?, textSize?, opacity?, seconds?, position?, dark?}}` | applies the given bubble settings on the phone; every field is optional. Ranges: `width` 120–600 dp, `height` 60–700 dp, `textSize` 11–32 sp, `opacity` 0.3–1, `seconds` 2–120, `position` `top` or `bottom`, `dark` true/false; bad values → 400. Current settings are listed as `bubbleSettings` in `/agent/state` and `/phone/state` |

Chat history is stored per device in the Durable Object (key `chat:<deviceId>`),
capped at **200 messages**; the oldest is dropped when a new one arrives over
the cap. `GET /agent/chat` returns at most the newest 50 when `since` is left
out (use `next` as the next `since` to page forward).

Actions are the same as the local API: `ping`, `state`, `anim {name}`, `say {text, seconds?}`,
`chat {text, from?}`, `bubble {width?, height?, textSize?, opacity?, seconds?, position?, dark?}`,
`move {x?, y?, dx?, dy?}`, `size {dp}`, `show`, `hide`, `pack {baseUrl}` (or `{jsonUrl, sheetUrl}`),
plus the sense actions `look`, `listen {seconds}` and `camera` (section 6).
Validation matches the local API: `say` text 1–200 chars, `chat` text 1–1000 chars,
`seconds` > 0, `anim` name ≤ 64, `move` either x/y or dx/dy, `size` dp > 0, `pack` an http(s) URL.
The local API has the same two additions: `POST /chat {text, from?}` and `POST /bubble {…}`.
The bubble settings itself (defaults: `width`: 220, `height`: 160, `textSize`: 16,
`opacity`: 0.95, `seconds`: 12, `position`: `top`, `dark`: false) are saved in the app
and shown as `bubbleSettings` in `GET /state`, `GET /phone/state` and `GET /agent/state`.

### Curl examples

```bash
RELAY=https://sprite-pet-relay.joemobetta.com
export AGENT_KEY='...'              # agent key: see relay/AGENT_ACCESS.md
DEVICE_KEY='...'                    # device key: built into the app (PackStore.DEFAULT_DEVICE_KEY)
A="Authorization: Bearer $AGENT_KEY"
```

**Make the sprite say something (the one command Bogey runs):**

```bash
curl -s -X POST https://sprite-pet-relay.joemobetta.com/agent/command \
  -H "Authorization: Bearer $AGENT_KEY" \
  -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","action":"say","args":{"text":"Hello from Bogey","seconds":4}}'
```

Reply: `{"ok":true,"id":"<uuid>","status":"queued"}`. Within ~2 s the phone runs
it and shows the bubble; the command's status becomes `done`. `say` stays a
quick one-line bubble; use `chat` for the chat bubble and reply panel.

**Send a chat message to the phone (v1.4.0):**

```bash
curl -s -X POST $RELAY/agent/command \
  -H "$A" -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","action":"chat","args":{"text":"Hi Joseph, did you see this?"}}'
```

Reply: `{"ok":true,"id":"<uuid>","status":"queued","chat":{"id":"<uuid>","from":"agent","text":"Hi Joseph, did you see this?","ts":…,"at":"…"}}`.
The phone shows it in the bubble near the pet (12 s by default) and keeps it
in the chat panel. Tap the bubble on the phone to open the panel and reply.

**Read Joseph's replies (and anything new since your last read):**

```bash
# newest 50 messages (first read, no cursor)
curl -s -H "$A" "$RELAY/agent/chat?deviceId=android-1"
# only what is new since the id that came back as .next
curl -s -H "$A" "$RELAY/agent/chat?deviceId=android-1&since=<next-id>"
# or since an ISO time
curl -s -H "$A" "$RELAY/agent/chat?deviceId=android-1&since=2026-12-26T00:00:00Z"
```

Reply: `{"ok":true,"deviceId":"android-1","count":1,"total":2,"messages":[{"id":"…","from":"owner","text":"Yes, I see it","ts":…,"at":"…"}],"next":"<id>"}`.
Use the returned `next` value as the next `since`.

**Change the bubble from the agent side:**

```bash
curl -s -X POST $RELAY/agent/command -H "$A" -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","action":"bubble","args":{"width":320,"height":240,"textSize":20,"position":"bottom","seconds":20}}'
```

All fields are optional; omit the ones you do not want to change. The phone
applies them at once and they show up as `bubbleSettings` in `/state` and
`/agent/state`.

```bash
# other commands
curl -s -X POST $RELAY/agent/command -H "$A" -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","action":"anim","args":{"name":"react"}}'
curl -s -X POST $RELAY/agent/command -H "$A" -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","action":"move","args":{"dx":80,"dy":0}}'
curl -s -X POST $RELAY/agent/command -H "$A" -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","action":"size","args":{"dp":96}}'
curl -s -X POST $RELAY/agent/command -H "$A" -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","action":"ping"}'

# phone state as the agent sees it (online = polled within 45 s)
curl -s -H "$A" "$RELAY/agent/state?deviceId=android-1"
# recent commands and their status / result
curl -s -H "$A" "$RELAY/agent/commands?deviceId=android-1&limit=10"
curl -s -H "$A" "$RELAY/agent/commands?id=<uuid>"

# what the phone app does (device key)
curl -s -H "Authorization: Bearer $DEVICE_KEY" "$RELAY/phone/poll?deviceId=android-1"
curl -s -X POST $RELAY/phone/result -H "Authorization: Bearer $DEVICE_KEY" \
  -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","id":"<uuid>","ok":true,"result":{"ok":true}}'
```

### Browser test page

Open <https://sprite-pet-relay.joemobetta.com/> on a laptop, paste the agent
key, and press **Say it** / **Play react** / **Get state** / **Recent commands**.
The key stays in the browser (`localStorage`) and is sent as the Bearer header;
the page itself contains no keys. Server-side state is never returned by `/`.

### Worker tests and deploy

```bash
cd relay
node --test test/*.test.mjs    # 20 tests: auth, validation, queue, poll/result, state, media, agents, chat (auth, store, since cursor, cap 200, per-device), bubble settings, errors
```

The tests use an in-memory stand-in for Durable Object storage and call the
Worker's `fetch` directly (`relay/test/relay.test.mjs`). `relay/wrangler.toml`
has the binding layout for a manual `wrangler deploy` (bindings: `RELAY`,
`AGENT_KEY`, `DEVICE_KEY`, `PAGE_HTML`; `new_sqlite_classes = ["SpritePetRoom"]`).
The live Worker is the minified ESM build of `relay/src/index.js` deployed as a
Cloudflare Worker version with those bindings and secret values (kept out of
this repo). `PAGE_HTML` holds `relay/setup-page.html`.

`relay/AGENT_ACCESS.md` (agent key + exact curl example) is gitignored on
purpose: this repo is public, and a committed key would be visible to everyone.
Hand that one file to the agent; never add it to a commit.

---

## 6. Senses (v1.2.0) — eyes, ears, camera

The pet can give an agent senses. All three are **off by default** and each one
has its own toggle in the app and a small button on the overlay (row of three
pills above the sprite: `eye`, `ear`, `cam`). **Nothing is captured while a
toggle is off.** When any sense is on, a red dot shows on the pet, the active
pill is filled, the Senses line in the app shows what is on, and the
notification says `senses on: …`. Turning the overlay off turns every sense off;
senses always start off when the overlay starts.

### The three toggles and the permissions each needs

| Toggle | What it does | Permission / consent it asks for |
| --- | --- | --- |
| **Eye** | Screen capture with `MediaProjection`. Sends small JPEG frames, 1 per second by default (0.5 s, 1 s, 2 s or 5 s in settings; quality Low/Medium/High). Only the latest frame is kept in memory | Android's screen-capture consent pop-up (shown by the app when you turn the toggle on; the consent is kept for the life of the overlay service). If you cancel, the toggle stays off |
| **Ear** | Short audio clips, default 5 s (2–15 s in settings). Encoded as AAC in `.m4a` at 24 kbit/s mono, so a 15 s clip is about 45 KB (well under 100 KB). Source: **Device sound** (`AudioPlaybackCapture`, Android 10+) or **Phone mic** (`AudioRecord`), chosen in the app | `RECORD_AUDIO` (both modes). Device-sound mode also needs the screen-capture consent, because Android ties audio playback capture to `MediaProjection` |
| **Camera** | Rear camera JPEG stills. On request, and at most 1 frame per second while the toggle is on | `CAMERA` |

Overlay buttons: tapping an off button opens the app so it can show the
permission pop-up; tapping an on button turns that sense off at once. In the app
the three switches do the same (switching on starts the permission ask,
switching off stops the sense).

Notes from Android:

- **Apps can block audio capture.** With Device sound, an app can set
  `allowAudioPlaybackCapture = false` (many do, e.g. calls and some streaming
  apps), and then only silence is captured. System sounds and calls are never
  captured. **Mic mode needs the microphone permission and picks up the room**,
  including people talking near the phone.
- Screen capture shows whatever is on the display at that moment, including
  notifications and other apps. Android shows its own screen-cast icon in the
  status bar while the projection is active.
- If the user stops the projection from the status bar, the eye (and Ear in
  device mode) turns off and the toggles reset.

### Android 14+ foreground service fix (v1.4.0)

The overlay service declares `specialUse|mediaProjection|microphone|camera` and
the manifest has `FOREGROUND_SERVICE_MEDIA_PROJECTION`,
`FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_CAMERA`, `RECORD_AUDIO` and
`CAMERA`. Starting a sense now works in the order Android 14+ requires:

1. The visible app screen asks for consent / the runtime permission (the
   overlay pills open the app first).
2. `SpriteService.enableSense` raises the foreground service type first
   (`startForeground` with `mediaProjection`, plus `microphone` and/or `camera`
   as needed) and only then calls `getMediaProjection` / `AudioRecord` / the
   camera. That removes the old `Media projections require a foreground service
   of type ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` failure.
   Turning a sense off stops the projection first, then drops the type.
3. Every failure shows a plain line on screen (in the app under the Senses
   heading and as a bubble over the pet), not only a toast: `Eye needs screen
   permission`, `Ear needs mic permission`, `Camera needs camera permission`,
   `Camera can only start from the app screen`, `Camera can only start while
   the phone is unlocked`, `Camera is busy in another app`, `Ear could not
   record audio: this app may block audio capture. Try Phone mic as the ear
   source.`, `No audio was captured; ...`, `Screen capture could not start`.

Known Android limits, handled with those messages and no crash: a screen
consent token works once (starting again asks for consent again); microphone
and camera foreground services only start while an app screen is visible; the
camera fails while the phone is locked or another app holds it; some apps block
audio capture (use Phone mic as the source).

### What stays private

Nothing is captured while a toggle is off. While it is on, only the newest item
of each type is kept on the relay (one screen frame, one camera frame, one audio
clip per device; older ones are overwritten), and the phone keeps only the
latest screen/camera frame in memory. The relay is protected by the agent key
and the device key; the local API is unchanged and still has no sense endpoints.

### Sense endpoints on the relay

Same keys, same `deviceId` and the same command flow as section 5. When a sense
is off, the command comes back with `{"ok":false,"error":"eye is off"}` (or
`"ear is off"`, `"camera is off"`).

| Method and path | Key | Body / query | Result |
| --- | --- | --- | --- |
| `POST /agent/command` action `look` | agent | `{deviceId, action:"look"}` | queues a command; the phone takes one screen frame now and answers with `result.mediaType:"screen"`, `ts`, `mime`, `size`, `mediaId` |
| `POST /agent/command` action `listen` | agent | `{deviceId, action:"listen", args:{seconds?}}` (2–15, default from app settings = 5) | queues a command; the phone records, encodes and answers with `result.mediaType:"audio"`, `ts`, `mime:"audio/mp4"`, `size`, `mediaId` |
| `POST /agent/command` action `camera` | agent | `{deviceId, action:"camera"}` | queues a command; the phone takes a rear camera JPEG (at most 1 per second) and answers with `result.mediaType:"camera"`, `ts`, `mime`, `size`, `mediaId` |
| `GET /agent/commands?id=<uuid>` | agent | — | the command; if its result has `mediaType` and `ts` and that is still the newest item of that type, `result.media` is attached: `{type, ts, mime, size, data}` (base64) |
| `GET /agent/latest?deviceId=…&type=screen|audio|camera` | agent | — | newest item for that type: `{ok, deviceId, type, ts, mime, size, data}` (base64), or `404` `{"ok":false,"error":"no screen media yet"}` when none has arrived |
| `POST /phone/media` | device | `{deviceId, type, ts?, data}` (`type` = `screen`/`audio`/`camera`, `data` = base64) | `200` `{ok, deviceId, type, ts, mime, size}`; stores only the newest item of that type for that device |

Size caps (decoded bytes): screen JPEG 400,000, camera JPEG 600,000, audio
200,000. Anything larger is rejected with `413` and a clear error, for example
`{"ok":false,"error":"media too large: camera max 600000 (got 600001)"}`, and the
previous newest item is kept. Media is stored in the same Durable Object; there
is one `media:<deviceId>:<type>` record per type per device.

While the Eye toggle is on, the phone uploads a fresh screen frame to
`POST /phone/media` at the chosen rate (default 1 per second), even without a
command, so `/agent/latest?...&type=screen` is always current. The Camera toggle
does the same at most once per second. Audio is only sent when a `listen`
command runs.

### Curl examples for the senses

```bash
RELAY=https://sprite-pet-relay.joemobetta.com
export AGENT_KEY='...'     # see relay/AGENT_ACCESS.md
A="Authorization: Bearer $AGENT_KEY"
```

**See the screen (one picture now):**

```bash
# 1. ask for a screen frame
curl -s -X POST $RELAY/agent/command -H "$A" -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","action":"look"}'
# -> {"ok":true,"id":"<uuid>","status":"queued"}

# 2. wait ~2-3 s, then read the newest screen frame (base64 JPEG in .data)
curl -s -H "$A" "$RELAY/agent/latest?deviceId=android-1&type=screen" > screen.json
# or fetch the command and its attached media together:
curl -s -H "$A" "$RELAY/agent/commands?id=<uuid>"
# save the picture:  python3 -c "import json,base64;open('screen.jpg','wb').write(base64.b64decode(json.load(open('screen.json'))['data']))"
```

**Hear 5 seconds:**

```bash
# 1. ask for a 5 s clip (omit args.seconds to use the app's default, 5 s)
curl -s -X POST $RELAY/agent/command -H "$A" -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","action":"listen","args":{"seconds":5}}'
# -> {"ok":true,"id":"<uuid>","status":"queued"}

# 2. after ~7 s (5 s record + encode + upload), read the newest clip (.m4a)
curl -s -H "$A" "$RELAY/agent/latest?deviceId=android-1&type=audio" > clip.json
# save it:  python3 -c "import json,base64;open('clip.m4a','wb').write(base64.b64decode(json.load(open('clip.json'))['data']))"
```

**Take a camera picture:**

```bash
curl -s -X POST $RELAY/agent/command -H "$A" -H "Content-Type: application/json" \
  -d '{"deviceId":"android-1","action":"camera"}'
# after ~2 s:
curl -s -H "$A" "$RELAY/agent/latest?deviceId=android-1&type=camera" > cam.json
# save it:  python3 -c "import json,base64;open('cam.jpg','wb').write(base64.b64decode(json.load(open('cam.json'))['data']))"
```

The app state (`GET /state` and `GET /agent/state`) also reports the senses:
`"senses":{"eye":false,"ear":false,"camera":false,"anyOn":false,"audioMode":"device","earSeconds":5,"eyeIntervalMs":1000,"jpegQuality":60}`.

### What to tap on the phone to turn senses on

1. With the overlay running and the relay connected, tap the **eye**, **ear** or
   **cam** pill above the pet (or use the **Senses** switches in the app). The
   app opens and shows the matching permission pop-up: screen capture consent
   for Eye (and for Ear in Device sound mode), microphone permission for Ear,
   camera permission for Camera.
2. Allow it. The pill fills, a red dot appears on the pet, and the Senses line
   shows the active senses.
3. To stop, tap the filled pill again (or switch it off in the app). The red
   dot goes away when no sense is on.

Worker unit tests for the media side: `cd relay && node --test test/*.test.mjs`
covers media auth (missing, wrong, swapped keys), the size caps with `413`,
newest wins per type and per device, `404` when empty, the sense actions and the
media attached to `GET /agent/commands?id=`.

---

## 7. Agents: one key per agent (v1.3.0) — switch one off without touching the others

The relay keeps a small **agent registry** in its Durable Object. Each agent
has an id, a display name, the **sha256 hash of its key**, an `enabled` flag,
`createdAt` and `lastUsedAt`. The relay stores hashes only: the plain key is
returned once when the agent is created and never again (not in lists, not in
logs). Many agents can use the relay at the same time, each with its own key.

- **Owner key** (`AGENT_KEY` binding, value in `relay/AGENT_ACCESS.md`): admin
  only. `POST /admin/agents` creates an agent, `GET /admin/agents` lists them,
  `POST /admin/agents/{id}/enabled` switches one on or off, `DELETE
  /admin/agents/{id}` removes it.
- **Agent key** (`spk_agent_…`, one per agent): used on every `/agent/*` route
  (`command`, `state`, `commands`, `latest`) and on the browser test page.
  Every `/agent/*` call hashes the bearer key and looks it up in the registry:
  - good key and agent enabled → the call works and `lastUsedAt` is updated;
  - unknown key (or no key, or the owner/device key) → `401`
    `{"ok":false,"error":"unknown agent key"}`;
  - agent switched off → `403` `{"ok":false,"error":"agent disabled"}`.
- **Device key**: unchanged for `/phone/*`, plus the phone view below.

**What happens when an agent is switched off:** its key is refused at once on
every `/agent/*` route with `403 {"ok":false,"error":"agent disabled"}`; other
agents and the phone keep working, and switching it back on makes the same key
work again (a deleted agent's key stays dead with `401`).

### Make a key for an agent (owner key, exact curl)

```bash
OWNER_KEY='...'      # owner key: env.AGENT_KEY, in relay/AGENT_ACCESS.md
curl -s -X POST https://sprite-pet-relay.joemobetta.com/admin/agents \
  -H "Authorization: Bearer $OWNER_KEY" \
  -H "Content-Type: application/json" \
  -d '{"name":"Bogey"}'
```

Reply (the only time the key is shown):

```json
{"ok":true,"id":"<uuid>","name":"Bogey","key":"spk_agent_<48 hex>","note":"Copy this key now: it is shown only once, the relay stores only its hash."}
```

Give the agent its `key` once (it goes in the agent's own notes, never in this
repo, the site or the APK). To make a key for another agent, call the same curl
with another name (for example `{"name":"Scout"}`).

Other owner calls:

```bash
# list agents (name, enabled, createdAt, lastUsedAt; no keys, no hashes)
curl -s -H "Authorization: Bearer $OWNER_KEY" https://sprite-pet-relay.joemobetta.com/admin/agents
# switch one agent off / on
curl -s -X POST https://sprite-pet-relay.joemobetta.com/admin/agents/<id>/enabled \
  -H "Authorization: Bearer $OWNER_KEY" -H "Content-Type: application/json" -d '{"enabled":false}'
# remove an agent for good
curl -s -X DELETE https://sprite-pet-relay.joemobetta.com/admin/agents/<id> \
  -H "Authorization: Bearer $OWNER_KEY"
```

### Switch an agent off on the phone (the 3 taps)

The app v1.3.0 has a new **Agents** section. It uses only the device key, shows
no keys, and needs no typing.

1. Open **Sprite Pet** and scroll to **Agents (keys for cloud agents)** (the
   list loads when the app opens; **Refresh agents** reloads it).
2. Find the agent (name, and "last seen 3 min ago" or "never used") and tap its
   **switch** to turn it off. A toast says "Bogey is now off"; the list reloads.
3. That is it: that agent's key is refused at once on the relay, and the other
   agents keep working. Tap the switch again to turn it back on.

The same switchboard is available with the device key:

```bash
DEVICE_KEY='...'     # built into the app (PackStore.DEFAULT_DEVICE_KEY)
# the phone view of the list
curl -s -H "Authorization: Bearer $DEVICE_KEY" https://sprite-pet-relay.joemobetta.com/phone/agents
# switch one agent on or off
curl -s -X POST https://sprite-pet-relay.joemobetta.com/phone/agents/<id>/enabled \
  -H "Authorization: Bearer $DEVICE_KEY" -H "Content-Type: application/json" -d '{"enabled":false}'
```

The device key cannot create or delete agents: `POST /phone/agents` and
`DELETE /phone/agents/{id}` return `403`. Only the owner key can do that.

Agent "Bogey" already exists on the live relay (enabled, with its own key in
`relay/AGENT_ACCESS.md`); the old master key in that file is now the owner key
and no longer works on `/agent/*`.

Worker tests for the registry: `cd relay && node --test test/*.test.mjs`
(17 tests) covers create, list, a good key working, 401 for unknown keys and
the owner/device keys on `/agent/*`, 403 `agent disabled` on every route, other
agents unaffected, `lastUsedAt` updating only on successful calls, the hash-only
storage and secret-free lists, the phone list and toggle, the device key being
refused for create/delete, and delete.

---

## 8. Test on the phone

1. Install the APK and open the app. The status card shows
   **Appear on top: granted** after you allow it.
2. Tap **Start overlay**. The blue blob shows on top of the home screen and
   other apps. The notification shows "Sprite Pet" with **Stop**.
3. Watch it for a few seconds: it pauses (idle), then walks left or right for a
   short while, then pauses again.
4. Drag it with a finger: it follows and stays on screen.
5. Tap it: it plays the jump reaction once, then goes back to idle.
6. Tap **Say "hi"**: a speech bubble shows above it for a few seconds.
7. **Play react**, **Move left**, **Move right**, and the size slider: the sprite
   reacts, moves, and changes size live.
8. Open another app (for example Settings or Chrome). The sprite stays on top
   and touches in the other app still work.
9. Tap **Stop** on the notification. The sprite disappears and the status shows
   **Overlay service: stopped**.
10. API test from the laptop:

```bash
adb forward tcp:8790 tcp:8790
API=http://127.0.0.1:8790
KEY='<key from the app>'
AUTH="Authorization: Bearer $KEY"

curl -s $API/ping
curl -s -H "$AUTH" $API/state
curl -s -H "$AUTH" -H "Content-Type: application/json" -d '{"text":"hello from the laptop"}' $API/say
curl -s -H "$AUTH" -H "Content-Type: application/json" -d '{"name":"react"}' $API/anim
curl -s -H "$AUTH" -H "Content-Type: application/json" -d '{"x":300,"y":900}' $API/move
curl -s -H "$AUTH" -H "Content-Type: application/json" -d '{"dp":110}' $API/size
curl -s -X POST -H "$AUTH" $API/hide
curl -s -X POST -H "$AUTH" $API/show
# without a key: must return 401
curl -s -i $API/state
```

11. Pack test: serve a folder with `sprite.json` + `sheet.png`, then
    `POST /pack` with `baseUrl` (see above). The sprite switches to the new
    pack and the app shows the new pack name. You can also test the phone file
    picker with **Pick pack**.
12. Chat bubble (v1.4.0): with the relay connected, send a chat message from
    the laptop (`action:"chat"`, section 5). It appears in a rounded bubble
    near the pet and stays for 12 s by default; each new message resets the
    timer and the newest message is at the bottom.
13. Tap the bubble over the pet, or double-tap the pet, to open the chat panel
    over the overlay. It shows the last 50 messages, agent on the
    left and you on the right, 16 sp dark text on light bubbles, a text field
    and **Send** at the bottom, an X at the top right, and `relay on` or
    `relay off` under the title. Tap X (or Back) to close it.
14. Type a reply and tap **Send**. With the relay on, the relay stores it as
    `from:"owner"`; read it from the laptop with `GET /agent/chat?deviceId=android-1`.
15. Relay off: turn off "Connect to the relay" in the app (or stop the
    overlay) and open the panel: the line says `relay off`, messages still show
    and stay on the phone, and replies reach the agent only when the relay is
    on again.
16. Bubble settings: send `action:"bubble"` (for example
    `{"width":320,"height":240,"textSize":20,"position":"bottom"}`); the bubble
    changes at once and `bubbleSettings` in `/state` shows the new values.
17. Senses (v1.4.0 fix): open the app, switch **Eye** on and allow the consent
    pop-up. The eye pill fills and the agent can read
    `GET /agent/latest?deviceId=android-1&type=screen`. Then **Ear** (Device
    sound asks for screen consent and mic; Phone mic asks for mic only) and
    **Camera** (allow the camera permission while the phone is unlocked).
    `listen` should return an `.m4a` clip and `camera` a JPEG. If a permission
    is denied, the plain message stays under the Senses heading and also shows
    as a bubble over the pet.
18. Pet taps (v1.4.1): with the overlay running, single-tap the pet. It plays
    the `react` animation and shows a short reply bubble for about 4.5 s. This
    works with the relay off. Double-tap the pet: the chat panel opens with the
    text field focused. Type a message and tap **Send**; it goes through the
    same path as the panel (chat history, relay when on). A drag still moves
    the pet and does not count as a tap.

---

## 9. Build from source

Requirements: JDK 17, Android SDK (platform 35, build-tools 35.0.0), Gradle 8.9
(the repo has no Gradle wrapper; use Gradle 8.9 or Android Studio).

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
gradle assembleDebug
# result: app/build/outputs/apk/debug/app-debug.apk
cp app/build/outputs/apk/debug/app-debug.apk dist/sprite-pet-debug.apk
```

Command-line tools + SDK used for the shipped APK (installed in the user's home,
not in the repo):

```bash
sdkmanager "platforms;android-35" "build-tools;35.0.0" "platform-tools"
```

Project layout:

```
app/src/main/AndroidManifest.xml
app/src/main/java/com/mobetta/spritepet/
  MainActivity.kt    single-screen UI, SAF pack picker, relay settings, sense errors
  SpriteService.kt   foreground service, overlay window, wandering, API actions, chat, relay loop
  PetView.kt         sprite + speech/chat bubble drawing, nearest-neighbour, frame clock, touch
  ChatPanel.kt       chat window over the overlay, local chat history (cap 200)
  SpritePack.kt      sprite.json parser + animation fallbacks
  PackStore.kt       pack storage in files dir, active pack, prefs, API key, relay settings
  BuiltinArt.kt      placeholder 16x16 blob sheet drawn in code
  SpriteServer.kt    ServerSocket HTTP server, auth, routing, POST /pack
  PackDownloader.kt  pack download shared by the local API and the relay client
  RelayClient.kt     relay poller: poll, run command, post result, report state
app/src/main/res/layout/activity_main.xml
dist/sprite-pet-debug.apk        built debug APK (v1.4.1)
  relay/
  AGENT_ACCESS.md    agent key + curl example (gitignored, never committed)
  src/index.js       Cloudflare Worker + Durable Object SpritePetRoom
  setup-page.html    HTML test page (served from the PAGE_HTML binding)
  test/relay.test.mjs  node:test unit tests
  wrangler.toml      binding layout for manual deploys
site/                download page + APK deployment on Freebuff Sites
```

---

## 10. Known limits (v1.4.1)

- This build was compiled and its APK signature was checked, but it has not
  been run on a physical phone in this environment. Steps 1–11 above are the
  on-device check.
- The overlay position uses raw screen pixels including the status bar area
  (`FLAG_LAYOUT_IN_SCREEN`). Clamping always keeps the sprite and bubble on
  screen, but exact `y` values can differ slightly between devices.
- Wi-Fi access to port 8790 depends on the router/phone firewall. `adb forward`
  always works over USB and is the recommended way to reach the API.
- A debug-signed APK is fine for personal use. It cannot be updated over a
  Play Store build, and Play Protect warns on sideload.
- Relay polling runs only while the overlay service is alive; if One UI stops
  the service, the phone goes offline on the relay (`online:false` after 45 s)
  until the overlay is started again. Battery saver / background limits apply as
  for the overlay itself.
- The relay Worker code lives in `relay/`; the repo is the source of truth.
  The agent key is only in the gitignored `relay/AGENT_ACCESS.md`. The built-in
device key default is compiled into the public APK/source for device
  `android-1`; it only lets a client poll and report for that device, so rotate
  it with a new Worker secret and a new app build if that is not acceptable.
  Deploying a new Worker version needs a Cloudflare API credential (not needed
  for normal use).
- The relay keeps command history without automatic pruning; use it for a
  personal device, not as a public queue service.
- The v1.1.0 source archive on the site predates this rule: it has no keys
  (`AGENT_ACCESS.md` was written after it); v1.1.1+ archives skip the file.
- The Agents section (v1.3.0) was compiled into the APK but has not been run on
  a real phone here. Its two relay calls (`GET /phone/agents`, `POST
  /phone/agents/{id}/enabled`) were tested live with curl, and the Workers
  tests cover the same routes.
- The agent registry keeps at most 50 agents. `lastUsedAt` is written on every
  successful `/agent/*` call; the list is read from the Durable Object each
  time (fine for a personal relay with a handful of agents).
- The owner key is the Worker secret `AGENT_KEY`; rotate it with a new Worker
  version and a new `secret_text` binding, then update
  `relay/AGENT_ACCESS.md`. Agent keys cannot be rotated in place: make a new
  agent and delete the old one.
- Senses (v1.4.0 fix) were compiled into the APK; the new foreground-type
  ordering and plain error messages have not been run on a real Android 14+
  phone in this environment. That on-device check is step 17 above.
  `POST /phone/media`, `GET /agent/latest` and the sense actions were tested
  live with curl.
- Chat (v1.4.0): the relay chat endpoints (`chat` command, `GET /agent/chat`,
  `POST /phone/chat`, cap 200, since cursor, per-device history) and the
  `bubble` action were tested live with curl and covered by 20 Worker tests.
  The overlay bubble, chat panel, local history and `bubble` settings were
  compiled into the APK but have not been run on a phone here: steps 12–16
  above are the on-device check.
- A chat message sent by the agent stays on the relay (per-device history,
  cap 200) and on the phone (`files/chat_history.json`, cap 200); the bubble
  shows the newest up to 3 messages and the panel shows the last 50. While the
  relay is off the panel shows `relay off`, replies are kept on the phone only
  and are not sent to the relay later.
- Pet taps (v1.4.1): single tap (react + short reply bubble) and double tap
  (open chat panel with text field) were compiled into the APK but have not
  been run on a real phone here. Step 18 above is the on-device check.
- Screen capture, audio capture and camera run while the overlay service is
  alive and the toggle is on; Android may stop a sense (and flip its toggle off)
  if the permission is revoked or the projection is stopped from the status bar.
- Screen/camera frames are JPEG at up to 640 px wide (camera up to 640 px
  chosen from the camera's JPEG sizes); text in small UI may be hard to read.
  Raise image quality in the app if needed.
