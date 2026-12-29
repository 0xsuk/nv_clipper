#!/usr/bin/env python3
"""MPI107 EDID tool. Direct HDMI connection only. Run with sudo.
  check    read only
  probe    change one harmless byte (checksum kept valid); then power-cycle the monitor and run check
  write    write new.bin (allowed only from the original or probe state)
  restore  write the original back.  --bus N: skip detection.  --force: skip the "is this the monitor" test"""
import sys, os, glob, time, ctypes, fcntl
H = os.path.dirname(os.path.abspath(__file__))
ADDR, I2C_RDWR, RD = 0x50, 0x0707, 1
class Msg(ctypes.Structure):
    _fields_ = [("addr", ctypes.c_uint16), ("flags", ctypes.c_uint16), ("len", ctypes.c_uint16), ("buf", ctypes.POINTER(ctypes.c_uint8))]
class Rdwr(ctypes.Structure):
    _fields_ = [("msgs", ctypes.POINTER(Msg)), ("nmsgs", ctypes.c_uint32)]
class I2C:
    def __init__(self, dev): self.fd = os.open(dev, os.O_RDWR)
    def _x(self, *ms):
        a = (Msg * len(ms))(*ms)
        if fcntl.ioctl(self.fd, I2C_RDWR, Rdwr(a, len(ms))) != len(ms): raise OSError("partial I2C transfer")
    def read(self):
        out = b""
        for off in range(0, 256, 16):
            o = (ctypes.c_uint8 * 1)(off); b = (ctypes.c_uint8 * 16)()
            self._x(Msg(ADDR, 0, 1, o), Msg(ADDR, RD, 16, b)); out += bytes(b)
        return out
    def put(self, off, val):
        b = (ctypes.c_uint8 * 2)(off, val); self._x(Msg(ADDR, 0, 2, b)); time.sleep(0.02)
def valid(e):
    return len(e) == 256 and e[:8] == bytes([0] + [255] * 6 + [0]) and all(sum(e[k:k+128]) % 256 == 0 for k in (0, 128))
def rd(bus, tries=8):
    for _ in range(tries):
        try: return bus.read()
        except OSError: time.sleep(0.2)
    return None
def stable(bus):
    for _ in range(5):
        a, b = rd(bus), rd(bus)
        if a is not None and a == b: return a
    return None
def apply(bus, target):
    for _ in range(6):
        cur = rd(bus)
        if cur == target and rd(bus) == target: return True
        for i in range(256):
            if cur is None or cur[i] != target[i]:
                try: bus.put(i, target[i])
                except OSError: pass
        time.sleep(0.1)
    return stable(bus) == target
def probe_image(o):
    p = bytearray(o); p[16] ^= 1; p[127] = -sum(p[:127]) % 256; return bytes(p)
def run(bus, mode, orig, new=None, force=False):
    if not valid(orig) or b"MPI107" not in orig: print("ABORT: bad backup file"); return 1
    pr = probe_image(orig); cur = stable(bus)
    print("monitor data:", "unreadable" if cur is None else {orig: "ORIGINAL", pr: "PROBE", new: "NEW"}.get(cur, "OTHER"))
    if mode == "restore":
        near = cur is not None and sum(1 for i in range(256) if cur[i] in (orig[i], pr[i]) or (new and cur[i] == new[i])) >= 250
        if not near and not force: print("ABORT: does not look like this monitor. If you are sure, add --force"); return 1
        ok = apply(bus, orig); print("RESTORED" if ok else "RESTORE FAILED"); return 0 if ok else 1
    if mode == "check": return 0 if cur in (orig, pr, new) else 1
    if cur not in (orig, pr): print("ABORT: not in the original state"); return 1
    if not new or not valid(new): print("ABORT: bad new.bin"); return 1
    target = pr if mode == "probe" else new
    if apply(bus, target): print("WRITTEN and verified:", mode); return 0
    now = stable(bus)
    if now == cur: print("NOT WRITABLE (nothing changed)"); return 2
    ok = apply(bus, orig); print("write failed;", "RESTORED" if ok else "RESTORE FAILED"); return 1
def find():
    for c in glob.glob("/sys/class/drm/card*-HDMI-A-*"):
        if open(c + "/status").read().strip() == "connected": return "/dev/" + os.path.basename(os.readlink(c + "/ddc"))
    raise SystemExit("ABORT: no direct HDMI monitor detected (restore can use --bus N)")
if __name__ == "__main__":
    a = sys.argv[1:]; mode = a[0] if a else "check"
    if mode not in ("check", "probe", "write", "restore"): raise SystemExit(__doc__)
    if "--bus" in a and mode != "restore": raise SystemExit("--bus is for restore only")
    dev = "/dev/i2c-" + str(int(a[a.index("--bus") + 1])) if "--bus" in a else find()
    name = open("/sys/bus/i2c/devices/" + os.path.basename(dev) + "/name").read().strip()
    if name != "i915 gmbus dpb": raise SystemExit("ABORT: %s is '%s', not the HDMI port" % (dev, name))
    print("bus:", dev, name); open(H + "/last-bus.txt", "w").write(dev + "\n")
    orig = open(H + "/monitor-direct-256.bin", "rb").read()
    try: new = open(H + "/new.bin", "rb").read()
    except OSError: new = None
    sys.exit(run(I2C(dev), mode, orig, new, "--force" in a))
