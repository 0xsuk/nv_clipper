#!/usr/bin/env python3
"""READ-ONLY dump of a Realtek scaler's SPI flash over direct HDMI (ISP port 0x4a).
Contains no erase, program, write-enable or status-write commands. Enters ISP mode, so the picture
stops until the monitor is power-cycled. Register use follows github.com/static-void/rtd266x_programmer."""
import importlib.util, os, sys, time, ctypes, hashlib
H = os.path.dirname(os.path.abspath(__file__)); sys.dont_write_bytecode = True
s = importlib.util.spec_from_file_location("t", H + "/edid_tool.py"); t = importlib.util.module_from_spec(s); s.loader.exec_module(t)
ISP = 0x4a; SAFE_SPI = {0x9f: 3, 0x05: 1}   # JEDEC id, read status
class Rtd:
    def __init__(self, bus): self.b = bus
    def w(self, r, v):
        b = (ctypes.c_uint8 * 2)(r, v & 255); self.b._x(t.Msg(ISP, 0, 2, b))
    def rn(self, r, n):
        o = (ctypes.c_uint8 * 1)(r); b = (ctypes.c_uint8 * n)()
        self.b._x(t.Msg(ISP, 0, 1, o), t.Msg(ISP, t.RD, n, b)); return bytes(b)
    def r(self, r): return self.rn(r, 1)[0]
    def wait(self):
        end = time.time() + 2
        while self.r(0x60) & 1:
            if time.time() > end: raise SystemExit("ABORT: controller timeout")
    def query(self, op):
        n = SAFE_SPI[op]; v = (2 << 5) | (n << 1)
        self.w(0x60, v); self.w(0x61, op); self.w(0x60, v | 1); self.wait(); return self.rn(0x67, 1) + (self.rn(0x68, 1) + self.rn(0x69, 1) if n == 3 else b"")
    def read(self, a, n):
        self.w(0x60, 0x46); self.w(0x61, 0x03); self.w(0x64, a >> 16); self.w(0x65, a >> 8); self.w(0x66, a)
        self.w(0x60, 0x47); self.wait(); out = b""
        while len(out) < n: out += self.rn(0x70, min(32, n - len(out)))
        return out
def chunk(c, a, n):
    for k in range(5):
        try: return c.read(a, n)
        except OSError: time.sleep(0.05)
    raise SystemExit("ABORT: read error at %#x" % a)
def main():
    dev = t.find()
    if open("/sys/bus/i2c/devices/" + os.path.basename(dev) + "/name").read().strip() != "i915 gmbus dpb": raise SystemExit("ABORT: wrong bus")
    bus = t.I2C(dev)
    if t.stable(bus) != open(H + "/monitor-direct-256.bin", "rb").read(): raise SystemExit("ABORT: not the expected monitor")
    c = Rtd(bus); print("0x6f before:", hex(c.r(0x6f)))
    c.w(0x6f, 0x80); time.sleep(0.05); v = c.r(0x6f); print("0x6f after ISP request:", hex(v))
    if not v & 0x80: raise SystemExit("ABORT: ISP mode refused; not a known Realtek chip")
    j = c.query(0x9f); print("flash id:", j.hex(), "status:", c.query(0x05).hex(), flush=True)
    if j in (b"\0\0\0", b"\xff\xff\xff") or not 0x10 <= j[2] <= 0x16: raise SystemExit("ABORT: implausible flash id")
    size = 1 << j[2]; print("size: %d KB" % (size >> 10), flush=True); st = time.time(); d = bytearray()
    for a in range(0, size, 1024):
        d += chunk(c, a, 1024)
        if a % 0x20000 == 0: print("  %#x %.0fs" % (a, time.time() - st), flush=True)
    d = bytes(d); bad = [a for a in range(0, size, 16384) if chunk(c, a, 1024) != d[a:a+1024]]
    p = H + "/firmware-%s.bin" % time.strftime("%H%M%S"); open(p, "xb").write(d); os.chmod(p, 0o444)
    print("saved", p, hashlib.sha1(d).hexdigest(), "spot re-read mismatches:", len(bad))
if __name__ == "__main__": main()
