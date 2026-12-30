package com.sanketptt.latchmic.web

/**
 * JavaScript injected into the web page by the app. Nothing here changes the web repo:
 * the browser version never sees this code.
 */
object PageScripts {

    /**
     * Runs at document start (before the page's own modules):
     *  - pins document.visibilityState='visible' / document.hidden=false and swallows
     *    visibilitychange / pagehide / freeze events so Chromium backgrounding doesn't
     *    trigger the page's own disconnect/release handlers,
     *  - makes the page's Screen Wake Lock usage harmless (resolves with a dummy lock),
     *  - keeps the login across app restarts (mirrors sessionStorage token to localStorage),
     *  - reports latch / channel / auth state to the native bridge for seamless background handoff.
     */
    val DOCUMENT_START = """
(function () {
  if (window.__sanketNativeInstalled) return;
  window.__sanketNativeInstalled = true;
  var TK = 'latchmic_token', UK = 'latchmic_user';

  // 0) Visibility / lifecycle mitigations so hidden WebView does not trigger pagehide/visibility handlers.
  try {
    Object.defineProperty(Document.prototype, 'hidden', { get: function () { return false; }, configurable: true });
    Object.defineProperty(Document.prototype, 'visibilityState', { get: function () { return 'visible'; }, configurable: true });
    Object.defineProperty(document, 'hidden', { get: function () { return false; }, configurable: true });
    Object.defineProperty(document, 'visibilityState', { get: function () { return 'visible'; }, configurable: true });
  } catch (e) {}
  try {
    var swallow = function (e) {
      try { e.stopImmediatePropagation(); } catch (err) {}
    };
    window.addEventListener('pagehide', swallow, true);
    window.addEventListener('freeze', swallow, true);
    document.addEventListener('visibilitychange', swallow, true);
    document.addEventListener('freeze', swallow, true);
  } catch (e) {}

  // 1) Screen Wake Lock: the native app holds its own locks; give the page a harmless dummy.
  try {
    var dummy = function () {
      var listeners = [];
      return {
        released: false, type: 'screen',
        release: function () { this.released = true; listeners.forEach(function (f) { try { f(); } catch (e) {} }); return Promise.resolve(); },
        addEventListener: function (t, f) { if (t === 'release') listeners.push(f); },
        removeEventListener: function () {},
        onrelease: null
      };
    };
    var wl = { request: function () { return Promise.resolve(dummy()); } };
    try { Object.defineProperty(Navigator.prototype, 'wakeLock', { get: function () { return wl; }, configurable: true }); }
    catch (e) { try { Object.defineProperty(navigator, 'wakeLock', { value: wl, configurable: true }); } catch (e2) {} }
  } catch (e) {}

  // 2) Login persistence: restore token from localStorage before the page reads sessionStorage.
  try {
    if (!sessionStorage.getItem(TK) && localStorage.getItem(TK)) {
      sessionStorage.setItem(TK, localStorage.getItem(TK));
      var u = localStorage.getItem(UK);
      if (u) sessionStorage.setItem(UK, u);
    }
  } catch (e) {}
  document.addEventListener('click', function (e) {
    var t = e.target;
    var btn = t && t.closest ? t.closest('#logoutBtn') : null;
    if (btn) { try { localStorage.removeItem(TK); localStorage.removeItem(UK); } catch (err) {} }
    var lb = t && t.closest ? t.closest('#latchBtn') : null;
    if (lb) { setTimeout(report, 80); }
  }, true);

  // 2b) While the native background engine holds the latch (screen locked), keep page playback hard-muted.
  try {
    setInterval(function () {
      try {
        if (!window.__sanketNativeHold) return;
        var p = window.latchMic && window.latchMic.player;
        if (p && p.setHardMute && !p.hardMuted) p.setHardMute(true);
      } catch (e) {}
    }, 400);
  } catch (e) {}

  // 2c) Ownership guard. While the native background engine owns the latch session (owner=native),
  // the page must never latch or request the floor by itself: not on a socket reconnect
  // (connect handler calls requestFloor when latched), not on a queued tap, not on any resume path.
  // Only the native side may hand ownership back (RESUME_FROM_NATIVE sets owner=page first).
  try {
    window.__sanketOwner = window.__sanketOwner || 'page';
    var ownerNative = function () { return window.__sanketOwner === 'native'; };
    var nativeLog = function (m) { try { console.log('[sanket-native-guard] ' + m); } catch (e) {} };
    var forcePageOff = function (why) {
      try {
        var a = window.latchMic, l = a && a.latch;
        if (!l) return;
        if (l.latched || l.segment || l.requesting) {
          nativeLog('owner=native: stopping page latch (' + why + ')');
          l.latched = false;
          clearTimeout(l.retryTimer); l.retryTimer = null;
          Promise.resolve(l.stop('native-owner')).catch(function () {});
        }
      } catch (e) {}
    };
    window.__sanketForcePageOff = forcePageOff;
    var installedFor = null;
    var installGuard = function () {
      try {
        var a = window.latchMic, l = a && a.latch;
        if (!l || installedFor === l) return;
        installedFor = l;
        var wrap = function (name) {
          var orig = l[name];
          if (typeof orig !== 'function') return;
          l[name] = function () {
            if (ownerNative()) {
              nativeLog('blocked ' + name + ' while owner=native');
              forcePageOff('blocked ' + name);
              return Promise.resolve();
            }
            return orig.apply(this, arguments);
          };
        };
        wrap('start');
        wrap('latchOn');
        wrap('requestFloor');
        nativeLog('latch guard installed');
      } catch (e) {}
    };
    window.__sanketSetOwner = function (o) {
      window.__sanketOwner = (o === 'native') ? 'native' : 'page';
      installGuard();
      if (ownerNative()) { window.__sanketNativeHold = true; forcePageOff('owner set native'); }
      return window.__sanketOwner;
    };
    setInterval(function () {
      installGuard();
      if (ownerNative()) forcePageOff('watchdog');
    }, 500);
  } catch (e) {}

  // 3) State + auth watcher -> SanketNative bridge.
  var last = '';
  var lastAuth = '';
  function report() {
    try {
      var t = sessionStorage.getItem(TK);
      if (t) { localStorage.setItem(TK, t); localStorage.setItem(UK, sessionStorage.getItem(UK) || ''); }
    } catch (e) {}
    try {
      var a = window.latchMic;
      var l = a && a.latch;
      var txt = function (id) { var el = document.getElementById(id); return el ? (el.textContent || '').trim() : ''; };
      var maxEl = document.getElementById('maxMinutes');
      var maxMin = maxEl ? parseInt(maxEl.value || '10', 10) : 10;
      if (isNaN(maxMin) || maxMin < 0) maxMin = 10;
      var roomId = (a && a.room && a.room.roomId) || '';
      var roomName = (a && a.room && a.room.roomName) || txt('channelName');
      var maxPtt = (a && a.room && Number(a.room.maxPttSeconds)) || 60;
      var userId = (a && a.user && (a.user.userId || a.user.id)) || '';
      var token = (a && a.token) || sessionStorage.getItem(TK) || localStorage.getItem(TK) || '';

      if (window.SanketNative && window.SanketNative.setAuth) {
        var authKey = token + '|' + userId + '|' + roomId + '|' + roomName + '|' + maxPtt + '|' + maxMin;
        if (authKey !== lastAuth) {
          lastAuth = authKey;
          window.SanketNative.setAuth(token, userId, roomId, roomName, maxPtt, maxMin);
        }
      }

      var s = {
        loggedIn: !!token,
        joined: !!(a && a.joined),
        channel: roomName,
        roomId: roomId,
        channelState: txt('channelState'),
        latched: !!(l && l.latched),
        mode: (l && l.mode) || '',
        state: (l && l.state) || '',
        status: txt('statusMsg')
      };
      var key = JSON.stringify(s);
      if (key !== last && window.SanketNative) {
        last = key;
        window.SanketNative.latchState(s.latched);
        window.SanketNative.status(key);
      }
    } catch (e) {}
  }
  setInterval(report, ${WebConfig.WATCH_INTERVAL_MS});
  document.addEventListener('DOMContentLoaded', report);
})();
""".trimIndent()

