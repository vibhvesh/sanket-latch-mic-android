#!/usr/bin/env python3
"""v2.1.2 regression scenarios: lock without any prior manual release, UNLATCH, re-lock, toggle release, double lock."""
import json, os, subprocess, sys, time, urllib.request
import emulator_webview

PKG = "com.sanketptt.latchmic"
ART = "emulator-artifacts"
ROOM = os.environ.get("TEST_ROOM", "RM-5ZTR")
RELAY = "https://relay.canberravision.com"
os.makedirs(ART, exist_ok=True)

def adb(*args, check=True):
    p = subprocess.run(["adb", *args], capture_output=True, timeout=60)
    if check and p.returncode:
        raise RuntimeError(f"adb {args[0]} failed: {p.stderr.decode(errors='replace')}")
    return p.stdout.decode(errors="replace")

def request(path, token=None, data=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    last = None
    for attempt in range(5):
        try:
            req = urllib.request.Request(RELAY + path, data=json.dumps(data).encode() if data is not None else None, headers=headers)
            with urllib.request.urlopen(req, timeout=30) as r:
                return json.load(r)
        except Exception as e:
            last = e
            time.sleep(3)
    raise last

login = request("/api/auth/login", data={"email": os.environ["TEST_RELAY_EMAIL"], "password": os.environ["TEST_RELAY_PASSWORD"]})
TOKEN = login["token"]
USER = login.get("user", {}).get("username", "").lower()

def clips():
    return request(f"/api/rooms/{ROOM}/clips", TOKEN).get("clips", [])

def speaker():
    sp = request(f"/api/rooms/{ROOM}", TOKEN)["room"].get("speaker")
    return (sp.get("username") or "?") if sp else None

def diag():
    return adb("shell", "run-as", PKG, "cat", "files/diagnostics.log", check=False)

def screen_on():
    out = adb("shell", "dumpsys", "power", check=False)
    return "mWakefulness=Awake" in out

def lock():
    if not screen_on():
        raise AssertionError("screen already off before lock")
    adb("shell", "input", "keyevent", "26")
    time.sleep(2)
    if screen_on():
        raise AssertionError("screen did not turn off")
    print("screen LOCKED", flush=True)

PIN = "1234"
PIN_ENABLED = False

def keyguard_locked():
    out = adb("shell", "dumpsys", "window", check=False)
    kg = adb("shell", "dumpsys", "keyguard", check=False)
    return ("isKeyguardShowing=true" in kg) or ("mShowingLockscreen=true" in kg) or ("isStatusBarKeyguard=true" in out) \
        or ("mDreamingLockscreen=true" in out) or ("KeyguardShowing=true" in out) or ("showing=true" in kg and "secure" in kg)

def pin_pad():
    """Return on-screen PIN button centers from the accessibility tree, if available."""
    import re, xml.etree.ElementTree as ET
    try:
        adb("shell", "uiautomator", "dump", "/sdcard/unlock-ui.xml", check=False)
        xml = adb("shell", "cat", "/sdcard/unlock-ui.xml", check=False)
        root = ET.fromstring(xml[xml.index("<hierarchy>"):xml.rindex("</hierarchy>") + len("</hierarchy>")])
    except Exception:
        return {}
    buttons = {}
    for n in root.iter("node"):
        rid = n.get("resource-id", "").split("/")[-1]
        text = n.get("text", "")
        b = re.findall(r"[0-9]+", n.get("bounds", ""))
        if len(b) != 4:
            continue
        x1, y1, x2, y2 = map(int, b)
        if x2 <= x1 or y2 <= y1:
            continue
        center = ((x1 + x2) // 2, (y1 + y2) // 2)
        if re.fullmatch(r"key[0-9]", rid):
            buttons[rid[-1]] = center
        elif rid == "key_enter":
            buttons["enter"] = center
        elif n.get("package") == "com.android.systemui" and re.fullmatch(r"[0-9]", text):
            buttons.setdefault(text, center)
    return buttons

def keyguard_details():
    out = adb("shell", "dumpsys", "window", check=False)
    keys = ("isStatusBarKeyguard=", "mDreamingLockscreen=", "KeyguardShowing=", "isKeyguardShowing=", "mShowingLockscreen=")
    return " | ".join(sorted(set(l.strip() for l in out.splitlines() if any(k in l for k in keys))))

def unlock_pin():
    # Pixel 6 emulator, 1080x2400. Fixed coordinates are a fallback when the
    # accessibility tree does not expose the system lock screen.
    fallback = {
        "1": (267, 1145), "2": (542, 1149), "3": (817, 1149),
        "4": (270, 1402), "5": (543, 1401), "6": (814, 1404),
        "7": (269, 1646), "8": (541, 1655), "9": (816, 1652),
        "0": (541, 1908), "delete": (270, 1905), "enter": (819, 1905),
    }
    for attempt in range(3):
        adb("shell", "input", "keyevent", "224", check=False)
        time.sleep(2)
        if not keyguard_locked():
            break
        adb("shell", "input", "keyevent", "82", check=False)
        time.sleep(1)
        adb("shell", "wm", "dismiss-keyguard", check=False)
        time.sleep(1)
        pad = pin_pad()
        if not all(d in pad for d in set(PIN)):
            adb("shell", "input", "swipe", "540", "1800", "540", "600", "300", check=False)
            time.sleep(2)
            pad = pin_pad()
        if not keyguard_locked():
            break
        found = all(d in pad for d in set(PIN))
        print(f"PIN unlock attempt {attempt + 1}: on-screen keypad {'found' if found else 'not found, using Pixel 6 coordinates'}; {keyguard_details()}", flush=True)
        shot(f"D-pin-attempt-{attempt + 1}")
        if attempt < 2:
            buttons = dict(fallback)
            if found:
                buttons.update(pad)
            for _ in range(len(PIN)):
                x, y = buttons["delete"]
                adb("shell", "input", "tap", str(x), str(y), check=False)
                time.sleep(0.15)
            for d in PIN:
                x, y = buttons[d]
                adb("shell", "input", "tap", str(x), str(y), check=False)
                time.sleep(0.4)
            if keyguard_locked():
                x, y = buttons["enter"]
                adb("shell", "input", "tap", str(x), str(y), check=False)
        else:
            # A second key-event attempt unlocked the emulator in a previous run,
            # after the PIN pad was already open.
            for _ in range(len(PIN)):
                adb("shell", "input", "keyevent", "67", check=False)
            for d in PIN:
                adb("shell", "input", "keyevent", str(7 + int(d)), check=False)
                time.sleep(0.4)
            adb("shell", "input", "keyevent", "66", check=False)
        time.sleep(2)
        print(f"PIN unlock attempt {attempt + 1}: keyguard_showing={keyguard_locked()}; {keyguard_details()}", flush=True)
        if not keyguard_locked():
            break

def unlock():
    adb("shell", "input", "keyevent", "224", check=False)
    time.sleep(1)
    if PIN_ENABLED:
        unlock_pin()
        time.sleep(1)
        print("screen UNLOCK requested (awake=%s, keyguard_showing=%s)" % (screen_on(), keyguard_locked()), flush=True)
        return
    adb("shell", "wm", "dismiss-keyguard", check=False)
    adb("shell", "input", "keyevent", "82", check=False)
    time.sleep(2)
    print("screen UNLOCKED (awake=%s)" % screen_on(), flush=True)

def shot(name):
    p = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=40)
    open(f"{ART}/{name}.png", "wb").write(p.stdout)

SNAP = """(() => {
 const a = window.latchMic, l = a && a.latch;
 if (!l) return {ready:false};
 const s = l.snapshot();
 const st = l.sender && l.sender.stream;
 return {ready:true, joined:!!a.joined, room:a.room && a.room.roomId, latched:!!s.latched, mode:s.mode, state:s.state,
   stopping:!!s.stopping, segments:s.segments,
   micLive:!!(st && st.getTracks().some(t => t.readyState === 'live')),
   hardMuted: !!(a.player && a.player.hardMuted), hold: !!window.__sanketNativeHold, owner: window.__sanketOwner || 'page'};
})()"""

class Page:
    def __init__(self):
        self.p = None
    def snap(self):
        for i in range(4):
            try:
                if self.p is None:
                    self.p = emulator_webview.connect()
                return self.p.evaluate(SNAP) or {}
            except Exception as e:
                emulator_webview.close(self.p)
                self.p = None
                err = e
                time.sleep(1.5)
        return {"connectionError": type(err).__name__}
    def click(self, el):
        if self.p is None:
            self.p = emulator_webview.connect()
        emulator_webview.click(self.p, el)
    def wait(self, pred, desc, timeout=120):
        end = time.time() + timeout
        last = None
        while time.time() < end:
            last = self.snap()
            if pred(last):
                return last
            time.sleep(1)
        raise AssertionError(f"Timed out waiting for {desc}; last={last}")

def since(marker):
    cur = diag()
    if marker and marker in cur:
        return cur[cur.index(marker) + len(marker):]
    if marker:
        lines = marker.splitlines()
        if lines and lines[-1] in cur:
            i = cur.rfind(lines[-1]); return cur[i + len(lines[-1]):]
    return cur

def mark():
    d = diag().rstrip("\n")
    return d

STOP_LINES = ["stopping native engine: user-stopped-in-page", "stopping native engine: engine-idle", "page reports user stopped",
              "user stopped from page", "handoff aborted", "notification Stop tapped", "latch stopped itself"]

def assert_native_running(new, label, allow_handback=False):
    bad = [l for l in STOP_LINES if l in new]
    if not allow_handback and "stopping native engine" in new:
        bad.append("stopping native engine")
    if bad:
        raise AssertionError(f"{label}: native latch stopped while locked: {bad}\n{new}")

def wait_native_floor(marker, label, timeout=60):
    end = time.time() + timeout
    while time.time() < end:
        new = since(marker)
        if "[LatchEngine] floor granted" in new:
            print(f"{label}: native engine took the floor", flush=True)
            return new
        time.sleep(1)
    raise AssertionError(f"{label}: native engine did not take the floor\n{since(marker)}")

def locked_monitor(marker, label, seconds, before_ids):
    start = time.time()
    floor_seen_native = False
    while time.time() - start < seconds:
        time.sleep(10)
        new = since(marker)
        assert_native_running(new, label)
        if "starting native engine" not in new:
            raise AssertionError(f"{label}: native engine never started\n{new}")
        sp = speaker()
        t = int(time.time() - start)
        print(f"{label}: locked T+{t}s speaker={sp} nativeFloorGrants={new.count('[LatchEngine] floor granted')} clipsSavedLines={new.count('clip saved tx=')}", flush=True)
        if sp and sp.lower() == USER:
            floor_seen_native = True
    if not floor_seen_native:
        raise AssertionError(f"{label}: relay never showed the test user holding the floor while locked")
    new = since(marker)
    assert_native_running(new, label)
    # wait for clip upload (relay can be slow)
    end = time.time() + 90
    newclips = []
    while time.time() < end:
        newclips = [c for c in clips() if c["clipId"] not in before_ids and c.get("username", "").lower() == USER]
        if newclips and "POST /api/rooms/" in new and "clips -> HTTP 201" in since(marker):
            break
        time.sleep(5)
        new = since(marker)
    if not newclips:
        raise AssertionError(f"{label}: no clip uploaded while locked")
    for c in newclips:
        print(f"{label}: clip {c['clipId']} tx={c.get('transmissionId')} dur={c.get('durationMs')}ms mime={c.get('mimeType')} bytes={c.get('byteSize')} status={c.get('transcriptionStatus')}", flush=True)
    if "clips -> HTTP 201" not in since(marker):
        raise AssertionError(f"{label}: no HTTP 201 clip upload logged by native engine")
    return newclips

def save_diag(name):
    open(f"{ART}/{name}.log", "w").write(diag())

def main():
    page = Page()
    unlock()
    s = page.wait(lambda s: s.get("ready") and s.get("joined"), "joined page", 180)
    assert s["room"] == ROOM, s
    if s.get("latched"):
        page.click("unlatchBtn")
        page.wait(lambda s: not s.get("latched") and not s.get("stopping"), "idle", 60)
    results = {}

    print("=== SCENARIO A: latch on, lock (no prior manual release), stay locked 90 s ===", flush=True)
    before_ids = {c["clipId"] for c in clips()}
    page.click("latchBtn")
    s = page.wait(lambda s: s.get("latched") and s.get("state") == "listening", "page latch listening", 120)
    print("A: page latched", json.dumps(s), flush=True)
    time.sleep(4)
    marker = mark()
    lock()
    wait_native_floor(marker, "A")
    new = since(marker)
    for line in new.splitlines():
        if any(k in line for k in ["SCREEN_OFF", "onStop", "handoff", "page mic", "native engine", "MediaRecorder started", "floor granted", "page state"]):
            print("   ", line, flush=True)
    got = locked_monitor(marker, "A", 90, before_ids)
    results["A_locked_clips"] = [c["clipId"] for c in got]
    shot("A-locked")
    unlock()
    s = page.wait(lambda s: s.get("latched") and s.get("state") == "listening", "A: page re-latched after unlock", 120)
    new = since(marker)
    assert "resume latch in page -> \"re-latched\"" in new or s.get("latched"), "A: no handback"
    print("A: PASS unlocked, page re-latched", json.dumps(s), flush=True)
    for line in new.splitlines():
        if any(k in line for k in ["handback", "resume latch", "stopping native", "page mic"]):
            print("   ", line, flush=True)
    shot("A-unlocked")

    print("=== SCENARIO B1: UNLATCH after unlock, stays off 30 s ===", flush=True)
    time.sleep(3)
    marker = mark()
    page.click("unlatchBtn")
    page.wait(lambda s: not s.get("latched") and not s.get("stopping") and s.get("state") == "idle", "B1 idle after UNLATCH", 90)
    start = time.time()
    while time.time() - start < 30:
        time.sleep(3)
        s = page.snap()
        if s.get("latched") or s.get("micLive"):
            raise AssertionError(f"B1: latch came back after UNLATCH: {s}")
        sp = speaker()
        if sp and sp.lower() == USER and time.time() - start > 8:
            raise AssertionError("B1: test user still holds the floor after UNLATCH")
    new = since(marker)
    if "starting native engine" in new or "resume latch in page" in new:
        raise AssertionError("B1: native restarted after UNLATCH\n" + new)
    print("B1: PASS UNLATCH released and stayed off 30 s", flush=True)

    print("=== SCENARIO B2: latch again, lock, unlock ===", flush=True)
    page.click("latchBtn")
    page.wait(lambda s: s.get("latched") and s.get("state") == "listening", "B2 listening", 120)
    time.sleep(3)
    marker = mark()
    lock()
    wait_native_floor(marker, "B2")
    time.sleep(20)
    assert_native_running(since(marker), "B2")
    unlock()
    s = page.wait(lambda s: s.get("latched") and s.get("state") == "listening", "B2 re-latched after unlock", 120)
    print("B2: PASS locked native held floor, unlocked re-latched", json.dumps(s), flush=True)

    print("=== SCENARIO B3: Latch toggle release, stays off ===", flush=True)
    time.sleep(3)
    marker = mark()
    page.click("latchBtn")
    page.wait(lambda s: not s.get("latched") and not s.get("stopping") and s.get("state") == "idle", "B3 idle after toggle", 90)
    start = time.time()
    while time.time() - start < 20:
        time.sleep(3)
        s = page.snap()
        if s.get("latched") or s.get("micLive"):
            raise AssertionError(f"B3: latch came back after toggle release: {s}")
    sp = speaker()
    if sp and sp.lower() == USER:
        raise AssertionError("B3: test user still holds the floor after toggle release")
    print("B3: PASS toggle released and stayed off", json.dumps(page.snap()), flush=True)

    print("=== SCENARIO C: lock, unlock, lock, unlock ===", flush=True)
    page.click("latchBtn")
    page.wait(lambda s: s.get("latched") and s.get("state") == "listening", "C listening", 120)
    time.sleep(3)
    for i in (1, 2):
        marker = mark()
        lock()
        wait_native_floor(marker, f"C{i}")
        time.sleep(25)
        new = since(marker)
        assert_native_running(new, f"C{i}")
        sp = speaker()
        print(f"C{i}: locked, speaker={sp}", flush=True)
        if not (sp and sp.lower() == USER):
            raise AssertionError(f"C{i}: floor not held while locked (speaker={sp})")
        unlock()
        s = page.wait(lambda s: s.get("latched") and s.get("state") == "listening", f"C{i} re-latched after unlock", 120)
        print(f"C{i}: PASS re-latched after unlock", json.dumps(s), flush=True)
        time.sleep(4)

    print("=== SCENARIO D: lock, wake to the lock screen and resume the activity WITHOUT unlocking ===", flush=True)
    if not page.snap().get("latched"):
        page.click("latchBtn")
    page.wait(lambda s: s.get("latched") and s.get("state") == "listening", "D listening", 120)
    time.sleep(3)
    # Give the emulator a secure (PIN) keyguard so waking the screen lands on the lock screen.
    global PIN_ENABLED
    out = adb("shell", "locksettings", "set-pin", PIN, check=False)
    PIN_ENABLED = True
    print("D: locksettings set-pin ->", out.strip(), flush=True)
    time.sleep(1)
    marker = mark()
    lock()
    d_native = wait_native_floor(marker, "D")
    time.sleep(8)
    # Wake the screen but stay on the keyguard, then bring the activity to the front behind/over it.
    adb("shell", "input", "keyevent", "224", check=False)
    time.sleep(1.5)
    kg = adb("shell", "dumpsys", "window", check=False)
    locked = ("mDreamingLockscreen=true" in kg) or ("isStatusBarKeyguard=true" in kg) or ("mShowingLockscreen=true" in kg) or ("KeyguardShowing=true" in kg)
    locked = locked or keyguard_locked()
    print(f"D: after wake screen_on={screen_on()} keyguard_showing={locked}", flush=True)
    print("D: keyguard dump:", " | ".join(l.strip() for l in adb("shell", "dumpsys", "keyguard", check=False).splitlines()[:6]), flush=True)
    if not locked:
        raise AssertionError("D: keyguard is not showing after wake; cannot simulate the lock screen")
    adb("shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity", check=False)
    time.sleep(3)
    adb("shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity", check=False)
    t0 = time.time()
    while time.time() - t0 < 40:
        time.sleep(5)
        new = since(marker)
        assert_native_running(new, "D")
        if "Native -> WebView handback" in new:
            raise AssertionError("D: handback happened while the keyguard was still locked\n" + new)
        sp = speaker()
        print(f"D: keyguard T+{int(time.time()-t0)}s speaker={sp} nativeFloorGrants={new.count('[LatchEngine] floor granted')} deferred={new.count('handback deferred')}", flush=True)
    new = since(marker)
    assert_native_running(new, "D")
    if "session owner page -> native" not in new:
        raise AssertionError("D: ownership never moved to native\n" + new)
    # Page must not have re-latched / taken the floor: every clip started while locked must be native (encoder 'android').
    time.sleep(5)
    print("D: diagnostics while on keyguard:\n" + "\n".join(l for l in new.splitlines() if any(k in l for k in ("handback", "owner", "SCREEN", "USER_PRESENT", "activity", "floor granted", "segment end"))), flush=True)
    import re
    d_log = adb("logcat", "-d", "-s", "SanketDiag:V", "LatchMain:V", "LatchWebView:V", check=False)
    open(f"{ART}/D-locked-logcat.txt", "w").write(d_log)
    grants = [m.group(1) for m in re.finditer(r"LatchEngine. floor granted .latch., tx=([0-9a-fA-F-]+)", d_native)]
    assert grants, "D: no native floor grant timestamp"
    lines = d_log.splitlines()
    starts = [i for i, l in enumerate(lines) if "[LatchEngine] floor granted" in l and grants[0] in l]
    assert starts, "D: initial native floor grant missing from logcat"
    d_lines = lines[starts[0]:]
    page_grants = [l for l in d_lines if "[latchmic] floor granted" in l]
    print(f"D: page floor grants while native owned the locked session: {len(page_grants)}", flush=True)
    for l in d_lines:
        if any(k in l for k in ("floor granted", "mic open", "sanket-native-guard", "session owner", "USER_PRESENT")):
            print("   ", l[:240], flush=True)
    assert not page_grants, "D: page took the floor while the keyguard was locked"
    assert keyguard_locked(), "D: keyguard disappeared before the PIN was entered"
    d_page = page.snap()
    print("D: page while keyguard locked", json.dumps(d_page), flush=True)
    if d_page.get("ready"):
        assert d_page.get("owner") == "native" and not d_page.get("latched") and not d_page.get("micLive"), d_page
    shot("D-keyguard")
    unlock()
    if keyguard_locked():
        raise AssertionError("D: emulator is still on the PIN lock screen; test could not unlock it")
    s = page.wait(lambda s: s.get("latched") and s.get("state") == "listening", "D re-latched after unlock", 120)
    print("D: PASS native kept ownership on the keyguard; re-latched after unlock", json.dumps(s), flush=True)
    print("D: locksettings clear ->", adb("shell", "locksettings", "clear", "--old", PIN, check=False).strip(), flush=True)
    PIN_ENABLED = False
    time.sleep(4)
    page.click("unlatchBtn")
    page.wait(lambda s: not s.get("latched") and not s.get("stopping"), "final idle", 90)

    save_diag("scenarios-diagnostics")
    open(f"{ART}/scenarios-logcat.txt", "w").write(adb("logcat", "-d", "-s", "SanketDiag:V", "LatchMain:V", "LatchWebView:V", "AndroidRuntime:E", check=False))
    print("ALL SCENARIOS PASSED", json.dumps(results), flush=True)

if __name__ == "__main__":
    try:
        main()
    except Exception:
        shot("scenarios-failure")
        save_diag("scenarios-diagnostics-failure")
        print("--- diagnostics ---\n" + diag(), flush=True)
        raise
    finally:
        try:
            unlock()
        except Exception:
            pass
