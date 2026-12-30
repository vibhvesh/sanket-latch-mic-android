package com.sanketptt.latchmic.web

/**
 * JavaScript injected into the web page by the app. Nothing here changes the web repo:
 * the browser version never sees this code.
 */
object PageScripts {

    /**
     * Runs at document start (before the page's own modules):
     *  - makes the page's Screen Wake Lock usage harmless (resolves with a dummy lock),
     *  - keeps the login across app restarts (the page stores its token in sessionStorage,
     *    which a WebView loses when the app process ends; mirror it to localStorage),
     *  - reports latch / channel state to the native bridge.
     */
    val DOCUMENT_START = """
(function () {
  if (window.__sanketNativeInstalled) return;
  window.__sanketNativeInstalled = true;
  var TK = 'latchmic_token', UK = 'latchmic_user';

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
  }, true);

  // 3) State watcher -> SanketNative bridge.
  var last = '';
  function report() {
    try {
      var t = sessionStorage.getItem(TK);
      if (t) { localStorage.setItem(TK, t); localStorage.setItem(UK, sessionStorage.getItem(UK) || ''); }
    } catch (e) {}
    try {
      var a = window.latchMic;
      var l = a && a.latch;
      var txt = function (id) { var el = document.getElementById(id); return el ? (el.textContent || '').trim() : ''; };
      var s = {
        loggedIn: !!(a && a.token),
        joined: !!(a && a.joined),
        channel: txt('channelName'),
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
    if (l && l.latched) { l.stop('native-stop'); return 'stopped'; }
    return 'idle';
  } catch (e) { return 'error: ' + e.message; }
})();
""".trimIndent()

    /** Ask the page to resume audio playback (e.g. after returning from the lock screen). */
    val RESUME_AUDIO = """
(function () {
  try { var p = window.latchMic && window.latchMic.player; if (p && p.unlock) p.unlock(); } catch (e) {}
})();
""".trimIndent()
}
