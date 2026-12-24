package com.huchuan.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

class LanAddressSelectorTest {
    @Test
    fun prioritizesWifiAndHotspotOverCellularAndVirtual() {
        val candidates = LanAddressSelector.pickCandidateIpv4(
            listOf(
                NetworkInterfaceInfo("lo", isUp = true, isLoopback = true, isVirtual = false, listOf("127.0.0.1")),
                NetworkInterfaceInfo("rmnet_data0", isUp = true, isLoopback = false, isVirtual = false, listOf("10.100.1.2")),
                NetworkInterfaceInfo("tun0", isUp = true, isLoopback = false, isVirtual = true, listOf("10.8.0.2")),
                NetworkInterfaceInfo("wlan0", isUp = true, isLoopback = false, isVirtual = false, listOf("192.168.31.42", "169.254.1.2")),
                NetworkInterfaceInfo("ap0", isUp = true, isLoopback = false, isVirtual = false, listOf("192.168.43.1")),
                NetworkInterfaceInfo("eth0", isUp = false, isLoopback = false, isVirtual = false, listOf("192.168.1.9")),
            ),
        )
        assertEquals(listOf("192.168.31.42", "192.168.43.1", "10.100.1.2", "10.8.0.2"), candidates)
    }
}
