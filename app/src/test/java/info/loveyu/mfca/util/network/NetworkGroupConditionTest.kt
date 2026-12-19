package info.loveyu.mfca.util.network

import info.loveyu.mfca.config.models.NetworkGroupConfig
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkGroupConditionTest {

    @After
    fun tearDown() {
        NetworkConditionChecker.setNetworkGroups(emptyMap())
    }

    @Test
    fun `wifiGroup matches either ssid or bssid case insensitively`() {
        NetworkConditionChecker.setNetworkGroups(
            mapOf(
                "office" to
                    NetworkGroupConfig(
                        ssid = listOf("wsw1-download"),
                        bssid = listOf("AA:BB:CC:DD:EE:01"),
                    ),
                "home" to
                    NetworkGroupConfig(
                        ssid = listOf("huzhiyu", "~ha404.*"),
                        bssid = listOf("f4:6d:2f:3f:dd:2e"),
                    ),
            ),
        )

        val officeByBssid = NetworkChecker.NetworkSnapshot("wifi", "new-office-ssid", "aa:bb:cc:dd:ee:01", "10.0.0.2")
        val homeByRegex = NetworkChecker.NetworkSnapshot("wifi", "ha404-5g", "11:22:33:44:55:66", "10.11.11.9")
        val outsideWifi = NetworkChecker.NetworkSnapshot("wifi", "starbucks", "99:88:77:66:55:44", "172.16.0.5")

        assertTrue(NetworkConditionChecker.checkConditionSnapshot(officeByBssid, "network=wifi&wifiGroup=office").matched)
        assertTrue(NetworkConditionChecker.checkConditionSnapshot(homeByRegex, "network=wifi&wifiGroup=home").matched)
        assertTrue(NetworkConditionChecker.checkConditionSnapshot(officeByBssid, "network=wifi&wifiGroup=home,office").matched)
        assertFalse(NetworkConditionChecker.checkConditionSnapshot(outsideWifi, "network=wifi&wifiGroup=home,office").matched)
        assertFalse(NetworkConditionChecker.checkConditionSnapshot(officeByBssid, "network=wifi&wifiGroup=unknown").matched)
    }

    @Test
    fun `wifiGroup preserves comma in ssid and regex quantifier`() {
        NetworkConditionChecker.setNetworkGroups(
            mapOf(
                "office" to
                    NetworkGroupConfig(
                        ssid = listOf("Office,Guest", "~^Office-[0-9]{1,3}$"),
                        bssid = emptyList(),
                    ),
            ),
        )

        val commaSsid = NetworkChecker.NetworkSnapshot("wifi", "Office,Guest", null, null)
        val regexQuantifierMatch = NetworkChecker.NetworkSnapshot("wifi", "Office-42", null, null)
        val regexQuantifierNoMatch = NetworkChecker.NetworkSnapshot("wifi", "Office-1234", null, null)

        assertTrue(NetworkConditionChecker.checkConditionSnapshot(commaSsid, "network=wifi&wifiGroup=office").matched)
        assertTrue(NetworkConditionChecker.checkConditionSnapshot(regexQuantifierMatch, "network=wifi&wifiGroup=office").matched)
        assertFalse(NetworkConditionChecker.checkConditionSnapshot(regexQuantifierNoMatch, "network=wifi&wifiGroup=office").matched)
    }
}
