#!/usr/bin/env python3
import json
import math
import re
import signal
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


CAN_IFACE = "can0"
CAN_IDS = {"124", "13F"}
HOST = "0.0.0.0"
PORT = 8080

state = {
    "rpm": 0,
    "raw": None,
    "frame": None,
    "raw_frames": {},
    "frames": {},
    "candidates": [],
    "age_ms": None,
    "seen": False,
    "updated_at": 0.0,
    "decode": "0x124/0x13F byte1-2 big-endian /4",
}
lock = threading.Lock()
stop_event = threading.Event()


HTML = r"""<!doctype html>
<html lang="ja">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>CAN RPM Tachometer</title>
<style>
:root {
  color-scheme: dark;
  --bg0: #06070a;
  --bg1: #111827;
  --cyan: #46f1ff;
  --green: #7dff8a;
  --amber: #ffd166;
  --red: #ff3b5c;
  --muted: #8190a8;
}
* { box-sizing: border-box; }
body {
  margin: 0;
  min-height: 100vh;
  display: grid;
  place-items: center;
  background:
    radial-gradient(circle at 50% 25%, rgba(70, 241, 255, .16), transparent 34rem),
    radial-gradient(circle at 70% 70%, rgba(255, 59, 92, .12), transparent 26rem),
    linear-gradient(145deg, var(--bg0), var(--bg1));
  font-family: Inter, ui-sans-serif, system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
  color: #f8fbff;
}
.dash {
  width: min(94vw, 920px);
  padding: clamp(18px, 4vw, 42px);
  border: 1px solid rgba(255,255,255,.11);
  border-radius: 36px;
  background: linear-gradient(150deg, rgba(255,255,255,.11), rgba(255,255,255,.035));
  box-shadow: 0 24px 80px rgba(0,0,0,.55), inset 0 1px 0 rgba(255,255,255,.18);
  backdrop-filter: blur(18px);
}
.topbar {
  display: flex;
  justify-content: space-between;
  gap: 16px;
  align-items: flex-start;
  margin-bottom: 12px;
}
.kicker { color: var(--cyan); font-weight: 800; letter-spacing: .22em; font-size: 12px; }
h1 { margin: 6px 0 0; font-size: clamp(28px, 5vw, 54px); line-height: .95; }
.status {
  min-width: 130px;
  text-align: right;
  color: var(--muted);
  font-weight: 700;
}
.dot {
  display: inline-block;
  width: 10px;
  height: 10px;
  margin-right: 8px;
  border-radius: 99px;
  background: var(--red);
  box-shadow: 0 0 16px var(--red);
}
.dot.live { background: var(--green); box-shadow: 0 0 18px var(--green); }
.gauge-wrap { position: relative; aspect-ratio: 1.55 / 1; }
svg { width: 100%; height: 100%; overflow: visible; }
.tick { stroke: rgba(255,255,255,.3); stroke-width: 2; stroke-linecap: round; }
.tick.major { stroke: rgba(255,255,255,.72); stroke-width: 4; }
.label { fill: #d7e3f7; font-size: 15px; font-weight: 800; text-anchor: middle; }
.arc-bg { fill: none; stroke: rgba(255,255,255,.11); stroke-width: 28; stroke-linecap: round; }
.arc-live { fill: none; stroke-width: 28; stroke-linecap: round; filter: drop-shadow(0 0 14px rgba(70,241,255,.65)); }
.needle {
  transform-origin: 300px 300px;
  transition: transform 180ms cubic-bezier(.2,.8,.2,1);
  filter: drop-shadow(0 0 12px rgba(255, 59, 92, .75));
}
.hub { filter: drop-shadow(0 0 22px rgba(70,241,255,.45)); }
.readout {
  position: absolute;
  left: 50%;
  bottom: 4%;
  transform: translateX(-50%);
  text-align: center;
}
.rpm {
  font-variant-numeric: tabular-nums;
  font-size: clamp(56px, 12vw, 118px);
  font-weight: 950;
  line-height: .86;
  letter-spacing: -.06em;
  text-shadow: 0 0 34px rgba(70,241,255,.36);
}
.unit { color: var(--muted); font-weight: 900; letter-spacing: .26em; margin-top: 8px; }
.meta {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 12px;
  margin-top: 18px;
}
.candidates {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(168px, 1fr));
  gap: 10px;
  margin-top: 14px;
}
.card {
  border-radius: 18px;
  padding: 14px 16px;
  background: rgba(0,0,0,.24);
  border: 1px solid rgba(255,255,255,.09);
}
.card b { display: block; color: var(--muted); font-size: 11px; letter-spacing: .14em; margin-bottom: 7px; }
.card span { font-weight: 850; font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.card code { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 13px; color: #f8fbff; }
.candidate {
  position: relative;
  min-height: 84px;
  border-radius: 16px;
  border: 1px solid rgba(255,255,255,.09);
  background: rgba(0,0,0,.22);
  color: #f8fbff;
  text-align: left;
  padding: 12px;
  overflow: hidden;
  cursor: pointer;
}
.candidate::before {
  content: "";
  position: absolute;
  inset: auto 0 0 0;
  height: var(--bar, 0%);
  background: linear-gradient(0deg, rgba(70,241,255,.32), rgba(125,255,138,.18));
  pointer-events: none;
}
.candidate.active {
  border-color: rgba(70,241,255,.9);
  box-shadow: 0 0 24px rgba(70,241,255,.18), inset 0 0 0 1px rgba(70,241,255,.35);
}
.candidate.hot::before { background: linear-gradient(0deg, rgba(255,59,92,.36), rgba(255,209,102,.18)); }
.candidate small, .candidate strong { position: relative; display: block; }
.candidate small { color: var(--muted); font-weight: 850; letter-spacing: .08em; }
.candidate strong { margin-top: 8px; font-size: 24px; font-variant-numeric: tabular-nums; }
@media (max-width: 720px) {
  .topbar { align-items: stretch; flex-direction: column; }
  .status { text-align: left; }
  .meta { grid-template-columns: 1fr; }
  .dash { border-radius: 24px; }
}
</style>
</head>
<body>
<main class="dash">
  <div class="topbar">
    <div><div class="kicker">CAN0 / ID 0x124 + 0x13F</div><h1>RPM Tachometer</h1></div>
    <div class="status"><span id="dot" class="dot"></span><span id="status">WAITING</span></div>
  </div>
  <section class="gauge-wrap">
    <svg viewBox="0 0 600 390" role="img" aria-label="RPM tachometer">
      <defs>
        <linearGradient id="arcGrad" x1="0%" y1="0%" x2="100%" y2="0%">
          <stop offset="0%" stop-color="#46f1ff" />
          <stop offset="58%" stop-color="#7dff8a" />
          <stop offset="78%" stop-color="#ffd166" />
          <stop offset="100%" stop-color="#ff3b5c" />
        </linearGradient>
      </defs>
      <path id="arcBg" class="arc-bg" />
      <path id="arcLive" class="arc-live" stroke="url(#arcGrad)" />
      <g id="ticks"></g>
      <g id="needle" class="needle">
        <path d="M300 300 L292 294 L300 78 L308 294 Z" fill="#ff3b5c" />
        <path d="M300 300 L297 294 L300 86 L303 294 Z" fill="#fff" opacity=".8" />
      </g>
      <circle class="hub" cx="300" cy="300" r="31" fill="#071018" stroke="#46f1ff" stroke-width="5" />
      <circle cx="300" cy="300" r="10" fill="#f8fbff" />
    </svg>
    <div class="readout"><div id="rpm" class="rpm">0</div><div class="unit">RPM</div></div>
  </section>
  <section class="meta">
    <div class="card"><b>RAW</b><span id="raw">--</span></div>
    <div class="card"><b>FRAMES</b><span id="frame">--</span></div>
    <div class="card"><b>SELECTED</b><span id="selected">124 b1-2 BE /4</span></div>
  </section>
  <section id="candidates" class="candidates"></section>
</main>
<script>
const maxRpm = 8000;
const start = -130;
const sweep = 260;
const cx = 300, cy = 300, r = 220;
const polar = (deg, radius = r) => {
  const a = (deg - 90) * Math.PI / 180;
  return [cx + radius * Math.cos(a), cy + radius * Math.sin(a)];
};
const arcPath = (from, to, radius = r) => {
  const [x1, y1] = polar(from, radius), [x2, y2] = polar(to, radius);
  const large = Math.abs(to - from) > 180 ? 1 : 0;
  return `M ${x1} ${y1} A ${radius} ${radius} 0 ${large} 1 ${x2} ${y2}`;
};
document.getElementById('arcBg').setAttribute('d', arcPath(start, start + sweep));
document.getElementById('arcLive').setAttribute('d', arcPath(start, start));
const ticks = document.getElementById('ticks');
for (let i = 0; i <= 40; i++) {
  const rpm = i * 200;
  const deg = start + (rpm / maxRpm) * sweep;
  const major = rpm % 1000 === 0;
  const [x1, y1] = polar(deg, major ? 186 : 199);
  const [x2, y2] = polar(deg, 220);
  const line = document.createElementNS('http://www.w3.org/2000/svg', 'line');
  line.setAttribute('x1', x1); line.setAttribute('y1', y1);
  line.setAttribute('x2', x2); line.setAttribute('y2', y2);
  line.setAttribute('class', major ? 'tick major' : 'tick');
  ticks.appendChild(line);
  if (major) {
    const [tx, ty] = polar(deg, 160);
    const text = document.createElementNS('http://www.w3.org/2000/svg', 'text');
    text.setAttribute('x', tx); text.setAttribute('y', ty + 5);
    text.setAttribute('class', 'label');
    text.textContent = rpm / 1000;
    ticks.appendChild(text);
  }
}
let shown = 0;
let selected = '124 b1-2 BE /4';
function update(data) {
  const match = (data.candidates || []).find(c => c.name === selected) || (data.candidates || [])[0];
  const rpm = Math.max(0, Math.min(maxRpm, Number((match && match.rpm) || data.rpm || 0)));
  shown = shown + (rpm - shown) * 0.38;
  const deg = start + (shown / maxRpm) * sweep;
  document.getElementById('needle').style.transform = `rotate(${deg}deg)`;
  document.getElementById('arcLive').setAttribute('d', arcPath(start, deg));
  document.getElementById('rpm').textContent = Math.round(shown).toLocaleString('en-US');
  document.getElementById('raw').textContent = data.raw ?? '--';
  const frames = data.frames || {};
  document.getElementById('frame').innerHTML = Object.keys(frames).sort().map(id => `<code>${id}: ${frames[id]}</code>`).join('<br>') || '--';
  document.getElementById('selected').textContent = match ? match.name : selected;
  const live = data.seen && (data.age_ms ?? 9999) < 900;
  document.getElementById('dot').classList.toggle('live', live);
  document.getElementById('status').textContent = live ? 'LIVE' : 'STALE';
  renderCandidates(data.candidates || []);
}
function renderCandidates(cands) {
  const root = document.getElementById('candidates');
  const existing = new Map([...root.children].map(el => [el.dataset.name, el]));
  for (const cand of cands) {
    let el = existing.get(cand.name);
    if (!el) {
      el = document.createElement('button');
      el.className = 'candidate';
      el.type = 'button';
      el.dataset.name = cand.name;
      el.innerHTML = '<small></small><strong></strong>';
      el.onclick = () => { selected = cand.name; update({candidates: cands, seen: true, age_ms: 0}); };
      root.appendChild(el);
    }
    el.querySelector('small').textContent = `${cand.name} · raw ${cand.raw}`;
    el.querySelector('strong').textContent = `${Math.round(cand.rpm).toLocaleString('en-US')} rpm`;
    el.style.setProperty('--bar', `${Math.min(100, Math.max(0, cand.rpm / maxRpm * 100))}%`);
    el.classList.toggle('active', cand.name === selected);
    el.classList.toggle('hot', cand.rpm >= 5000);
    existing.delete(cand.name);
  }
  for (const el of existing.values()) el.remove();
}
const es = new EventSource('/events');
es.onmessage = (ev) => update(JSON.parse(ev.data));
setInterval(() => fetch('/api/rpm').then(r => r.json()).then(update).catch(() => {}), 1500);
</script>
</body>
</html>
"""


