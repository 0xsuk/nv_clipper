#!/usr/bin/env python3
import json
import signal
import socket
import struct
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


CAN_IFACE = "can0"
HOST = "0.0.0.0"
PORT = 8080
MAX_RPM = 8000
RPM_IDS = (0x124, 0x13F)
PARKING_BRAKE_ID = 0x3D0

state = {
    "rpm": 0,
    "rpm_x1000": 0.0,
    "source": None,
    "raw": None,
    "frames": {},
    "age_ms": None,
    "seen": False,
    "parking_brake": None,
    "updated_at": 0.0,
    "socket_error": None,
}
lock = threading.Lock()
stop_event = threading.Event()


HTML = r"""<!doctype html>
<html lang="ja" class="dark">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>NV Clipper Vehicle UI</title>
<style>
:root {
  color-scheme: light;
  --bg: #f7f7f8;
  --panel: rgba(255, 255, 255, .72);
  --panel-solid: #fff;
  --text: #050505;
  --muted: #72747b;
  --line: rgba(0, 0, 0, .08);
  --shadow: 0 18px 44px rgba(40, 45, 60, .12);
  --red: #ff2a1f;
  --needle: #202124;
  --font-ui: "Helvetica Neue", Arial, "Noto Sans", sans-serif;
  --ui-scale: 1;
}
:root.dark {
  color-scheme: dark;
  --bg: #111317;
  --panel: rgba(30, 32, 38, .78);
  --panel-solid: #1b1d22;
  --text: #f5f6f8;
  --muted: #9a9da6;
  --line: rgba(255, 255, 255, .1);
  --shadow: 0 18px 44px rgba(0, 0, 0, .38);
  --needle: #f2f3f5;
}
* { box-sizing: border-box; }
html, body { margin: 0; width: 100%; height: 100%; overflow: hidden; background: var(--bg); }
body {
  overflow: hidden;
  font-family: var(--font-ui);
  color: var(--text);
}
button { font: inherit; color: inherit; }
.app {
  width: 1280px;
  height: 800px;
  overflow: hidden;
  display: grid;
  grid-template-columns: 126px 1fr;
  transform: scale(var(--ui-scale));
  transform-origin: top left;
  background:
    radial-gradient(circle at 56% 45%, rgba(255,255,255,.95), transparent 25rem),
    linear-gradient(120deg, rgba(255,255,255,.76), rgba(229,231,235,.48)),
    var(--bg);
}
:root.dark .app {
  background:
    radial-gradient(circle at 58% 42%, rgba(80,82,92,.24), transparent 25rem),
    linear-gradient(120deg, rgba(35,37,43,.82), rgba(15,17,21,.96)),
    var(--bg);
}
.sidebar {
  height: 100%;
  padding: 102px 17px 30px;
  display: flex;
  flex-direction: column;
  gap: 38px;
  border-right: 1px solid var(--line);
  background: rgba(255,255,255,.46);
  box-shadow: 8px 0 24px rgba(30, 35, 45, .08);
}
:root.dark .sidebar { background: rgba(20,22,27,.62); }
.nav-btn {
  position: relative;
  width: 90px;
  height: 90px;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--panel-solid);
  box-shadow: var(--shadow);
  display: grid;
  place-items: center;
  cursor: pointer;
}
.nav-btn.active::before {
  content: "";
  position: absolute;
  left: -3px;
  top: 17px;
  width: 3px;
  height: 54px;
  border-radius: 9px;
  background: var(--red);
}
.nav-btn svg { width: 42px; height: 42px; stroke: #74767c; }
.nav-btn.active svg { stroke: #101113; }
:root.dark .nav-btn.active svg { stroke: #f5f6f8; }
.content { position: relative; height: 100%; overflow: hidden; padding: 44px 39px 30px 78px; }
.screen { display: none; height: 100%; }
.screen.active { display: block; }
.screen.dashboard.active { display: grid; }
.theme {
  position: absolute;
  top: 44px;
  right: 39px;
  z-index: 5;
  width: 78px;
  height: 78px;
  border: 0;
  border-radius: 999px;
  background: var(--panel-solid);
  box-shadow: var(--shadow);
  display: grid;
  place-items: center;
  cursor: pointer;
}
.theme svg { width: 42px; height: 42px; stroke: var(--text); }
.dashboard {
  height: 100%;
  position: relative;
}
.time {
  position: absolute;
  left: 8px;
  top: 57px;
  line-height: .9;
}
.date-line { margin: 0 0 16px 4px; color: var(--muted); font-size: 20px; font-weight: 320; letter-spacing: .02em; }
#clock-main { font-size: 100px; letter-spacing: -3px; font-weight: 560; }
#clock-ampm { margin-left: 27px; color: var(--muted); font-size: 31px; letter-spacing: 0; font-weight: 320; }
.cards { position: absolute; left: 0; top: 207px; display: flex; flex-direction: column; gap: 14px; }
.info-card {
  width: 414px;
  height: 100px;
  display: grid;
  grid-template-columns: 100px 1px 1fr;
  align-items: center;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--panel);
  box-shadow: var(--shadow);
  backdrop-filter: blur(14px);
}
.info-icon { display: grid; place-items: center; width: 68px; height: 68px; margin-left: 18px; border-radius: 999px; background: rgba(128, 132, 140, .08); }
.info-icon svg { width: 39px; height: 39px; stroke: #6f7177; }
.info-icon.red svg { stroke: var(--red); }
.info-icon.active svg { stroke: var(--red); }
.divider { height: 54px; width: 1px; background: var(--line); }
.card-copy { padding-left: 27px; }
.card-label { color: var(--muted); font-size: 17px; font-weight: 360; text-transform: uppercase; }
.fuel-value { margin-top: 8px; font-size: 48px; line-height: .9; letter-spacing: -2px; font-weight: 500; }
.fuel-value small { color: var(--muted); font-size: 25px; letter-spacing: 0; margin-left: 6px; }
.light-state { display: none; }
.state-value { display: none; }
.gauge-zone { position: absolute; left: 482px; top: 60px; width: 480px; height: 480px; display: grid; place-items: center; }
.gauge {
  position: relative;
  width: 480px;
  height: 480px;
  border-radius: 50%;
  background: radial-gradient(circle at 50% 55%, rgba(0,0,0,.03), transparent 34%), var(--panel-solid);
  box-shadow: inset 0 0 0 13px rgba(255,255,255,.82), inset 0 0 0 14px var(--line), var(--shadow);
}
:root.dark .gauge { box-shadow: inset 0 0 0 13px rgba(255,255,255,.05), inset 0 0 0 14px var(--line), var(--shadow); }
.gauge svg { width: 100%; height: 100%; overflow: visible; }
.tick { stroke: var(--text); stroke-linecap: round; }
.tick.minor { stroke: var(--muted); stroke-width: .9; opacity: .42; }
.tick.major { stroke-width: 3; }
.tick.red { stroke: var(--red); }
.num { fill: var(--text); font-size: 28px; font-weight: 260; text-anchor: middle; dominant-baseline: middle; }
.num.red { fill: var(--red); }
.red-arc { fill: none; stroke: var(--red); stroke-width: 4; stroke-linecap: round; }
.needle { transform-origin: 240px 240px; transition: transform 70ms linear; }
.rpm-center {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 86px;
  text-align: center;
  pointer-events: none;
}
.rpm-value { font-size: 64px; line-height: .9; letter-spacing: -3px; font-weight: 500; }
.rpm-unit { margin-top: 8px; color: var(--muted); font-size: 18px; font-weight: 360; }
.warning {
  position: absolute;
  left: -30px;
  right: 0;
  bottom: 75px;
  height: 85px;
  display: grid;
  grid-template-columns: 94px 1px 1fr;
  align-items: center;
  border: 1px solid rgba(255,42,31,.16);
  border-radius: 12px;
  background: rgba(255,255,255,.58);
  box-shadow: 0 10px 28px rgba(255,42,31,.08);
  color: var(--red);
  font-size: 22px;
}
:root.dark .warning { background: rgba(45, 25, 25, .5); }
.warning svg { justify-self: center; width: 48px; height: 48px; fill: var(--red); }
.warning .divider { height: 44px; background: rgba(255,42,31,.13); }
.warning span { padding-left: 25px; }
.placeholder { height: 100%; display: grid; place-items: center; color: var(--muted); font-size: 36px; }
.status-line { display: none; }
.status-line.live { color: #25a45a; }
</style>
</head>
<body>
<div class="app">
  <nav class="sidebar" aria-label="screens">
    <button class="nav-btn active" data-screen="dash" aria-label="Dashboard"><svg viewBox="0 0 48 48" fill="none" stroke-width="4"><path d="M8 30a16 16 0 1 1 32 0"/><path d="M24 30l8-12"/><circle cx="24" cy="30" r="3"/></svg></button>
    <button class="nav-btn" data-screen="stats" aria-label="Stats"><svg viewBox="0 0 48 48" fill="none" stroke-width="5" stroke-linecap="round"><path d="M12 34V24"/><path d="M20 34V14"/><path d="M28 34V20"/><path d="M36 34V28"/></svg></button>
    <button class="nav-btn" data-screen="settings" aria-label="Settings"><svg viewBox="0 0 48 48" fill="none" stroke-width="4"><circle cx="24" cy="24" r="6"/><path d="M24 5v7M24 36v7M5 24h7M36 24h7M10 10l5 5M33 33l5 5M38 10l-5 5M15 33l-5 5"/></svg></button>
    <button class="nav-btn" data-screen="car" aria-label="Vehicle"><svg viewBox="0 0 48 48" fill="none" stroke-width="4" stroke-linejoin="round"><path d="M10 25l4-11h20l4 11"/><path d="M8 25h32v12H8z"/><circle cx="16" cy="37" r="3"/><circle cx="32" cy="37" r="3"/></svg></button>
  </nav>
  <main class="content">
    <button id="theme" class="theme" aria-label="Toggle theme"><svg viewBox="0 0 48 48" fill="none" stroke-width="3" stroke-linecap="round"><circle cx="24" cy="24" r="8"/><path d="M24 4v6M24 38v6M4 24h6M38 24h6M10 10l4 4M34 34l4 4M38 10l-4 4M14 34l-4 4"/></svg></button>
    <section id="dash" class="screen active dashboard">
      <div class="time"><div id="date-line" class="date-line">--</div><span id="clock-main">--:--</span><span id="clock-ampm">--</span></div>
      <div class="cards">
        <div class="info-card">
          <div class="info-icon"><svg viewBox="0 0 48 48" fill="none" stroke-width="3"><path d="M15 42V10a4 4 0 0 1 4-4h10a4 4 0 0 1 4 4v32"/><path d="M13 42h22"/><path d="M17 20h14"/><path d="M33 13h4l4 6v16a4 4 0 1 1-8 0v-7h6"/></svg></div>
          <div class="divider"></div>
          <div class="card-copy"><div class="card-label">Average Fuel Economy</div><div class="fuel-value">28.6<small>MPG</small></div></div>
        </div>
        <div class="info-card">
          <div class="info-icon red"><svg viewBox="0 0 48 48" fill="none" stroke-width="3" stroke-linecap="round"><path d="M24 16h8a10 10 0 0 1 0 20h-8z"/><path d="M16 17h-5M16 24H8M16 31h-5"/></svg></div>
          <div class="divider"></div>
          <div class="card-copy"><div class="card-label">Headlights</div><div id="lights" class="light-state"></div></div>
        </div>
        <div class="info-card">
          <div id="parking-icon" class="info-icon"><svg viewBox="0 0 48 48" fill="none" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"><circle cx="24" cy="24" r="15"/><path d="M21 32V16h7a5 5 0 0 1 0 10h-7"/><path d="M8 15a22 22 0 0 0 0 18M40 15a22 22 0 0 1 0 18"/></svg></div>
          <div class="divider"></div>
          <div class="card-copy"><div class="card-label">Parking Brake</div><div id="parking-brake" class="state-value">--</div></div>
        </div>
      </div>
      <div class="gauge-zone">
        <div class="gauge">
          <svg id="gauge-svg" viewBox="0 0 480 480" role="img" aria-label="RPM tachometer">
            <path id="red-arc" class="red-arc"></path>
            <g id="ticks"></g>
            <g id="needle" class="needle">
              <path d="M240 240 L232 235 L240 96 L248 235 Z" fill="var(--needle)"/>
              <circle cx="240" cy="240" r="19" fill="var(--needle)"/>
            </g>
          </svg>
          <div class="rpm-center"><div id="rpm-main" class="rpm-value">0</div><div class="rpm-unit">RPM</div></div>
          <div id="status-line" class="status-line">WAITING CAN</div>
        </div>
      </div>
      <div class="warning"><svg viewBox="0 0 48 48"><path d="M24 5 3 42h42L24 5Zm2 28h-4V18h4v15Zm0 6h-4v-4h4v4Z"/></svg><div class="divider"></div><span id="warning-text">Check tire pressure on the front left wheel.</span></div>
    </section>
    <section id="stats" class="screen"><div class="placeholder">Screen 2 is not defined yet.</div></section>
    <section id="settings" class="screen"><div class="placeholder">Settings</div></section>
    <section id="car" class="screen"><div class="placeholder">Vehicle</div></section>
  </main>
</div>
<script>
const maxRpm = 8000;
const startDeg = -116;
const sweepDeg = 268;
const cx = 240, cy = 240, rOuter = 205;
const root = document.documentElement;
const polar = (deg, radius) => {
  const a = (deg - 90) * Math.PI / 180;
  return [cx + radius * Math.cos(a), cy + radius * Math.sin(a)];
};
const arcPath = (from, to, radius) => {
  const [x1, y1] = polar(from, radius), [x2, y2] = polar(to, radius);
  const large = Math.abs(to - from) > 180 ? 1 : 0;
  return `M ${x1} ${y1} A ${radius} ${radius} 0 ${large} 1 ${x2} ${y2}`;
};
function setupGauge() {
  const ticks = document.getElementById('ticks');
  for (let i = 0; i <= 80; i++) {
    const rpm = i * 100;
    const deg = startDeg + (rpm / maxRpm) * sweepDeg;
    const major = rpm % 1000 === 0;
    const mid = rpm % 500 === 0;
    const red = rpm >= 7000;
    const [x1, y1] = polar(deg, major ? 168 : mid ? 178 : 188);
    const [x2, y2] = polar(deg, red ? 206 : 198);
    const line = document.createElementNS('http://www.w3.org/2000/svg', 'line');
    line.setAttribute('x1', x1); line.setAttribute('y1', y1);
    line.setAttribute('x2', x2); line.setAttribute('y2', y2);
    line.setAttribute('class', `tick ${major ? 'major' : 'minor'} ${red ? 'red' : ''}`);
    ticks.appendChild(line);
    if (major) {
      const [tx, ty] = polar(deg, 144);
      const text = document.createElementNS('http://www.w3.org/2000/svg', 'text');
      text.setAttribute('x', tx); text.setAttribute('y', ty);
      text.setAttribute('class', `num ${red ? 'red' : ''}`);
      text.textContent = rpm / 1000;
      ticks.appendChild(text);
    }
  }
  document.getElementById('red-arc').setAttribute('d', arcPath(startDeg + 7 / 8 * sweepDeg, startDeg + sweepDeg, 206));
}
function setScreen(id) {
  document.querySelectorAll('.screen').forEach(el => el.classList.toggle('active', el.id === id));
  document.querySelectorAll('.nav-btn').forEach(el => el.classList.toggle('active', el.dataset.screen === id));
}
document.querySelectorAll('.nav-btn').forEach(btn => btn.addEventListener('click', () => setScreen(btn.dataset.screen)));
document.getElementById('theme').addEventListener('click', () => root.classList.toggle('dark'));
function fitViewport() {
  root.style.setProperty('--ui-scale', Math.min(window.innerWidth / 1280, window.innerHeight / 800, 1));
}
function updateClock() {
  const now = new Date();
  let h = now.getHours();
  const ampm = h >= 12 ? 'PM' : 'AM';
  h = h % 12 || 12;
  document.getElementById('date-line').textContent = now.toLocaleDateString('en-US', {weekday: 'short', month: 'short', day: 'numeric'}).toUpperCase();
  document.getElementById('clock-main').textContent = `${h}:${String(now.getMinutes()).padStart(2, '0')}`;
  document.getElementById('clock-ampm').textContent = ampm;
}
let shown = 0;
function update(data) {
  const rpm = Math.max(0, Math.min(maxRpm, Number(data.rpm || 0)));
  shown += (rpm - shown) * 0.55;
  const deg = startDeg + (shown / maxRpm) * sweepDeg;
  document.getElementById('needle').style.transform = `rotate(${deg}deg)`;
  document.getElementById('rpm-main').textContent = Math.round(shown).toLocaleString('en-US');
  const live = data.seen && (data.age_ms ?? 9999) < 500;
  const status = document.getElementById('status-line');
  status.classList.toggle('live', live);
  status.textContent = live ? `${data.source || 'CAN'} ${Math.round(rpm)} rpm` : (data.socket_error || 'WAITING CAN');
  const parking = document.getElementById('parking-brake');
  const parkingIcon = document.getElementById('parking-icon');
  const brake = data.parking_brake;
  parkingIcon.classList.toggle('active', brake === true);
}
setupGauge();
update({rpm: 0, seen: false});
fitViewport();
window.addEventListener('resize', fitViewport);
updateClock();
setInterval(updateClock, 1000);
const es = new EventSource('/events');
es.onmessage = ev => update(JSON.parse(ev.data));
setInterval(() => fetch('/api/state').then(r => r.json()).then(update).catch(() => {}), 1200);
</script>
</body>
</html>
"""


