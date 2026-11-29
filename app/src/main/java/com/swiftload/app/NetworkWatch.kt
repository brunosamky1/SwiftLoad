package com.swiftload.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Network state for downloads:
 *  - recognises "site can't be reached" errors (DNS, refused / reset, timeout, HTTP 403 / 451),
 *  - when the network changes (Wi-Fi <-> mobile, a VPN turning on or off) failed "Can't reach site" items are
 *    retried automatically, once each,
 *  - tells the Home tab whether a VPN is active ("VPN on" chip).
 * VDM itself has no VPN, proxy or bypass feature and does not recommend any VPN app.
 */
object NetworkWatch {
    const val CANT_REACH = "Can't reach site"

    const val FRIENDLY_MESSAGE =
        "This site can't be reached on your current network.\n" +
            "Some sites are only available on certain networks or regions.\n" +
            "Tip: if you use a VPN, turn it on and tap Retry."

    private val _vpnOn = MutableStateFlow(false)
    val vpnOn: StateFlow<Boolean> = _vpnOn

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var lastNetwork: Network? = null
    private var lastVpn: Boolean? = null

    /** True for errors that mean "this network can't reach the site" (not a broken link). */
    fun isUnreachable(message: String?): Boolean {
        val m = message ?: return false
        return listOf(
            "Unable to resolve host", "UnknownHost", "Failed to resolve", "getaddrinfo", "Name or service not known",
            "No address associated with hostname", "nodename nor servname",
            "Connection refused", "ECONNREFUSED", "ConnectException", "failed to connect",
            "Connection reset", "ECONNRESET", "reset by peer", "Software caused connection abort",
            "timed out", "timeout", "SocketTimeoutException", "ETIMEDOUT",
            "HTTP Error 403", "HTTP 403", "403 Forbidden", "HTTP Error 451", "HTTP 451", "Unavailable For Legal Reasons",
        ).any { m.contains(it, ignoreCase = true) }
    }

    fun init(context: Context) {
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { _vpnOn.value = cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    val internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    main.post { changed(app, network, vpn, internet) }
                }
                override fun onLost(network: Network) {
                    main.post { if (lastNetwork == network) lastNetwork = null }
                }
            })
        }
    }

    private fun changed(app: Context, network: Network, vpn: Boolean, internet: Boolean) {
        _vpnOn.value = vpn
        val first = lastVpn == null
        val isChange = network != lastNetwork || vpn != lastVpn
        lastNetwork = network
        lastVpn = vpn
        if (first || !isChange || !internet) return
        // New network (or VPN switched): give it a moment, then retry each "Can't reach site" item once
        main.postDelayed({ autoRetry(app) }, 2_500)
    }

    private fun autoRetry(app: Context) {
        val failed = DownloadStore.items.value.filter { it.status == Status.FAILED && it.error == CANT_REACH && !it.autoRetried }
        if (failed.isEmpty()) return
        failed.forEach { item ->
            if (Blocklist.isBlocked(item.url)) return@forEach
            DownloadStore.update(item.id, persist = true) { it.copy(autoRetried = true) }
            DownloadService.start(app, item.id)
        }
        Toast.makeText(app, "Network changed — retrying ${failed.size} download(s)", Toast.LENGTH_SHORT).show()
    }

    /** The friendly "can't be reached" dialog with Retry and Copy link. */
    fun showCantReach(activity: Activity, url: String, onRetry: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(CANT_REACH)
            .setMessage(FRIENDLY_MESSAGE)
            .setPositiveButton("Retry") { _, _ -> onRetry() }
            .setNeutralButton("Copy link") { _, _ ->
                activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("link", url))
                Settings.setLastClipboard(activity, url)
                Toast.makeText(activity, "Link copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