def decode_all_candidates(frames):
    candidates = []
    for can_id in ("124", "13F"):
        if can_id not in frames:
            continue
        data = frames[can_id]
        raw = (data[1] << 8) | data[2]
        candidates.append(
            {
                "name": f"{can_id} b1-2 BE /4",
                "rpm": raw / 4,
                "raw": f"0x{raw:04X}",
            }
        )
    return candidates


def candump_reader():
    pattern = re.compile(r"can\d+\s+([0-9A-Fa-f]{3})\s+\[(\d+)\]\s+((?:[0-9A-Fa-f]{2}\s*){1,8})")
    while not stop_event.is_set():
        proc = subprocess.Popen(
            ["candump", "-tz", CAN_IFACE],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            bufsize=1,
        )
        try:
            assert proc.stdout is not None
            for line in proc.stdout:
                if stop_event.is_set():
                    break
                match = pattern.search(line)
                if not match:
                    continue
                can_id = match.group(1).upper()
                if can_id not in CAN_IDS:
                    continue
                dlc = int(match.group(2))
                data = [int(x, 16) for x in match.group(3).split()[:dlc]]
                with lock:
                    frames = dict(state["raw_frames"])
                    frames[can_id] = data
                candidates = decode_all_candidates(frames)
                preferred = next((c for c in candidates if c["name"] == "124 b1-2 BE /4"), None)
                default = preferred or candidates[0]
                with lock:
                    state.update(
                        rpm=default["rpm"],
                        raw=default["raw"],
                        frame=f"{can_id}: " + " ".join(f"{x:02X}" for x in data),
                        raw_frames=frames,
                        frames={k: " ".join(f"{x:02X}" for x in v) for k, v in frames.items()},
                        candidates=candidates,
                        seen=True,
                        updated_at=time.time(),
                    )
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=1)
            except subprocess.TimeoutExpired:
                proc.kill()
        if not stop_event.is_set():
            time.sleep(0.5)


def snapshot():
    with lock:
        data = dict(state)
    data["age_ms"] = None if not data["updated_at"] else int((time.time() - data["updated_at"]) * 1000)
    data.pop("updated_at", None)
    return data


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        return

    def do_GET(self):
        if self.path == "/" or self.path.startswith("/?"):
            body = HTML.encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path.startswith("/api/rpm"):
            body = json.dumps(snapshot()).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path.startswith("/events"):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            while not stop_event.is_set():
                payload = json.dumps(snapshot())
                try:
                    self.wfile.write(f"data: {payload}\n\n".encode())
                    self.wfile.flush()
                except BrokenPipeError:
                    break
                time.sleep(0.08)
            return
        self.send_error(404)


def main():
    signal.signal(signal.SIGTERM, lambda *_: stop_event.set())
    signal.signal(signal.SIGINT, lambda *_: stop_event.set())
    threading.Thread(target=candump_reader, daemon=True).start()
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    print(f"RPM tachometer: http://0.0.0.0:{PORT}", flush=True)
    try:
        while not stop_event.is_set():
            server.handle_request()
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
