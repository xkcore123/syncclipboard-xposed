package io.github.erenche.syncclipboard.xposed.sync

/** One gate per HTTP session. Merge concurrent forced refreshes into one follow-up. */
internal class FetchGate {
    private var busy = false
    private var pending = false

    @Synchronized
    fun begin(force: Boolean): Boolean {
        if (busy) {
            if (force) pending = true
            return false
        }
        busy = true
        return true
    }

    @Synchronized
    fun finish(): Boolean {
        busy = false
        val followUp = pending
        pending = false
        return followUp
    }
}
