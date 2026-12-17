package io.github.erenche.syncclipboard.common.model

import java.net.InetAddress
import kotlinx.serialization.Serializable

/** A target is a storage key, never a list position. Null means pause. */
@Serializable
data class ServerRouting(
    val enabled: Boolean = false,
    val rules: List<NetworkRule> = emptyList(),
    val otherWifi: String? = null,
    val mobile: String? = null
)

@Serializable
data class NetworkRule(val kind: RuleKind, val value: String, val target: String) {
    fun valid() = when (kind) {
        RuleKind.SSID -> value.isNotBlank() && value.toByteArray().size <= 32
        RuleKind.CIDR -> subnet() != null
        RuleKind.BSSID -> normalizeBssid(value) != null
    }

    /** Preserve literal SSIDs, including leading/trailing spaces. */
    fun normalized(): NetworkRule = when (kind) {
        RuleKind.SSID -> this
        RuleKind.BSSID -> copy(value = normalizeBssid(value) ?: value)
        RuleKind.CIDR -> copy(value = value.trim())
    }

    fun sameCondition(other: NetworkRule): Boolean {
        if (kind != other.kind) return false
        if (kind != RuleKind.CIDR) return normalized().value == other.normalized().value
        val first = subnet() ?: return false
        val second = other.subnet() ?: return false
        return first.bits == second.bits && first.contains(second.bytes)
    }

    internal fun subnet(): Subnet? {
        val literal = value.substringBefore('/')
        val length = value.substringAfter('/', "")
        if (length.isEmpty() || length.any { it !in '0'..'9' }) return null
        val bits = length.toIntOrNull() ?: return null
        // Restrict input to numeric addresses before invoking the platform parser. Never resolve DNS.
        val bytes = if (':' in literal) {
            if (literal.any { it !in "0123456789abcdefABCDEF:" }) return null
            runCatching { InetAddress.getByName(literal).address }.getOrNull()?.takeIf { it.size == 16 } ?: return null
        } else {
            val octets = literal.split('.')
            if (octets.size != 4) return null
            octets.map {
                if (it.isEmpty() || it.length > 3 || it.any { ch -> ch !in '0'..'9' } ||
                    (it.length > 1 && it.first() == '0') || it.toInt() > 255) return null
                it.toInt().toByte()
            }.toByteArray()
        }
        return if (bits <= bytes.size * 8) Subnet(bytes, bits) else null
    }
}

@Serializable
enum class RuleKind { SSID, CIDR, BSSID }

private val bssidPattern = Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")

/** Exclude Android's privacy sentinel, all-zero, multicast and broadcast addresses. */
fun normalizeBssid(raw: String?): String? {
    val mac = raw?.trim()?.lowercase()?.replace('-', ':') ?: return null
    if (!bssidPattern.matches(mac) || mac == "02:00:00:00:00:00" || mac == "00:00:00:00:00:00") return null
    return mac.takeIf { it.take(2).toInt(16) and 1 == 0 }
}

internal class Subnet(val bytes: ByteArray, val bits: Int) {
    fun cidr(): String {
        val base = ByteArray(bytes.size) { i ->
            val shift = (8 * (i + 1) - bits).coerceIn(0, 8)
            (bytes[i].toInt() and (0xff shl shift)).toByte()
        }
        return "${InetAddress.getByAddress(base).hostAddress}/$bits"
    }

    fun contains(ip: ByteArray): Boolean = bytes.size == ip.size && (0 until bits).all { bit ->
        val i = bit / 8
        (bytes[i].toInt() xor ip[i].toInt()) and (128 ushr (bit % 8)) == 0
    }
}

enum class LinkKind { OFFLINE, WIFI, MOBILE, OTHER }

data class NetworkSnapshot(
    val handle: Long = 0,
    val kind: LinkKind = LinkKind.OFFLINE,
    val ssid: String? = null,
    val addresses: List<ByteArray> = emptyList(),
    val bssid: String? = null,
    val prefixLengths: List<Int> = emptyList()
) {
    /** Only the explicit rule picker gets these values, never the sync overview or logs. */
    fun wifiInfo(): WifiRuleInfo? {
        if (kind != LinkKind.WIFI) return null
        val subnets = addresses.zip(prefixLengths).sortedBy { it.first.size }.mapNotNull { (bytes, prefix) ->
            if (bytes.size !in listOf(4, 16) || prefix !in 1..bytes.size * 8) return@mapNotNull null
            Subnet(bytes, prefix).cidr()
        }.distinct()
        return WifiRuleInfo(ssid, normalizeBssid(bssid), subnets)
    }
}

