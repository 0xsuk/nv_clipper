#!/usr/bin/env python3
"""EDID patch in the scaler's SPI flash (ZB25VQ80, id 5e6014). Direct HDMI, run with sudo.
  precheck  read only
  rehearse  erase/program/erase the EMPTY sector 0xF0000 while the lower 512 KB (all code + EDID) stays write-protected
  cleanup   blank the test sector again if a rehearsal was interrupted (same 512 KB lock)
  patch     sector 0x12000: EDID byte 126 0->1, byte 127 0x95->0x94; lower 64 KB stays protected; rolls back on failure
  restore   put the original sector 0x12000 back
Protection is only changed with 50h (volatile), so a power cycle always brings back the factory protection.
Erase = 0xB8 (type 5) + 20h + 3 address bytes, as in fwupd realtek-mst and in this monitor's own firmware (0x2f053)."""
import importlib.util, os, sys, time, ctypes, hashlib, signal, builtins
def print(*a, **k):
    """Logging must never interrupt flash work."""
    try: builtins.print(*a, **k)
    except (OSError, ValueError): pass
H = os.path.dirname(os.path.abspath(__file__)); sys.dont_write_bytecode = True
s = importlib.util.spec_from_file_location("fw", H + "/fw_read.py"); fw = importlib.util.module_from_spec(s); s.loader.exec_module(fw); t = fw.t
SEC, TEST, PG, FID, FACTORY = 0x12000, 0xF0000, 256, b"\x5e\x60\x14", 0xbc
LOW512, LOW64 = 0xb0, 0xa4          # datasheet table 6.6: TB=1 BP=100 / TB=1 BP=001 (SRP0 kept at 1)
DUMP, SHA = H + "/firmware-003529.bin", "327ddfa73fbaf54b66a67d9e60ae08958ff0d9a7"
FF = b"\xff" * 4096
class Stop(Exception): pass
class Unstable(Stop): pass      # intact data + bad transfers: give up, never retry into an erase
ERR = (OSError, Stop, SystemExit)
class Chip(fw.Rtd):
    def isp(self):
        self.w(0x6f, 0x80); time.sleep(0.05)
        if not self.r(0x6f) & 0x80: raise Stop("ISP mode refused")
        for r, v in ((0x62, 6), (0x63, 0x50), (0x6a, 3), (0x6b, 0xb), (0x6d, 2), (0x6e, 5)):
            self.w(r, v)
            if self.r(r) != v: raise Stop("opcode register %#x did not take" % r)
    def cmd(self, typ, op, data=(), nread=0):
        v = typ << 5 | len(data) << 3 | nread << 1
        self.w(0x60, v); self.w(0x61, op)
        for i, x in enumerate(data):
            self.w(0x64 + i, x)
            if self.r(0x64 + i) != x: raise Stop("address/data register did not take")
        self.w(0x60, v | 1); self.wait()
        return self.rn(0x67, 1)[0] if nread else None
    def peek_isp(self):
        try: return self.r(0x6f) & 0x80 and self.query(0x9f) == FID
        except ERR: return False
    def ind(self, a, v=None):
        """Indirect access to an MCU register, as fwupd realtek-mst does (0xF4/0xF5)."""
        self.w(0xf4, 0x9f); self.w(0xf5, a >> 8); self.w(0xf4, a & 255)
        if v is None: return self.r(0xf5)
        self.w(0xf5, v)
    def wp(self, level):
        """Flash WP# pin = bit 0 of 0xFE1A (firmware sets 1 before and 0 after every status write)."""
        v = self.ind(0xfe1a)
        if v & 0xfe: raise Stop("pin register 0xFE1A reads %#x, expected 0 or 1" % v)
        self.ind(0xfe1a, level)
        if self.ind(0xfe1a) != level: raise Stop("pin register did not take")
    def sr1(self): return self.cmd(2, 0x05, nread=1)
    def sr2(self): return self.cmd(2, 0x35, nread=1)
    def idle(self, sec):
        end = time.time() + sec
        while self.r(0x6f) & 0x40 or self.sr1() & 1:
            if time.time() > end: raise Stop("flash busy timeout")
            time.sleep(0.005)
    def protect(self, v):
        self.idle(2)
        if self.sr1() & 2: self.cmd(1, 0x04)      # WEL left by a refused command
        if self.sr1() & 3: raise Stop("write-enable latch is set before a protection change")
        self.cmd(1, 0x50); self.cmd(1, 0x01, (v,)); time.sleep(0.02); self.idle(1); self.guard(v)
    def guard(self, v):
        for _ in range(2):
            g, h = self.sr1(), self.sr2()
            if g != v or h: raise Stop("status is %#x/%#x, wanted %#x/0" % (g, h, v))
    def erase4k(self, a, prot):
        if a not in (SEC, TEST): raise Stop("address not allowed")
        self.guard(prot)
        self.cmd(5, 0x20, (a >> 16 & 255, a >> 8 & 255, a & 255)); time.sleep(0.06); self.idle(2)
        if self.sector(a) != FF: raise Stop("sector is not blank after erase")
    def program(self, a, d, prot):
        if a & ~0xfff not in (SEC, TEST) or a % PG or len(d) != PG: raise Stop("address not allowed")
        for n in range(100):
            if self.fill(a, d, prot): break
            self.nak = getattr(self, "nak", 0) + 1; n % 25 == 24 and self.calibrate(prot)      # nothing written; fill() clears the buffer first
        else: raise Stop("could not fill the write buffer cleanly")
        self.w(0x6f, 0xa0); self.done()      # right after the fill: any command in between overwrites the first bytes
        x = self.area(a, PG)
        if x != bytes(d):
            w = [i for i in range(PG) if x is None or x[i] != d[i]]
            raise Stop("page %#x did not verify: %d wrong bytes from offset %d; read %s" % (a, len(w), w[0], x[max(0, w[0]-4):w[0]+20].hex(" ") if x else None))
    def setaddr(self, a):
        for r, x in ((0x6d, 2), (0x71, PG - 1), (0x64, a >> 16 & 255), (0x65, a >> 8 & 255), (0x66, a & 255)):
            self.w(r, x)
            if self.r(r) != x: raise Stop("address register did not take")
    def fill(self, a, d, prot):
        """Fill the 256-byte buffer in one transfer. i915 can silently repeat a disturbed transfer, which duplicates bytes;
        measured on this monitor: 53 good fills took 24.78-24.99 ms, all 11 bad ones 26.10 ms or more. True only in the good range."""
        self.isp()                                       # re-entering ISP mode empties the buffer
        self.protect(prot); self.setaddr(a)
        try: ms = self.send(d)
        except OSError: return False
        self.times = (getattr(self, "times", []) + [ms])[-40:]
        lo, hi = getattr(self, "window", (24.6, 25.05))
        return lo < ms < hi
    def calibrate(self, prot, strict=False):
        """Before any erase: fills only, nothing is programmed. Repeats only make a transfer longer, so the fastest cluster is good."""
        self.window = (24.6, 25.05); self.times = []; good = sum(self.fill(TEST, FF[:PG], prot) for _ in range(12))
        if good < 5 and strict: raise Unstable("only %d of 12 test transfers were good; original data intact, not erasing" % good)
        if good < 5:
            for _ in range(20): self.fill(TEST, FF[:PG], prot)
            m = sorted(self.times)[:1]; near = [x for x in self.times if m and x < m[0] + 0.3]
            if len(near) < 8: raise Stop("transfers are too unstable now; not erasing")
            self.window = (m[0] - 0.2, m[0] + 0.3); print("  transfer window re-learned: %.2f-%.2f ms" % self.window)
        self.isp()
    def done(self):
        end = time.time() + 2; time.sleep(0.005)
        while self.r(0x6f) & 0x20:
            if time.time() > end: raise Stop("program timeout")
        self.idle(2)
    def send(self, d):
        """Register pointer, repeated start, then data only (a register byte there would be stored as data). Returns ms."""
        x = (ctypes.c_uint8 * 1)(0x70); b = (ctypes.c_uint8 * len(d))(*d); t0 = time.perf_counter()
        self.b._x(t.Msg(fw.ISP, 0, 1, x), t.Msg(fw.ISP, 0, len(d), b)); return (time.perf_counter() - t0) * 1000
    def area(self, a, n):
        for _ in range(4):
            try:
                x, y = (b"".join(self.read(a + k, min(1024, n)) for k in range(0, n, 1024)) for _ in range(2))
                if x == y: return x
            except ERR: time.sleep(0.1)
        return None
    def sector(self, a): return self.area(a, 4096)
    def once(self, a):
        try: return b"".join(self.read(a + k, 1024) for k in range(0, 4096, 1024))
        except ERR: return None
