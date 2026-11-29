package com.swiftload.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkWatchTest {
    @Test fun recognisesUnreachableSites() {
        listOf(
            "java.net.UnknownHostException: Unable to resolve host \"example.com\": No address associated with hostname",
            "ERROR: [generic] Unable to download webpage: <urlopen error [Errno 7] No address associated with hostname>",
            "java.net.ConnectException: failed to connect to /1.2.3.4 (port 443): Connection refused",
            "java.net.SocketException: Connection reset",
            "java.net.SocketTimeoutException: timeout",
            "ERROR: Unable to download webpage: The read operation timed out",
            "HTTP error 403",
            "ERROR: [vimeo] 123: Unable to download JSON metadata: HTTP Error 403: Forbidden",
            "HTTP Error 451: Unavailable For Legal Reasons",
        ).forEach { assertTrue(it, NetworkWatch.isUnreachable(it)) }
    }

    @Test fun otherErrorsAreNotUnreachable() {
        listOf(
            "ERROR: Unsupported URL: https://example.com/",
            "This content is private.",
            "HTTP error 404",
            "Nothing was downloaded",
            null,
        ).forEach { assertFalse("$it", NetworkWatch.isUnreachable(it)) }
    }

    @Test fun friendlyMessageDoesNotNameAnyVpnApp() {
        assertTrue(NetworkWatch.FRIENDLY_MESSAGE.startsWith("This site can't be reached on your current network."))
        assertTrue(NetworkWatch.FRIENDLY_MESSAGE.contains("Tip: if you use a VPN, turn it on and tap Retry."))
    }
}
