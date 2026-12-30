package com.sanketptt.latchmic.web

/** Static configuration for the WebView wrapper. */
object WebConfig {
    /** The existing, working web Latch Mic page. The app shows exactly this page. */
    const val PAGE_URL = "https://vibhvesh.github.io/sanket-latch-mic/"
    /** Hosts the WebView may navigate to in place; anything else opens in the system browser. */
    val ALLOWED_HOSTS = setOf("vibhvesh.github.io")
    /** Name of the JavaScript bridge object exposed to the page. */
    const val BRIDGE_NAME = "SanketNative"
    /** How often the injected watcher reports the page state to the app. */
    const val WATCH_INTERVAL_MS = 1000
}