def decode_rpm(can_id, data):
    if can_id not in RPM_IDS or len(data) < 3:
        return None
    raw = (data[1] << 8) | data[2]
    return raw / 4, raw


def decode_parking_brake(can_id, data):
    if can_id != PARKING_BRAKE_ID or len(data) < 2:
        return None
    if data[1] == 0x40:
        return True
    if data[1] == 0x00:
        return False
    return None


def can_reader():
    while not stop_event.is_set():
        sock = None
        try:
            sock = socket.socket(socket.PF_CAN, socket.SOCK_RAW, socket.CAN_RAW)
            can_ids = (*RPM_IDS, PARKING_BRAKE_ID)
            filters = b"".join(struct.pack("=II", can_id, socket.CAN_SFF_MASK) for can_id in can_ids)
            sock.setsockopt(socket.SOL_CAN_RAW, socket.CAN_RAW_FILTER, filters)
            sock.settimeout(0.2)
            sock.bind((CAN_IFACE,))
            with lock:
                state["socket_error"] = None
            while not stop_event.is_set():
                try:
                    frame = sock.recv(16)
                except socket.timeout:
                    continue
                can_id, dlc, payload = struct.unpack("=IB3x8s", frame)
                can_id &= socket.CAN_SFF_MASK
                data = payload[:dlc]
                parking_brake = decode_parking_brake(can_id, data)
                if parking_brake is not None:
                    with lock:
                        frames = dict(state["frames"])
                        frames[f"{can_id:03X}"] = " ".join(f"{b:02X}" for b in data)
                        state["frames"] = frames
                        state["parking_brake"] = parking_brake
                    continue
                decoded = decode_rpm(can_id, data)
                if decoded is None:
                    continue
                rpm, raw = decoded
                frame_text = " ".join(f"{b:02X}" for b in data)
                with lock:
                    frames = dict(state["frames"])
                    frames[f"{can_id:03X}"] = frame_text
                    current_source = state["source"]
                    primary_stale = current_source == "124" and time.time() - state["updated_at"] > 0.25
                    use_frame = can_id == 0x124 or current_source != "124" or primary_stale
                    if use_frame:
                        state.update(
                            rpm=rpm,
                            rpm_x1000=rpm / 1000,
                            source=f"{can_id:03X}",
                            raw=f"0x{raw:04X}",
                            seen=True,
                            updated_at=time.time(),
                        )
                    state["frames"] = frames
        except OSError as exc:
            with lock:
                state["socket_error"] = f"CAN socket: {exc}"
            time.sleep(0.5)
        finally:
            if sock is not None:
                sock.close()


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
        if self.path.startswith("/api/state"):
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
                try:
                    self.wfile.write(f"data: {json.dumps(snapshot())}\n\n".encode())
                    self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError):
                    break
                time.sleep(0.05)
            return
        self.send_error(404)


def main():
    signal.signal(signal.SIGTERM, lambda *_: stop_event.set())
    signal.signal(signal.SIGINT, lambda *_: stop_event.set())
    threading.Thread(target=can_reader, daemon=True).start()
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    server.timeout = 0.2
    print(f"Vehicle UI: http://0.0.0.0:{PORT}", flush=True)
    try:
        while not stop_event.is_set():
            server.handle_request()
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