def write_sector(c, a, target, prot):
    """One erase + program pass with page-by-page verify. Raises on any doubt."""
    cur = c.sector(a)
    if cur is None: raise Stop("sector unreadable, not erasing")
    if cur == target: return
    c.calibrate(prot, strict=cur == getattr(c, "intact", None))
    if cur != FF: c.erase4k(a, prot)
    for k in range(0, 4096, PG):
        if target[k:k+PG] != b"\xff" * PG: c.program(a + k, target[k:k+PG], prot)
    if c.sector(a) != target: raise Stop("verify mismatch")
def attempt(c, a, target, prot, tries):
    for n in range(tries):
        try:
            c.isp(); c.idle(5)
            if c.sector(a) == target: return True
            c.protect(prot); write_sector(c, a, target, prot); return True
        except Unstable as e: print("  gave up:", e); break
        except ERR as e: print("  try %d: %s" % (n + 1, e)); time.sleep(0.3)
    return c.sector(a) == target
def others_ok(c, dump, skip):
    """Compare the whole 1 MB with the backup, except the edited sector."""
    bad = []
    for a in range(0, 1 << 20, 4096):
        if a == skip: continue
        if c.once(a) != dump[a:a+4096] and c.sector(a) != dump[a:a+4096]: bad.append(hex(a))
    return bad
