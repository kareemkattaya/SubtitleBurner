package com.subburner.app

/** Tiny shared state so the Activity can show what the background service is doing. */
object BurnState {
    @Volatile var running = false
    @Volatile var percent = 0
    @Volatile var status = "Ready"
    @Volatile var log = ""
    @Volatile var listener: (() -> Unit)? = null

    fun begin() {
        running = true; percent = 0; status = "Preparing..."; log = ""
        listener?.invoke()
    }

    fun update(pct: Int, text: String) {
        percent = pct; status = text
        listener?.invoke()
    }

    fun end(ok: Boolean, text: String, logText: String) {
        running = false
        if (ok) percent = 100
        status = text; log = logText
        listener?.invoke()
    }
}
