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

    private val firstAp = "02:11:22:33:44:aa"
    private val secondAp = "02:11:22:33:44:bb"
    private val sharedName = "Same Wi-Fi"
    private val sharedWifi = wifi(sharedName).copy(bssid = firstAp, prefixLengths = listOf(24))
    private val accessPoints = listOf(
        NetworkRule(RuleKind.BSSID, firstAp, a),
        NetworkRule(RuleKind.BSSID, secondAp, b)
    )
    private val byAp = saved.copy(routing = ServerRouting(enabled = true, rules = accessPoints))

    @Test fun sameNameAndSubnetSelectDifferentServersWithBssidFirst() {
        val fallback = listOf(NetworkRule(RuleKind.SSID, sharedName, a), rules.first())
        val config = saved.copy(routing = saved.routing.copy(rules = fallback + accessPoints))
        val second = sharedWifi.copy(handle = 73L, bssid = "02-11-22-33-44-BB")
        assertEquals(RouteStatus(RouteReason.BSSID, 0, 2), match(sharedWifi, config))
        assertEquals(RouteStatus(RouteReason.BSSID, 1, 3), match(second, config))
        assertEquals(RouteReason.BSSID, match(second.copy(ssid = null), config).reason)
        assertEquals(config, Json.decodeFromString<AppConfig>(Json.encodeToString(config)))
        assertFalse(Json.encodeToString(match(second, config)).contains(secondAp))
    }

    @Test fun unavailableOrUnmatchedBssidKeepsExplicitFallbackPolicy() {
        val config = saved.copy(routing = saved.routing.copy(rules = accessPoints + rules))
        for (id in listOf(null, "02:00:00:00:00:00", "02:11:22:33:44:cc")) {
            assertEquals(RouteReason.SSID, match(wifi().copy(bssid = id), config).reason)
            assertEquals(RouteReason.CIDR, match(sharedWifi.copy(bssid = id), config).reason)
            assertEquals(-1, match(sharedWifi.copy(bssid = id), byAp).index)
        }
        assertEquals(RouteReason.MOBILE, match(sharedWifi.copy(kind = LinkKind.MOBILE), byAp).reason)
        val removed = config.copy(servers = listOf(away))
        assertEquals(RouteStatus(RouteReason.MISSING, -1, 0), match(sharedWifi, removed))
    }

    @Test fun hiddenOrInvalidAddressesCannotBeSavedSuggestedOrMatched() {
        for (id in listOf("", "02:00:00:00:00:00", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff",
            "01:23:45:67:89:ab", "02:11:22:33:44", "02:aa:bb:cc:dd:gg", "02:1:22:33:44:55")) {
            val rule = NetworkRule(RuleKind.BSSID, id, a)
            val link = sharedWifi.copy(bssid = id)
            val badConfig = byAp.copy(routing = byAp.routing.copy(rules = listOf(rule)))
            assertFalse(id, rule.valid())
            assertNull(link.wifiInfo()!!.bssid)
            assertEquals(-1, match(link, badConfig).index)
        }
        assertTrue(accessPoints.first().valid())
    }

    @Test fun equivalentMacAndSubnetRulesAreDuplicatesButSsidIsLiteral() {
        val rule = NetworkRule(RuleKind.BSSID, " 02-11-22-33-44-AA ", b)
        assertEquals(firstAp, rule.normalized().value)
        assertTrue(rule.sameCondition(accessPoints.first()))
        assertFalse(rule.sameCondition(accessPoints.last()))
        assertTrue(rules[1].sameCondition(NetworkRule(RuleKind.CIDR, "10.1.255.21/17", b)))
        assertTrue(rules[4].sameCondition(NetworkRule(RuleKind.CIDR, "fd21:ABCD:1234::1/32", a)))
        assertFalse(rules[4].sameCondition(rules[5]))
        assertFalse(rules[2].sameCondition(rules[2].copy(value = "Home ")))
    }

    @Test fun pickerReturnsUsableNetworkPrefixesAndPreservesChoiceOrderAcrossIpc() {
        val ips = listOf("fd21:abcd:feef::1", "10.1.222.11", "10.1.255.9", "192.168.2.1", "10.3.0.9")
        val link = sharedWifi.copy(addresses = ips.map { InetAddress.getByName(it).address },
            prefixLengths = listOf(33, 17, 17, 0, 33))
        val snapshot = requireNotNull(link.wifiInfo())
        val received = Json.decodeFromString<WifiRuleInfo>(Json.encodeToString(snapshot))
        assertEquals(snapshot, received)
        val choices = received.choices()
        assertEquals(4, choices.size)
        assertEquals(RuleKind.BSSID to firstAp, choices[0])
        assertEquals(RuleKind.SSID to sharedName, choices[1])
        assertEquals(RuleKind.CIDR to "10.1.128.0/17", choices[2])
        assertEquals(RuleKind.CIDR, choices[3].first)
        val v6 = requireNotNull(NetworkRule(RuleKind.CIDR, choices[3].second, a).subnet())
        assertEquals(33, v6.bits)
        assertArrayEquals(InetAddress.getByName("fd21:abcd:8000::").address, v6.bytes)
        for (kind in listOf(LinkKind.MOBILE, LinkKind.OFFLINE, LinkKind.OTHER)) {
            assertNull(link.copy(kind = kind).wifiInfo())
        }
    }

    @Test fun pickerUpdatesOnRoamWithoutChangingDecisionOrOverridingManualChoice() {
        val gate = ConnectionGate()
        assertTrue(gate.accept(sharedWifi))
        val initial = gate.latest.wifiInfo()!!.choices().first()
        assertEquals(0, match(gate.decision, byAp).index)
        assertFalse(gate.accept(sharedWifi.copy(bssid = secondAp)))
        assertEquals(secondAp, gate.latest.wifiInfo()!!.bssid)
        assertFalse(initial in gate.latest.wifiInfo()!!.choices())
        assertEquals(0, match(gate.decision, byAp).index)
        router.override(b)
        assertEquals(RouteReason.MANUAL, match(gate.decision, byAp).reason)
        assertFalse(gate.accept(sharedWifi))
        assertEquals(RouteReason.MANUAL, match(gate.decision, byAp).reason)
        assertTrue(gate.accept(sharedWifi.copy(handle = 51)))
        assertEquals(0, match(gate.decision, byAp).index)
    }

    @Test fun explicitResumeUsesCurrentApAfterRoam() {
        val gate = ConnectionGate()
        gate.accept(sharedWifi)
        assertEquals(0, match(gate.decision, byAp).index)
        router.override(b)
        gate.accept(sharedWifi.copy(bssid = secondAp))
        assertEquals(RouteReason.MANUAL, match(gate.decision, byAp).reason)
        gate.refreshDecision()
        router.override(null)
        assertEquals(RouteStatus(RouteReason.BSSID, 1, 1), match(gate.decision, byAp))
    }

    @Test fun editingRulesUsesLatestSnapshotEvenIfFirstCallbackWasRedacted() {
        val gate = ConnectionGate()
        gate.accept(sharedWifi.copy(bssid = null))
        assertEquals(-1, match(gate.decision, byAp).index)
        assertFalse(gate.accept(sharedWifi))
        assertEquals(-1, match(gate.decision, byAp).index)
        gate.refreshDecision()
        assertEquals(RouteReason.BSSID, match(gate.decision, byAp).reason)
    }
}
