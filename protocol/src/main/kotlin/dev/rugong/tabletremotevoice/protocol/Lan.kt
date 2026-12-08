// SPDX-License-Identifier: GPL-3.0-only
// Same-site, same-L2 admission. 192.168.0.0/24 is used at both home and the
// office, so a remembered address is never dialed.

package dev.rugong.tabletremotevoice.protocol

enum class LinkTransport { WIFI, ETHERNET, CELLULAR, VPN, OTHER, NONE }

data class LocalLink(
    val transport: LinkTransport,
    val ipv4: String?,
    val prefixLength: Int?,
    val gatewayMac: String?,
)

data class LiveBeacon(
    val sourceIpv4: String,
    val gatewayMac: String,
    val tcpPort: Int,
)

enum class LanDecision {
    ALLOW,
    NO_PEER,
    CELLULAR_NEEDS_RELAY,
    VPN_NOT_LAN,
    CACHED_ADDRESS_REFUSED,
    GATEWAY_UNKNOWN,
    CROSS_SITE,
    NOT_ON_LINK,
    NOT_UNICAST,
}

object LanPolicy {
    fun decide(link: LocalLink, beacon: LiveBeacon?, fromMulticastThisSession: Boolean): LanDecision {
        when (link.transport) {
            LinkTransport.CELLULAR -> return LanDecision.CELLULAR_NEEDS_RELAY
            LinkTransport.VPN -> return LanDecision.VPN_NOT_LAN
            LinkTransport.NONE, LinkTransport.OTHER -> return LanDecision.NO_PEER
            LinkTransport.WIFI, LinkTransport.ETHERNET -> Unit
        }
        if (beacon == null) return LanDecision.NO_PEER
        if (!fromMulticastThisSession) return LanDecision.CACHED_ADDRESS_REFUSED
        val localGw = usableMac(link.gatewayMac) ?: return LanDecision.GATEWAY_UNKNOWN
        val remoteGw = usableMac(beacon.gatewayMac) ?: return LanDecision.GATEWAY_UNKNOWN
        if (localGw != remoteGw) return LanDecision.CROSS_SITE
        val localIp = link.ipv4?.let(::ipv4ToUInt) ?: return LanDecision.NOT_ON_LINK
        val prefix = link.prefixLength ?: return LanDecision.NOT_ON_LINK
        val remoteIp = ipv4ToUInt(beacon.sourceIpv4) ?: return LanDecision.NOT_UNICAST
        if (!isLanUnicast(remoteIp)) return LanDecision.NOT_UNICAST
        if (!onLink(localIp, prefix, remoteIp)) return LanDecision.NOT_ON_LINK
        return LanDecision.ALLOW
    }

    fun addressesToDial(decision: LanDecision, beacon: LiveBeacon?): List<String> =
        if (decision == LanDecision.ALLOW && beacon != null) listOf(beacon.sourceIpv4) else emptyList()

    /** A remembered peer is a name and a site MAC, never an address to dial. */
    data class RememberedPeer(val receiverId: String, val displayName: String, val siteGatewayMac: String) {
        val dialAddress: String? = null
    }

    fun acceptIncoming(
        transport: LinkTransport,
        onLink: Boolean,
        gatewaysMatch: Boolean,
        probeSeenThisSession: Boolean,
    ): Boolean =
        (transport == LinkTransport.WIFI || transport == LinkTransport.ETHERNET) &&
            onLink && gatewaysMatch && probeSeenThisSession

    fun usableMac(raw: String?): String? {
        val normalized = normalizeMac(raw) ?: return null
        if (normalized == "00:00:00:00:00:00" || normalized == "FF:FF:FF:FF:FF:FF") return null
        return normalized
    }

    fun normalizeMac(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val hex = raw.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        if (hex.length != 12) return null
        return hex.chunked(2).joinToString(":") { it.uppercase() }
    }

    fun ipv4ToUInt(text: String): UInt? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        var out = 0u
        for (part in parts) {
            val n = part.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            out = (out shl 8) or n.toUInt()
        }
        return out
    }

    fun onLink(local: UInt, prefix: Int, remote: UInt): Boolean {
        if (prefix !in 1..32) return false
        val mask = if (prefix == 32) UInt.MAX_VALUE else (UInt.MAX_VALUE shl (32 - prefix))
        return (local xor remote) and mask == 0u
    }

    fun isLanUnicast(ip: UInt): Boolean {
        if (ip == 0u || ip == 0xFFFFFFFFu) return false
        val first = ip shr 24
        if (first == 127u) return false
        if (first in 224u..239u) return false
        return true
    }
}
