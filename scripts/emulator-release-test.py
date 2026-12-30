#!/usr/bin/env python3
"""Emulator test: real taps release the latch after two segments and it stays released."""
import json, os, re, subprocess, sys, time, urllib.request
import emulator_webview

PKG = "com.sanketptt.latchmic"
ART = "emulator-artifacts"
ROOM = os.environ.get("TEST_ROOM", "RM-5ZTR")
RELAY = "https://relay.canberravision.com"
os.makedirs(ART, exist_ok=True)

SNAP = """(() => {
 const a = window.latchMic, l = a && a.latch;
 if (!l) return {ready:false};
 const s = l.snapshot(), u = document.getElementById('unlatchBtn');
 return {ready:true, joined:!!a.joined, room:a.room && a.room.roomId,
   latched:!!s.latched, mode:s.mode, state:s.state, stopping:!!s.stopping,
   segments:s.segments, segment:!!l.segment, held:l.heldTokens ? l.heldTokens.size : -1,
   unlatchExists:!!u, unlatchVisible:!!u && !u.classList.contains('hidden') && u.getClientRects().length > 0,
   micLive:!!(l.sender.stream && l.sender.stream.getTracks().some(t => t.readyState === 'live'))};
})()"""

def adb(*args, check=True, binary=False):
    p = subprocess.run(["adb", *args], capture_output=True, timeout=40)
    if check and p.returncode:
        raise RuntimeError(f"adb {args[0]} failed: {p.stderr.decode(errors='replace')}")
    return p.stdout if binary else p.stdout.decode(errors="replace")

