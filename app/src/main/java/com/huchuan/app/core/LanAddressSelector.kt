package com.huchuan.app.core

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

data class NetworkInterfaceInfo(
    val name: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    val isVirtual: Boolean,
    val ipv4Addresses: List<String>,
)

object LanAddressSelector {
    private val PREFERRED_PREFIXES = listOf("wlan", "swlan", "softap", "ap", "wifi", "eth")
    private val DEPRIORITIZED_PREFIXES = listOf(
        "rmnet", "ccmni", "pdp", "dummy", "tun", "tap", "ppp", "veth", "docker", "vmnet", "vbox",
    )

    fun discoverCandidateIpv4(): List<String> {
        val interfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map { nif ->
                NetworkInterfaceInfo(
                    name = nif.name.orEmpty(),
                    isUp = runCatching { nif.isUp }.getOrDefault(false),
                    isLoopback = runCatching { nif.isLoopback }.getOrDefault(false),
                    isVirtual = runCatching { nif.isVirtual }.getOrDefault(false),
                    ipv4Addresses = nif.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .mapNotNull { it.hostAddress },
                )
            }
        }.getOrDefault(emptyList())
        return pickCandidateIpv4(interfaces)
    }

    fun pickCandidateIpv4(interfaces: List<NetworkInterfaceInfo>): List<String> {
        return interfaces
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nif ->
                nif.ipv4Addresses.asSequence()
                    .filter { isUsableIpv4(it) }
                    .map { ip -> ScoredAddress(ip, score(nif, ip)) }
            }
            .distinctBy { it.ip }
            .sortedByDescending { it.score }
            .map { it.ip }
            .toList()
    }

    internal fun isUsableIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        if (octets[0] == 0 || octets[0] == 127) return false
        if (octets[0] == 169 && octets[1] == 254) return false
        return true
    }

    private fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        return parts[0] == 192 && parts[1] == 168 ||
            parts[0] == 10 ||
            parts[0] == 172 && parts[1] in 16..31
    }

    private fun score(nif: NetworkInterfaceInfo, ip: String): Int {
        val name = nif.name.lowercase(Locale.ROOT)
        var s = 0
        if (!nif.isVirtual) s += 20
        if (PREFERRED_PREFIXES.any { name.startsWith(it) }) s += 50
        if (DEPRIORITIZED_PREFIXES.any { name.startsWith(it) }) s -= 100
        if (isPrivateIpv4(ip)) s += 30
        if (ip.startsWith("192.168.")) s += 10
        return s
    }

    private data class ScoredAddress(val ip: String, val score: Int)
}