    /** Stop action from the notification: release latch / PTT exactly as the page's own buttons do. */
    val STOP = """
(function () {
  try {
    var a = window.latchMic;
    var l = a && a.latch;
    window.__sanketNativeHold = false;
    window.__sanketOwner = 'page';
    if (l && (l.latched || l.segment || l.stopping)) { (l.unlatch ? l.unlatch('native-stop') : l.stop('native-stop')); return 'stopped'; }
    return 'idle';
  } catch (e) { return 'error: ' + e.message; }
})();
""".trimIndent()

    /**
     * Release the WebView's latch/mic so the native background engine can take over cleanly.
     * Marks the release as a native handoff (never a user stop), keeps playback hard-muted while
     * native transmits, and closes the page microphone as soon as the segment recorder has stopped
     * (the page's own stop() only closes it after the ptt:release ack and token cleanup).
     */
    val HANDOFF_TO_NATIVE = """
(function () {
  try {
    window.__sanketNativeHold = true;
    window.__sanketOwner = 'native';
    window.__sanketHandoffAt = Date.now();
    var a = window.latchMic;
    var l = a && a.latch;
    try {
      var p = a && a.player;
      if (p && p.setHardMute) p.setHardMute(true);
    } catch (e) {}
    if (!l) return 'no-latch';
    var closePageMic = function () {
      try { if (l.sender) { l.sender.stopAll(); l.sender.closeMic(); } } catch (e) {}
      try { if (l.meter && l.meter.stopMeter) l.meter.stopMeter(); } catch (e) {}
      try { if (l.onMicStream) l.onMicStream(null); } catch (e) {}
    };
    var wasActive = !!(l.latched || l.segment || l.stopping);
    // Fully off right away so a socket reconnect during the stop cannot request the floor.
    l.latched = false;
    try { clearTimeout(l.retryTimer); l.retryTimer = null; } catch (e) {}
    if (wasActive) { l.stop('native-handoff'); }
    // Close the mic once the page recorder has finished the segment (or after 1.5 s).
    var tries = 0;
    var iv = setInterval(function () {
      tries++;
      if (l.latched && Date.now() - window.__sanketHandoffAt > 50 && !l.stopping) { clearInterval(iv); return; }
      if (!l.segment || tries >= 30) {
        if (!l.latched) closePageMic();
        clearInterval(iv);
      }
    }, 50);
    if (!l.segment && !l.latched) closePageMic();
    return wasActive ? 'handed-off' : 'not-latched';
  } catch (e) { return 'error: ' + e.message; }
})();
""".trimIndent()