def request(path, token=None, data=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(RELAY + path, data=json.dumps(data).encode() if data is not None else None, headers=headers)
    with urllib.request.urlopen(req, timeout=20) as r:
        return json.load(r)

login = request("/api/auth/login", data={"email": os.environ["TEST_RELAY_EMAIL"], "password": os.environ["TEST_RELAY_PASSWORD"]})
TOKEN = login["token"]
USER = login.get("user", {}).get("username", "").lower()

def relay_speaker():
    room = request(f"/api/rooms/{ROOM}", TOKEN)["room"]
    sp = room.get("speaker")
    return (sp.get("username") or "unknown") if sp else None

def logs():
    return adb("logcat", "-d", "-s", "SanketDiag:V", check=False)

def screenshot(name):
    with open(f"{ART}/{name}.png", "wb") as f:
        f.write(adb("exec-out", "screencap", "-p", check=False, binary=True))

def lock():
    adb("shell", "input", "keyevent", "223")  # SLEEP
    time.sleep(2)

def unlock():
    adb("shell", "input", "keyevent", "224", check=False)
    time.sleep(1)
    adb("shell", "wm", "dismiss-keyguard", check=False)
    adb("shell", "input", "keyevent", "82", check=False)
    time.sleep(1)

class Test:
    def __init__(self, pw):
        self.pw = pw
        self.page = None
        self.page_locked = False

    def connect(self):
        emulator_webview.close(self.page)
        self.page = None
        self.page = emulator_webview.connect()

    def snap(self):
        # Only read-only snapshots are retried; a button click is never repeated automatically.
        last_error = None
        attempts = 1 if self.page_locked else 3
        for attempt in range(attempts):
            try:
                if self.page is None:
                    self.connect()
                return self.page.evaluate(SNAP) or {}
            except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as e:
                last_error = e
                emulator_webview.close(self.page)
                self.page = None
                if attempt + 1 < attempts:
                    time.sleep(1)
        raise last_error

    def wait(self, predicate, desc, timeout=40):
        end = time.time() + timeout
        last = None
        while time.time() < end:
            last = self.snap()
            if predicate(last):
                return last
            time.sleep(0.4)
        raise AssertionError(f"Timed out waiting for {desc}; last state={last}")

    def tap(self, element):
        # Wait for the button to be visible and enabled, then click it once.
        expr = """(() => {
          const e=document.getElementById(%s);
          return !!e && !e.disabled && !e.classList.contains('hidden') && e.getClientRects().length>0;
        })()""" % json.dumps(element)
        end = time.time() + 30
        while time.time() < end:
            if self.page is None:
                self.connect()
            if self.page.evaluate(expr):
                emulator_webview.click(self.page, element)
                return
            time.sleep(0.5)
        raise AssertionError(f"Could not find visible, enabled {element} in WebView")

    def new_logs(self, marker):
        current = logs()
        if current.startswith(marker):
            return current[len(marker):]
        # Log buffers can rotate; fall back to the final previous line.
        lines = marker.splitlines()
        if lines:
            idx = current.rfind(lines[-1])
            if idx >= 0:
                return current[idx + len(lines[-1]):]
        raise AssertionError("Lost logcat position")

    def start_two_segments(self):
        self.wait(lambda s: s.get("ready") and not s["latched"] and not s["stopping"], "idle before starting", 90)
        initial = self.snap()["segments"]
        assert not self.snap()["unlatchVisible"], "UNLATCH is visible while idle"
        self.page.evaluate("latchMic.room.maxPttSeconds = 11")  # 8-second test segments
        self.tap("latchBtn")
        s = self.wait(lambda s: s["latched"] and s["state"] == "listening" and s["segments"] >= initial + 3,
                      "two completed segments and a third listening", 90)
        assert s["unlatchVisible"], "UNLATCH is not visible while latched"
        print("Two segments completed:", json.dumps(s), flush=True)
        return s

    def assert_released(self, marker, elapsed, locked=False):
        new = self.new_logs(marker)
        problems = []
        if "starting WebView -> Native handoff" in new or "starting native engine" in new:
            problems.append("native background takeover started after release")
        if "resume latch in page" in new:
            problems.append("app attempted to resume latch after release")
        if not locked:
            s = self.snap()
            if s["latched"] or s["segment"] or s["micLive"]:
                problems.append(f"page still active: {s}")
            if elapsed > 6 and s["held"]:
                problems.append(f"page still holds floor tokens: {s}")
        else:
            try:
                self.page_locked = True
                s = self.snap()
                if s.get("latched") or s.get("segment"):
                    problems.append(f"locked page still active: {s}")
            except Exception as e:
                print("Locked WebView snapshot unavailable:", type(e).__name__, flush=True)
            finally:
                self.page_locked = False
        if elapsed > 6:
            sp = relay_speaker()
            if sp and sp.lower() == USER:
                problems.append("relay still shows the test user holding the floor")
        for line in new.splitlines():
            if "[SanketNative] page state:" in line and "latched=true" in line:
                problems.append("page reported a new latch: " + line)
            if "[LatchEngine] floor granted" in line:
                problems.append("native engine took the floor: " + line)
        if problems:
            raise AssertionError("; ".join(problems))

    def monitor(self, name, marker):
        start = time.time()
        locked = False
        did_lock = False
        unlocked_at = None
        checks = 0
        while True:
            elapsed = time.time() - start
            if not did_lock and elapsed >= 8:
                lock()
                locked = did_lock = True
                print(f"{name}: screen locked", flush=True)
            elif locked and elapsed >= 18:
                unlock()
                locked = False
                unlocked_at = time.time()
                print(f"{name}: screen unlocked", flush=True)
            elapsed = time.time() - start
            self.assert_released(marker, elapsed, locked)
            checks += 1
            if elapsed >= 30 and unlocked_at and time.time() - unlocked_at >= 8:
                break
            time.sleep(1.5)
        end = self.wait(lambda s: not s["latched"] and s["state"] == "idle" and not s["stopping"], "final idle", 20)
        assert not end["unlatchVisible"], "UNLATCH remains visible after release"
        self.assert_released(marker, time.time() - start)
        with open(f"{ART}/release-{name}.log", "w") as f:
            f.write(self.new_logs(marker))
        screenshot(f"release-{name}")
        print(f"PASS {name}: released, monitored {time.time()-start:.1f}s with lock/unlock, {checks} checks", flush=True)

    def release(self, button, double=False):
        before = logs()
        self.tap(button)
        first = self.snap()
        assert not first["latched"], f"{button} did not release immediately: {first}"
        if double and first["stopping"]:
            # A second tap while saving must not start a new latch.
            self.page.evaluate("""() => {
              const l = latchMic.latch;
              if (l.stopping) document.getElementById('latchBtn').click();
            }""")
        marker = before
        deadline = time.time() + 10
        while "page reports user stopped" not in self.new_logs(marker):
            assert time.time() < deadline, "App did not receive the page's stop notification"
            time.sleep(0.5)
        print(f"PASS release via {button}: {json.dumps(first)}", flush=True)
        return marker

    def run(self):
        unlock()
        self.connect()
        s = self.wait(lambda s: s.get("ready") and s.get("joined"), "joined page")
        assert s["room"] == ROOM, f"Wrong test channel: {s}"
        assert s["unlatchExists"], "Live web page does not contain UNLATCH"
        time.sleep(2)

        print("=== Latch toggle after two completed segments ===", flush=True)
        self.start_two_segments()
        marker = self.release("latchBtn", double=True)
        self.monitor("toggle", marker)

        print("=== UNLATCH after two completed segments and background handback ===", flush=True)
        self.start_two_segments()
        before_lock = logs()
        lock()
        deadline = time.time() + 30
        while "MediaRecorder started:" not in self.new_logs(before_lock):
            if time.time() > deadline:
                raise AssertionError("Native background recording did not start")
            time.sleep(1)
        unlock()
        self.wait(lambda s: s.get("latched") and s.get("state") == "listening", "latch resumed after unlock", 45)
        assert self.snap()["unlatchVisible"], "UNLATCH missing after background handback"
        screenshot("release-before-unlatch")
        marker = self.release("unlatchBtn")
        # Hard stop must be idempotent.
        self.page.evaluate("() => { latchMic.latch.unlatch('emulator-repeat'); }")
        self.monitor("unlatch", marker)

        print("=== UNLATCH while the native background engine is active ===", flush=True)
        self.wait(lambda s: not s["latched"] and not s["stopping"], "idle", 90)
        self.tap("latchBtn")
        self.wait(lambda s: s.get("latched") and s.get("state") == "listening", "listening", 30)
        before_lock = logs()
        lock()
        deadline = time.time() + 30
        while "[LatchEngine] floor granted" not in self.new_logs(before_lock):
            if time.time() > deadline:
                raise AssertionError("Native engine did not take the floor")
            time.sleep(1)
        marker = logs()
        # The screen is locked here, so invoke the same button through the WebView.
        self.page.evaluate("document.getElementById('unlatchBtn').click()")
        deadline = time.time() + 20
        while "stopping native engine: user-stopped-in-page" not in self.new_logs(marker):
            if time.time() > deadline:
                raise AssertionError("UNLATCH did not stop the native background engine")
            time.sleep(1)
        start = time.time()
        while time.time() - start < 5:
            self.assert_released(marker, time.time() - start, locked=True)
            time.sleep(1)
        # Monitor performs its own lock cycle; keep the screen state known by waking first.
        unlock()
        new = self.new_logs(marker)
        print("Native engine stop confirmed via UNLATCH", flush=True)
        self.monitor("unlatch-native", marker)
        assert "stopping native engine: user-stopped-in-page" in self.new_logs(marker)
        print("PASS unlatch-native: native background engine stopped and did not restart", flush=True)

if True:
    t = Test(None)
    try:
        t.run()
        print("ALL EMULATOR RELEASE TESTS PASSED", flush=True)
    except Exception:
        screenshot("release-failure")
        raise
    finally:
        try:
            unlock()
            if t.page:
                t.page.evaluate("() => { const l=window.latchMic && latchMic.latch; if(l && (l.latched || l.segment)) { if(window.SanketNative) SanketNative.userStopped(); l.unlatch && l.unlatch('emulator-cleanup'); } }")
        except Exception as e:
            print("Cleanup warning:", type(e).__name__, flush=True)
        with open(f"{ART}/release-logcat.txt", "w") as f:
            f.write(logs())