@Serializable
data class WifiRuleInfo(val ssid: String?, val bssid: String?, val subnets: List<String>) {
    fun choices(): List<Pair<RuleKind, String>> = buildList {
        bssid?.let { add(RuleKind.BSSID to it) }
        ssid?.let { add(RuleKind.SSID to it) }
        subnets.forEach { add(RuleKind.CIDR to it) }
    }
}

/** A Network handle names a connection, not an SSID. A loss ends its lifetime. */
class ConnectionGate {
    var latest = NetworkSnapshot()
        private set
    var decision = latest
        private set

    fun accept(next: NetworkSnapshot): Boolean {
        latest = next
        if (decision.handle == next.handle && decision.kind == next.kind) return false
        decision = next
        return true
    }

    /** Editing rules and resuming automatic selection use the latest link. Roaming alone never does. */
    fun refreshDecision() { decision = latest }
}

@Serializable
enum class RouteReason { BSSID, SSID, CIDR, WIFI, NO_SSID, MOBILE, OFFLINE, OTHER, MANUAL, MISSING }

@Serializable
data class RouteStatus(val reason: RouteReason, val index: Int, val rule: Int = -1)

/** Owned by the SystemUI engine. Manual choices never enter the saved AppConfig. */
class ServerRouter {
    private var manualKey: String? = null
    private var lastNetwork: NetworkSnapshot? = null

    fun override(key: String?) { manualKey = key }

    fun resolve(saved: AppConfig, network: NetworkSnapshot): RouteStatus? {
        val previous = lastNetwork
        lastNetwork = network
        val routing = saved.routing
        if (!routing.enabled || previous?.handle != network.handle || previous.kind != network.kind) manualKey = null
        if (!routing.enabled) return null

        fun route(reason: RouteReason, key: String?, rule: Int = -1): RouteStatus {
            val index = if (key == null) -1 else saved.servers.indexOfFirst { it.storageKey() == key }
            return RouteStatus(if (key != null && index < 0) RouteReason.MISSING else reason, index, rule)
        }

        if (network.kind == LinkKind.OFFLINE) return route(RouteReason.OFFLINE, null)
        if (network.kind == LinkKind.OTHER) return route(RouteReason.OTHER, null)
        manualKey?.let { return route(RouteReason.MANUAL, it) }
        // Mobile data can also have a private IP. Never apply a LAN rule to it.
        if (network.kind == LinkKind.MOBILE) return route(RouteReason.MOBILE, routing.mobile)

        normalizeBssid(network.bssid)?.let { mac ->
            val index = routing.rules.indexOfFirst { it.kind == RuleKind.BSSID && normalizeBssid(it.value) == mac }
            if (index >= 0) return route(RouteReason.BSSID, routing.rules[index].target, index)
        }
        val exact = routing.rules.indexOfFirst { it.kind == RuleKind.SSID && it.value == network.ssid }
        if (exact >= 0) return route(RouteReason.SSID, routing.rules[exact].target, exact)
        var best = -1
        var prefix = -1
        for ((i, rule) in routing.rules.withIndex()) {
            if (rule.kind != RuleKind.CIDR) continue
            val subnet = rule.subnet() ?: continue
            if (subnet.bits > prefix && network.addresses.any(subnet::contains)) {
                prefix = subnet.bits
                best = i
            }
        }
        if (best >= 0) return route(RouteReason.CIDR, routing.rules[best].target, best)
        return route(if (network.ssid == null) RouteReason.NO_SSID else RouteReason.WIFI, routing.otherWifi)
    }
}

fun AppConfig.routed(status: RouteStatus?): AppConfig =
    if (!routing.enabled) this else copy(activeServerIndex = status?.index ?: -1, disconnectOnMobileData = false)
