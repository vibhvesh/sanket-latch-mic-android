#!/usr/bin/env python3
"""Debug WebView controls for the emulator tests; no dependency on Android UI dumps."""
import json, os, subprocess, sys, time
from webview_cdp import WebViewCDP

PKG = "com.sanketptt.latchmic"
ROOM = os.environ.get("TEST_ROOM", "RM-5ZTR")

def connect(port=9222):
    p = subprocess.run(["adb", "shell", "pidof", PKG], capture_output=True, timeout=20)
    pids = p.stdout.decode(errors="replace").split()
    if not pids:
        raise RuntimeError("Latch Mic process is not running")
    subprocess.run(["adb", "forward", f"tcp:{port}", f"localabstract:webview_devtools_remote_{pids[0]}"],
                   capture_output=True, timeout=20, check=True)
    return WebViewCDP(port)

def close(page):
    if page is not None:
        try:
            page.sock.close()
        except Exception:
            pass

def click(page, element):
    """Click the same visible, enabled button that a user taps, exactly once."""
    expr = """(() => {
      const e = document.getElementById(%s);
      if (!e) return 'missing';
      if (e.disabled) return 'disabled';
      if (e.classList.contains('hidden') || !e.getClientRects().length) return 'hidden';
      e.scrollIntoView({block:'center'});
      const r = e.getBoundingClientRect();
      const hit = document.elementFromPoint(r.left + r.width/2, r.top + r.height/2);
      if (!hit || !(hit === e || e.contains(hit))) return 'covered';
      e.click();
      return 'clicked';
    })()""" % json.dumps(element)
    result = page.evaluate(expr)
    if result != "clicked":
        raise AssertionError(f"Could not click {element}: {result}")
    print(f"Clicked {element} via WebView", flush=True)

STATE = """(() => {
 const visible = id => { const e=document.getElementById(id); return !!e && !e.classList.contains('hidden') && e.getClientRects().length>0; };
 const a=window.latchMic, l=a && a.latch, b=document.getElementById('latchBtn');
 const s=l && l.snapshot();
 return {loaded:!!a && document.readyState !== "loading", login:visible('loginView'), loginDisabled:!!document.getElementById('loginBtn')?.disabled,
   loginError:document.getElementById('loginErr')?.textContent || '',
   joined:!!(a && a.joined), room:a && a.room && a.room.roomId,
   latched:!!(s && s.latched), state:s ? s.state : '', stopping:!!(s && s.stopping),
   latchReady:!!b && !b.disabled && visible('latchBtn'),
   unlatchVisible:visible('unlatchBtn')};
})()"""

class Session:
    def __init__(self):
        self.page = None

    def state(self):
        try:
            if self.page is None:
                self.page = connect()
            return self.page.evaluate(STATE) or {}
        except Exception as e:
            close(self.page)
            self.page = None
            return {"connectionError": type(e).__name__}

    def wait(self, predicate, desc, timeout=300):
        end = time.time() + timeout
        last = {}
        next_report = time.time() + 20
        while time.time() < end:
            last = self.state()
            if predicate(last):
                return last
            if time.time() >= next_report:
                print(f"Still waiting for {desc}: {json.dumps(last)}", flush=True)
                next_report = time.time() + 20
            time.sleep(1)
        raise AssertionError(f"Timed out waiting for {desc}; last state={last}")

def start(t):
    print("=== 5. Waiting for WebView ===", flush=True)
    s = t.wait(lambda s: s.get("loaded") and (s.get("login") or s.get("joined")), "login form or joined page")
    subprocess.run(["adb", "exec-out", "screencap", "-p"],
                   stdout=open("emulator-artifacts/screen-01-launched.png", "wb"), check=False)
    if s.get("login"):
        print("=== 6. Logging in via WebView form ===", flush=True)
        data = json.dumps({"email": os.environ["TEST_RELAY_EMAIL"], "password": os.environ["TEST_RELAY_PASSWORD"]})
        # Credentials travel only over the local DevTools connection and are never printed.
        try:
            ok = t.page.evaluate("""((d) => {
              for (const [id, value] of [['loginId',d.email],['loginPw',d.password]]) {
                const e=document.getElementById(id);
                e.value=value;
                e.dispatchEvent(new Event('input',{bubbles:true}));
                e.dispatchEvent(new Event('change',{bubbles:true}));
              }
              return true;
            })(%s)""" % data)
        except Exception as e:
            raise RuntimeError("Could not fill the login form: " + type(e).__name__) from None
        assert ok, "Could not fill the login form"
        click(t.page, "loginBtn")

    print("=== 7. Waiting for channel join ===", flush=True)
    def joined(s):
        if s.get("loginError"):
            raise AssertionError("Login failed: " + s["loginError"])
        return s.get("joined") and s.get("room") == ROOM and s.get("latchReady")
    t.wait(joined, "joined test channel")
    print(f"Joined {ROOM}!", flush=True)

    print("=== 8. Clicking Latch Mic ===", flush=True)
    s = t.state()
    assert not s.get("latched"), f"Unexpected active latch before starting: {s}"
    click(t.page, "latchBtn")
    s = t.wait(lambda s: s.get("latched") and s.get("state") == "listening", "WebView latch listening", 90)
    print("WebView latch is LISTENING!", json.dumps(s), flush=True)

def stop(t):
    s = t.wait(lambda s: s.get("joined"), "joined page after unlock", 90)
    assert s.get("latched"), f"Latch did not resume after unlocking: {s}"
    print("PASS lock/unlock: latch resumed on the web page after unlocking", flush=True)
    s = t.wait(lambda s: s.get("unlatchVisible"), "UNLATCH visible", 30)
    click(t.page, "unlatchBtn")
    s = t.wait(lambda s: s.get("joined") and not s.get("latched") and not s.get("stopping") and s.get("state") == "idle",
               "idle after stopping initial latch", 90)
    print("Initial latch stopped:", json.dumps(s), flush=True)

if __name__ == "__main__":
    t = Session()
    try:
        {"start": start, "stop": stop}[sys.argv[1]](t)
    finally:
        close(t.page)