def run(c, mode, dump):
    if len(dump) != 1 << 20 or hashlib.sha1(dump).hexdigest() != SHA: print("ABORT: backup damaged"); return 1
    old = dump[SEC:SEC+4096]; new = bytearray(old); new[126] = 1; new[127] = -sum(new[:127]) % 256; new = bytes(new)
    if (old[126], old[127], new[127]) != (0, 0x95, 0x94) or dump[TEST:TEST+4096] != FF: print("ABORT: unexpected backup content"); return 1
    c.isp(); j = c.query(0x9f); s1, s2 = c.sr1(), c.sr2(); cur, tst = c.sector(SEC), c.sector(TEST)
    state = "unreadable" if cur is None else {old: "ORIGINAL", new: "PATCHED"}.get(cur, "OTHER")
    print("flash id %s SR1 %02x SR2 %02x EDID sector %s, test sector %s" % (j.hex(), s1, s2, state, "blank" if tst == FF else "NOT BLANK"), flush=True)
    if j != FID: print("ABORT: wrong flash chip"); return 1
    if s2: print("ABORT: SR2 is not zero, protection map differs"); return 1
    if cur is None and mode != "restore": print("ABORT: cannot read the sector reliably"); return 1
    bad = others_ok(c, dump, SEC)
    log = [a for a in range(0xb0000, 0xc0000, 4096) if hex(a) in bad]   # the firmware appends its own settings/uptime log here
    if log:
        ref = bytearray(dump)
        for a in log:
            x = c.sector(a)
            if x is None and mode != "restore": print("ABORT: settings area unreadable"); return 1
            if x is not None: ref[a:a+4096] = x
        fn = H + "/settings-before-%d.bin" % time.time(); 
        try: open(fn, "xb").write(ref[0xb0000:0xc0000])
        except OSError as e: print("could not save the settings copy:", e)
        print("settings log changed since the backup (normal use):", [hex(a) for a in log], "saved", fn); dump = bytes(ref)
        bad = [b for b in bad if int(b, 16) not in log]
    other = [b for b in bad if b != hex(TEST)]
    if other and (mode != "restore" or len(other) > 20): print("ABORT: other areas differ from the backup:", other[:30]); return 1
    if other: print("WARNING: other areas differ, restoring the EDID sector anyway:", other)
    if mode == "precheck": return 0 if state == "ORIGINAL" and tst == FF and s1 == FACTORY else 1
    if mode in ("rehearse", "patch") and (state != "ORIGINAL" or tst is None or (mode == "patch" and tst != FF) or s1 != FACTORY): print("ABORT: not in the original state; power-cycle first"); return 1
    if mode == "cleanup" and (state != "ORIGINAL" or tst is None or s1 != FACTORY): print("ABORT: power-cycle first"); return 1
    if mode == "cleanup" and tst == FF: print("nothing to do"); return 0
    v = c.ind(0xfe1a)
    if v != 0 and not (v == 1 and mode == "restore"): print("ABORT: WP# pin register is %#x, expected 0" % v); return 1
    ok = False; err = None; skip = SEC if mode in ("patch", "restore") else TEST
    try:
        c.wp(1); print("WP# released", flush=True)
        if mode == "rehearse":
            c.protect(LOW512); print("lower 512 KB locked:", hex(c.sr1()), flush=True)
            if tst != FF: c.erase4k(TEST, LOW512); print("leftover test data erased", flush=True)
            good = 0
            for n in range(6):
                if attempt(c, TEST, new, LOW512, 1): good += 1; print("full sector write %d OK (rejected fills so far: %d)" % (n + 1, getattr(c, "nak", 0)), flush=True)
                c.protect(LOW512)
                if c.sector(TEST) != FF: c.erase4k(TEST, LOW512)
            print("full sector writes: %d of 6 succeeded at the first try" % good, flush=True)
            if c.sector(TEST) != FF: raise Stop("test sector not blank")
            print("blank again", flush=True); ok = good >= 4
        elif mode == "cleanup":
            c.protect(LOW512); c.erase4k(TEST, LOW512); print("test sector blank", flush=True); ok = True
        else:
            c.protect(LOW64); print("lower 64 KB locked:", hex(c.sr1()), flush=True)
            c.intact = old if mode == "patch" else new      # while this is still there, stop rather than risk an erase
            ok = attempt(c, SEC, new if mode == "patch" else old, LOW64, 12)
            if not ok:
                back = attempt(c, SEC, old, LOW64, 30); print("original data put back:", "OK" if back else "FAILED"); ok = back and mode == "restore"
    except ERR as e: print("STOPPED:", e)
    finally:
        for what, fn in (("factory protection", lambda: (c.isp(), c.protect(FACTORY))), ("WP# lock", lambda: c.wp(0))):
            for _ in range(3):
                try: fn(); print(what, "back on", flush=True); break
                except (KeyboardInterrupt,) + ERR as e: err = e; time.sleep(0.2)
            else: print("%s not re-enabled (%r); a power cycle restores it, but only cut power if the EDID sector below is ORIGINAL or PATCHED" % (what, err)); ok = False
    if skip == SEC:
        fin = c.sector(SEC); what = {old: "ORIGINAL", new: "PATCHED"}.get(fin, "DAMAGED OR UNREADABLE"); print("EDID sector after relocking:", what, flush=True)
        if fin not in (old, new): print("*** DO NOT CUT POWER OR UNPLUG HDMI. Run restore again. ***")
        ok = ok and fin == (new if mode == "patch" else old)
    bad = others_ok(c, dump, skip); print("other areas unchanged" if not bad else "OTHER AREAS CHANGED: %s" % bad)
    ok = ok and not bad; print("RESULT:", "SUCCESS" if ok else "FAILED"); return 0 if ok else 1
