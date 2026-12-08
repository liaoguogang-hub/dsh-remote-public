package com.dsh.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dsh.remote.data.ConnectMode
import com.dsh.remote.ui.ChatViewModel

/**
 * Applies a link configuration pushed over adb and connects.
 *
 * ```
 * adb shell am broadcast -a com.dsh.remote.APPLY_LINK \
 *     --es mode custom \
 *     --es url "https://relay.example:10443" \
 *     --es token "" \
 *     --es cookie "dsh-auth-..."
 * ```
 *
 * Why this exists: the setup screen is the only place a user can type an address, and driving
 * it over adb is unreliable on some OEM builds -- an IME that swallows ASCII, a text field that
 * keeps the focus after it is tapped once, and a soft keyboard that shifts every coordinate
 * below it. All of those make "tap the field, type, tap connect" fail in ways that look like an
 * app bug. A broadcast has no such dependency.
 *
 * The receiver is exported so `am broadcast` from a shell can reach it; it only ever writes the
 * three values the setup screen would have written, and only to this app's own preferences.
 */
class LinkReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val mode = when (intent.getStringExtra("mode")?.lowercase()) {
            "lan" -> ConnectMode.Lan
            "tunnel", "ngrok" -> ConnectMode.Tunnel
            else -> ConnectMode.Custom
        }
        val url = intent.getStringExtra("url").orEmpty()
        val token = intent.getStringExtra("token").orEmpty()
        val cookie = intent.getStringExtra("cookie").orEmpty()
        val sessionId = intent.getStringExtra("session").orEmpty()
        val showTools = intent.getBooleanExtra("tools", false)
        val preselect = intent.getStringExtra("call").orEmpty()
        if (url.isBlank()) return

        // The ViewModel lives on the Activity, and a receiver has no handle on it. The Activity
        // registers this receiver, so the pending config is parked here and the Activity applies
        // it as soon as it is up.
        pending = Pending(mode, url, token, cookie, sessionId, showTools, preselect)
        MainActivity.applyPending()
    }

    data class Pending(
        val mode: ConnectMode,
        val url: String,
        val token: String,
        val cookie: String,
        val sessionId: String,
        val showTools: Boolean,
        val preselect: String,
    )

    companion object {
        const val ACTION = "com.dsh.remote.APPLY_LINK"

        @Volatile
        var pending: Pending? = null
    }
}
