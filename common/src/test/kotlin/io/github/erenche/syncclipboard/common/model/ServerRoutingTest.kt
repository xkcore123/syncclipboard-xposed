package io.github.erenche.syncclipboard.common.model

import java.net.InetAddress
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ServerRoutingTest {
    private val home = ServerConfig(ServerType.syncclipboard, url = "https://home.test")
    private val away = home.copy(url = "https://away.test")
    private val a = home.storageKey()
    private val b = away.storageKey()
    private val rules = listOf(
        NetworkRule(RuleKind.CIDR, "10.0.0.0/8", b),
        NetworkRule(RuleKind.CIDR, "10.1.128.0/17", a),
        NetworkRule(RuleKind.SSID, "Home", a),
        NetworkRule(RuleKind.SSID, "Home 5G", a),
        NetworkRule(RuleKind.CIDR, "fd21:abcd::/32", b),
        NetworkRule(RuleKind.CIDR, "fd21:abcd:8000::/33", a)
    )
    private val saved = AppConfig(servers = listOf(home, away), activeServerIndex = 1,
        routing = ServerRouting(enabled = true, rules = rules), disconnectOnMobileData = true)
    private val router = ServerRouter()
    private fun wifi(name: String? = "Home", ip: String = "10.2.0.1", handle: Long = 42L) =
        NetworkSnapshot(handle, LinkKind.WIFI, name, listOf(InetAddress.getByName(ip).address))
    private fun match(network: NetworkSnapshot, config: AppConfig = saved) =
        requireNotNull(router.resolve(config, network))

    @Test fun legacyConfigKeepsSelection() {
        val old = Json.decodeFromString<AppConfig>("""{"activeServerIndex":1}""")
        assertFalse(old.routing.enabled)
        assertNull(router.resolve(old, wifi()))
        assertSame(old, old.routed(null))
    }

    @Test fun configurationRoundTripsWithoutRuntimeSelection() {
        val effective = saved.routed(match(wifi()))
        assertEquals(a, effective.serverStorageKey())
        assertFalse(effective.disconnectOnMobileData)
        assertTrue(saved.disconnectOnMobileData)
        assertEquals(b, saved.serverStorageKey())
        assertEquals(saved, Json.decodeFromString<AppConfig>(Json.encodeToString(saved)))
    }

    @Test fun exactNameWinsOverSubnetAndSupportsAliases() {
        assertEquals(RouteStatus(RouteReason.SSID, 0, 2), match(wifi()))
        assertEquals(RouteStatus(RouteReason.SSID, 0, 3), match(wifi("Home 5G")))
        assertEquals(RouteStatus(RouteReason.CIDR, 1, 0), match(wifi("home")))
    }

    @Test fun longestPrefixHandlesNonByteBoundaryAndTies() {
        val config = saved.copy(routing = saved.routing.copy(rules = rules + rules[1].copy(target = b)))
        assertEquals(RouteStatus(RouteReason.CIDR, 0, 1), match(wifi(null, "10.1.128.0"), config))
        assertEquals(1, match(wifi(null, "10.1.127.255")).index)
    }

    @Test fun ipv6AndIpv4AreDistinct() {
        assertEquals(RouteStatus(RouteReason.CIDR, 0, 5), match(wifi(null, "fd21:abcd:ffff::1")))
        assertEquals(1, match(wifi(null, "fd21:abcd:7fff::1")).index)
        assertEquals(-1, match(wifi(null, "fd22::1")).index)
    }

    @Test fun validatesNumericSubnetsAndNames() {
        for (value in listOf("host.test/24", "127.1/8", "192.168.1.1", "256.0.0.0/8",
                "10.01.1.1/24", "::1/129", "::1/-1", "10.1.2.3/33", "1::2::/64", "10.0.0.0/1/2")) {
            assertFalse(value, NetworkRule(RuleKind.CIDR, value, a).valid())
        }
        assertTrue(NetworkRule(RuleKind.CIDR, "::/0", a).valid())
        assertTrue(NetworkRule(RuleKind.CIDR, "192.168.1.1/32", a).valid())
        assertFalse(NetworkRule(RuleKind.SSID, " ", a).valid())
        assertFalse(NetworkRule(RuleKind.SSID, "家".repeat(11), a).valid())
    }

    @Test fun unknownNamesAndRedactionHaveDifferentReasons() {
        val config = saved.copy(routing = saved.routing.copy(otherWifi = b))
        assertEquals(RouteStatus(RouteReason.WIFI, 1), match(wifi("Cafe", "192.168.1.5"), config))
        assertEquals(RouteStatus(RouteReason.NO_SSID, 1), match(wifi(null, "192.168.1.5"), config))
        assertEquals(-1, match(wifi(null, "192.168.1.5")).index)
    }

    @Test fun mobileNeverUsesLanAddressOrWifiFallback() {
        val mobile = wifi().copy(kind = LinkKind.MOBILE)
        assertEquals(RouteStatus(RouteReason.MOBILE, -1), match(mobile, saved.copy(routing = saved.routing.copy(otherWifi = a))))
        assertEquals(RouteStatus(RouteReason.MOBILE, 1), match(mobile, saved.copy(routing = saved.routing.copy(mobile = b))))
    }

    @Test fun ambiguousAndOfflineNeverUseFallback() {
        val config = saved.copy(routing = saved.routing.copy(otherWifi = a, mobile = b))
        assertEquals(RouteStatus(RouteReason.OTHER, -1), match(wifi().copy(kind = LinkKind.OTHER), config))
        assertEquals(RouteStatus(RouteReason.OFFLINE, -1), match(NetworkSnapshot(), config))
        assertNull(config.routed(null).activeServer())
    }

    @Test fun repeatedCallbacksAndRenewalsDoNotTriggerNewDecisions() {
        val gate = ConnectionGate()
        val callbacks = listOf(wifi(), wifi(), wifi(null), wifi("Home", "10.1.130.2"))
        assertEquals(1, callbacks.count(gate::accept))
        assertTrue(gate.accept(wifi("Office", handle = 55)))
        assertTrue(gate.accept(NetworkSnapshot(56, LinkKind.MOBILE)))
    }

    @Test fun sameNameReconnectAfterLossClearsManualEvenWithReusedHandle() {
        val gate = ConnectionGate()
        fun accept(link: NetworkSnapshot) = if (gate.accept(link)) match(link) else null
        assertEquals(0, accept(wifi())?.index)
        router.override(b)
        assertEquals(RouteReason.MANUAL, match(wifi()).reason)
        assertNull(accept(wifi(null)))
        assertEquals(RouteReason.MANUAL, match(wifi()).reason)
        assertEquals(RouteReason.OFFLINE, accept(NetworkSnapshot())?.reason)
        assertEquals(RouteReason.SSID, accept(wifi())?.reason)
    }

    @Test fun manualOverrideResetsOnNewHandleOrExplicitResume() {
        match(wifi())
        router.override(b)
        assertEquals(1, match(wifi()).index)
        router.override(null)
        assertEquals(0, match(wifi()).index)
        router.override(b)
        assertEquals(0, match(wifi(handle = 44)).index)
    }

    @Test fun missingOrMovedTargetsDoNotRedirectToPreviousPosition() {
        assertEquals(1, match(wifi(), saved.copy(servers = listOf(away, home))).index)
        val missing = match(wifi(), saved.copy(servers = listOf(away)))
        assertEquals(RouteReason.MISSING, missing.reason)
        assertNull(saved.routed(missing).activeServer())
    }
}