    /** Returns 'live' while any page microphone track is still open, otherwise 'closed'. */
    val PAGE_MIC_STATE = """
(function () {
  try {
    var a = window.latchMic;
    var l = a && a.latch;
    var s = l && l.sender && l.sender.stream;
    if (!s) return 'closed';
    var live = s.getTracks().some(function (t) { return t.readyState === 'live'; });
    return live ? 'live' : 'closed';
  } catch (e) { return 'closed'; }
})();
""".trimIndent()

    /** Re-latch the WebView page when returning from the lock screen after native background handoff. */
    val RESUME_FROM_NATIVE = """
(function () {
  try {
    var a = window.latchMic;
    var l = a && a.latch;
    window.__sanketNativeHold = false;
    window.__sanketOwner = 'page';
    if (l && !l.latched) { l.latchOn(); return 're-latched'; }
    return l && l.latched ? 'already-latched' : 'no-latch';
  } catch (e) { return 'error: ' + e.message; }
})();
""".trimIndent()

    /** Ask the page to resume audio playback (e.g. after returning from the lock screen). */
    val RESUME_AUDIO = """
(function () {
  try { var p = window.latchMic && window.latchMic.player; if (p && p.unlock) p.unlock(); } catch (e) {}
})();
""".trimIndent()

    /** Returns the page-side owner flag and latch state: "owner|latched|state". */
    val OWNER_STATE = """
(function () {
  try {
    var l = window.latchMic && window.latchMic.latch;
    return (window.__sanketOwner || 'page') + '|' + !!(l && l.latched) + '|' + ((l && l.state) || '');
  } catch (e) { return 'error'; }
})();
""".trimIndent()

    /** Re-assert owner=native in the page (e.g. after a page reload while locked). */
    val SET_OWNER_NATIVE = "(function(){ try { return window.__sanketSetOwner ? window.__sanketSetOwner('native') : 'no-guard'; } catch (e) { return 'error'; } })();"
    val SET_OWNER_PAGE = "(function(){ try { window.__sanketOwner = 'page'; window.__sanketNativeHold = false; return 'page'; } catch (e) { return 'error'; } })();"
}
