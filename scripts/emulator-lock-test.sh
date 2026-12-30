#!/usr/bin/env bash
set -euo pipefail

PKG="com.sanketptt.latchmic"
# Dedicated test channel: do not interrupt anyone using VIRTUAL.
export TEST_ROOM="${TEST_ROOM:-RM-5ZTR}"
ART="emulator-artifacts"
mkdir -p "$ART"
export PYTHONPATH="$PWD/scripts/ci-runtime"

collect_failure_diagnostics() {
  local rc=$?
  if [ "$rc" -ne 0 ]; then
    adb exec-out screencap -p > "$ART/screen-final-failure.png" 2>/dev/null || true
    adb logcat -d -s SanketDiag:V LatchMain:V LatchWebView:V AndroidRuntime:E > "$ART/failure-logcat.txt" 2>/dev/null || true
  fi
  return "$rc"
}
trap collect_failure_diagnostics EXIT

echo "=== 1. Waiting for emulator boot ==="
adb wait-for-device
for i in $(seq 1 60); do
  if [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
    break
  fi
  sleep 2
done
sleep 3
adb shell wm dismiss-keyguard || true
adb shell input keyevent 82 || true

# Avoid emulator system "not responding" dialogs covering the app.
adb shell settings put global hide_error_dialogs 1 || true
adb shell settings put global anr_show_background 0 || true

echo "=== 2. Installing debug APK & granting permissions ==="
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant "$PKG" android.permission.RECORD_AUDIO
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
adb shell dumpsys deviceidle whitelist +"$PKG"

echo "=== 3. Fetching baseline clips from $TEST_ROOM ==="
python3 - <<'PY' > "$ART/clips-before.json"
import json, os, urllib.request
req = urllib.request.Request(
    "https://relay.canberravision.com/api/auth/login",
    data=json.dumps({"email": os.environ["TEST_RELAY_EMAIL"], "password": os.environ["TEST_RELAY_PASSWORD"]}).encode(),
    headers={"Content-Type": "application/json"},
    method="POST"
)
with urllib.request.urlopen(req, timeout=20) as r:
    login = json.loads(r.read())
tok = login["token"]
user = login.get("user", {}).get("username", "")
req2 = urllib.request.Request(
    "https://relay.canberravision.com/api/rooms/" + os.environ["TEST_ROOM"] + "/clips",
    headers={"Authorization": "Bearer " + tok}
)
with urllib.request.urlopen(req2, timeout=20) as r:
    clips = json.loads(r.read()).get("clips", [])
print(json.dumps({"username": user, "clipIds": [c.get("clipId") for c in clips], "count": len(clips)}))
PY
cat "$ART/clips-before.json"

echo "=== 4. Launching MainActivity ==="
adb logcat -c
python3 - <<'PYGUARD'
import json, os, urllib.request, sys
base = "https://relay.canberravision.com"
def call(path, data=None, token=None):
    h = {"Content-Type": "application/json"}
    if token: h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(base + path, data=json.dumps(data).encode() if data else None, headers=h)
    with urllib.request.urlopen(req, timeout=20) as r: return json.load(r)
t = call("/api/auth/login", {"email": os.environ["TEST_RELAY_EMAIL"], "password": os.environ["TEST_RELAY_PASSWORD"]})["token"]
r = call("/api/rooms/" + os.environ["TEST_ROOM"], token=t)["room"]
if r.get("speaker"):
    sys.exit("Test channel is busy; not interrupting its speaker")
print("Test channel is free:", os.environ["TEST_ROOM"])
PYGUARD
adb shell am start -n "$PKG/.ui.MainActivity" --es debugRoom "$TEST_ROOM"

find_node_center() {
  local target="$1"
  adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 || return 1
  adb pull /sdcard/window_dump.xml /tmp/window_dump.xml >/dev/null 2>&1 || return 1
  python3 - "$target" <<'PY'
import re, sys, subprocess, xml.etree.ElementTree as ET
target = sys.argv[1]
tree = ET.parse("/tmp/window_dump.xml")
nodes = list(tree.iter("node"))
# Dismiss only the emulator launcher's own ANR dialog.
if any(n.attrib.get("text", "").startswith("Pixel Launcher") and "responding" in n.attrib.get("text", "") for n in nodes):
    for n in nodes:
        if n.attrib.get("resource-id") == "android:id/aerr_wait":
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.attrib.get("bounds", ""))
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                subprocess.run(["adb", "shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2)], check=False)
    sys.exit(1)
for node in tree.iter("node"):
    rid = node.attrib.get("resource-id", "")
    txt = node.attrib.get("text", "")
    desc = node.attrib.get("content-desc", "")
    if rid == target or rid.endswith("/" + target) or txt == target or desc == target:
        bounds = node.attrib.get("bounds", "")
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            print((x1 + x2) // 2, (y1 + y2) // 2)
            sys.exit(0)
sys.exit(1)
PY
}

echo "=== 5. Waiting for WebView UI ==="
LOGIN_COORDS=""
LATCH_COORDS=""
for i in $(seq 1 30); do
  if LOGIN_COORDS=$(find_node_center "loginId"); then
    echo "Found loginId at $LOGIN_COORDS"
    break
  fi
  if LATCH_COORDS=$(find_node_center "latchBtn"); then
    echo "Already logged in, found latchBtn at $LATCH_COORDS"
    break
  fi
  sleep 2
done
adb exec-out screencap -p > "$ART/screen-01-launched.png" || true

if [ -n "$LOGIN_COORDS" ]; then
  echo "=== 6. Logging in via WebView form ==="
  adb shell input tap $LOGIN_COORDS
  sleep 1
  adb shell input text "$TEST_RELAY_EMAIL"
  sleep 1
  PW_COORDS=$(find_node_center "loginPw")
  adb shell input tap $PW_COORDS
  sleep 1
  adb shell input text "$TEST_RELAY_PASSWORD"
  sleep 1
  adb shell input keyevent 111 || true
  sleep 1
  BTN_COORDS=$(find_node_center "loginBtn" || find_node_center "Sign in")
  adb shell input tap $BTN_COORDS
  sleep 3
fi

echo "=== 7. Waiting for channel join ==="
for i in $(seq 1 25); do
  if adb logcat -d -s SanketDiag:V | grep -q "joined=true"; then
    echo "Joined $TEST_ROOM!"
    break
  fi
  sleep 2
done

echo "=== 8. Tapping Latch Mic ==="
LATCH_COORDS=""
for i in $(seq 1 15); do
  if LATCH_COORDS=$(find_node_center "latchBtn"); then
    break
  fi
  sleep 2
done
if [ -z "$LATCH_COORDS" ]; then
  echo "ERROR: Could not find latchBtn in UI hierarchy"
  cp /tmp/window_dump.xml "$ART/window_dump_fail.xml" || true
  exit 1
fi
echo "Tapping latchBtn at $LATCH_COORDS"
adb shell input tap $LATCH_COORDS

for i in $(seq 1 20); do
  if adb logcat -d -s SanketDiag:V | grep -q "latched=true mode=latch state=listening"; then
    echo "WebView latch is LISTENING!"
    break
  fi
  sleep 2
done
adb exec-out screencap -p > "$ART/screen-02-latched.png" || true

echo "=== 9. LOCKING SCREEN (input keyevent 26) ==="
adb shell input keyevent 26
sleep 5
adb shell dumpsys power | grep -E "mWakefulness=|Display Power" || true
adb exec-out screencap -p > "$ART/screen-03-locked.png" || true

echo "=== 10. Waiting 100s while screen is LOCKED ==="
for t in 20 40 60 80 100; do
  sleep 20
  echo "--- Locked T+${t}s ---"
  adb shell dumpsys activity services "$PKG" | grep -E "ServiceRecord|isForeground|foregroundId" || true
  adb logcat -d -s SanketDiag:V | tail -n 8 || true
done

echo "=== 11. Collecting diagnostics while still locked ==="
adb shell dumpsys activity services "$PKG" > "$ART/fgs-dumpsys.txt"
adb shell run-as "$PKG" cat files/diagnostics.log > "$ART/diagnostics.log" || true
adb logcat -d -s SanketDiag:V LatchMain:V KeepAliveService:V SanketNative:V LatchWebView:V > "$ART/logcat.txt"

echo "=== 12. Unlocking screen & verifying handback ==="
adb shell input keyevent 224 || true
sleep 1
adb shell wm dismiss-keyguard || true
adb shell input keyevent 82 || true
sleep 6
adb exec-out screencap -p > "$ART/screen-04-unlocked.png" || true
adb shell run-as "$PKG" cat files/diagnostics.log > "$ART/diagnostics-after-unlock.log" || true

echo "=== 13. Stopping latch cleanly ==="
adb shell am startservice -a "$PKG.STOP_LATCH" "$PKG/.service.KeepAliveService" || true
sleep 2

echo "=== 14. Verifying FGS, diagnostics, and uploaded clips ==="
python3 - <<'PY'
import json, os, sys, urllib.request

diag = open("emulator-artifacts/diagnostics.log").read()
fgs = open("emulator-artifacts/fgs-dumpsys.txt").read()
before = json.load(open("emulator-artifacts/clips-before.json"))
before_ids = set(before["clipIds"])
username = before["username"]

print("--- Diagnostics Log ---")
print(diag)

errors = []
if "startForeground OK" not in diag:
    errors.append("Missing 'startForeground OK' in diagnostics.log")
if "starting WebView -> Native handoff" not in diag:
    errors.append("Missing 'starting WebView -> Native handoff' in diagnostics.log")
if "MediaRecorder started:" not in diag:
    errors.append("Missing 'MediaRecorder started:' in diagnostics.log")
if "[LatchEngine] floor granted (latch)" not in diag:
    errors.append("Missing '[LatchEngine] floor granted (latch)' in diagnostics.log")
if "isForeground=true" not in fgs:
    errors.append("FGS not running (missing isForeground=true in dumpsys)")

req = urllib.request.Request(
    "https://relay.canberravision.com/api/auth/login",
    data=json.dumps({"email": os.environ["TEST_RELAY_EMAIL"], "password": os.environ["TEST_RELAY_PASSWORD"]}).encode(),
    headers={"Content-Type": "application/json"},
    method="POST"
)
with urllib.request.urlopen(req, timeout=20) as r:
    tok = json.loads(r.read())["token"]

req2 = urllib.request.Request(
    "https://relay.canberravision.com/api/rooms/" + os.environ["TEST_ROOM"] + "/clips",
    headers={"Authorization": "Bearer " + tok}
)
with urllib.request.urlopen(req2, timeout=20) as r:
    clips = json.loads(r.read()).get("clips", [])

new_clips = [c for c in clips if c.get("clipId") not in before_ids and c.get("username", "").lower() == username.lower()]
with open("emulator-artifacts/clips-after.json", "w") as f:
    json.dump({"newClips": new_clips, "totalClips": len(clips)}, f, indent=2)

print(f"New clips uploaded while locked: {len(new_clips)}")
for c in new_clips:
    print({k: c.get(k) for k in ["clipId", "username", "mimeType", "durationMs", "transcriptionStatus", "transcript"]})

if len(new_clips) < 1:
    errors.append("Expected at least 1 new clip uploaded while screen was locked")

if errors:
    print("LOCKED-SCREEN TEST FAILED:")
    for e in errors:
        print(" -", e)
    sys.exit(1)

print("LOCKED-SCREEN EMULATOR TEST PASSED!")
PY

echo "=== 15. Testing manual latch release and UNLATCH ==="
python3 scripts/emulator-release-test.py