if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else ""
    if mode not in ("precheck", "rehearse", "cleanup", "patch", "restore"): raise SystemExit(__doc__)
    if open("/sys/bus/i2c/devices/i2c-6/name").read().strip() != "i915 gmbus dpb": raise SystemExit("ABORT: wrong bus")
    bus = t.I2C("/dev/i2c-6")
    if mode != "restore":
        want = open(H + "/monitor-direct-256.bin", "rb").read(); end = time.time() + 480; print("waiting for the monitor in its normal state", flush=True)
        while True:
            if Chip(bus).peek_isp(): break      # already in ISP mode: run() checks the flash itself
            x = t.rd(bus, 1)
            if x == want: time.sleep(4)
            if x == want and t.stable(bus) == want: break
            if time.time() > end: raise SystemExit("ABORT: monitor not in the original state; nothing sent")
            time.sleep(1)
        print("monitor is ready", flush=True)
    import fcntl; fcntl.ioctl(bus.fd, 0x0701, 0)      # no silent retries by the I2C core
    for g in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP): signal.signal(g, signal.SIG_IGN)   # never stop halfway
    try: sys.exit(run(Chip(bus), mode, open(DUMP, "rb").read()))
    except Stop as e: raise SystemExit("STOPPED: %s" % e)
    finally: fcntl.ioctl(bus.fd, 0x0701, 1)
