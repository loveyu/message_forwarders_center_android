package info.loveyu.mfca.m2m

import info.loveyu.mfca.m2m.models.M2mConnectionItem
import info.loveyu.mfca.m2m.models.M2mConnectionsSnapshot
import info.loveyu.mfca.m2m.ui.M2mConnectionCopyHelper
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class M2mConnectionCopyHelperTest {

    private val sampleConn1 =
        M2mConnectionItem(
            id = "conn-1",
            host = "api.github.com",
            destinationIp = "140.82.114.6",
            destinationPort = "443",
            sourceIp = "172.19.0.1",
            sourcePort = "51234",
            network = "tcp",
            type = "Socks5",
            rule = "DOMAIN-SUFFIX",
            rulePayload = "github.com",
            chains = listOf("us01", "节点选择"),
            upload = 1024L,
            download = 2048L,
            start = "2026-12-22T21:00:00Z",
            process = "com.example.app",
        )

    private val sampleConn2 =
        M2mConnectionItem(
            id = "conn-2",
            host = "",
            destinationIp = "1.1.1.1",
            destinationPort = "53",
            network = "udp",
            rule = "MATCH",
            rulePayload = "",
            chains = listOf("DIRECT"),
            upload = 100L,
            download = 200L,
        )

    @Test
    fun `formats target, source, rule, chain, distinct targets, summary and JSON accurately`() {
        assertEquals("api.github.com:443", M2mConnectionCopyHelper.formatTarget(sampleConn1))
        assertEquals("1.1.1.1:53", M2mConnectionCopyHelper.formatTarget(sampleConn2))
        assertEquals("172.19.0.1:51234", M2mConnectionCopyHelper.formatSource(sampleConn1))
        assertEquals("DOMAIN-SUFFIX,github.com", M2mConnectionCopyHelper.formatRule(sampleConn1))
        assertEquals("MATCH", M2mConnectionCopyHelper.formatRule(sampleConn2))
        assertEquals("节点选择 → us01", M2mConnectionCopyHelper.formatChain(sampleConn1))

        val distinct = M2mConnectionCopyHelper.formatDistinctTargets(listOf(sampleConn1, sampleConn1.copy(id = "conn-3"), sampleConn2))
        assertEquals("api.github.com\n1.1.1.1", distinct)

        val summary = M2mConnectionCopyHelper.formatConnectionsSummary(listOf(sampleConn1, sampleConn2))
        assertTrue(summary.contains("api.github.com:443 | TCP | 节点选择 → us01 | DOMAIN-SUFFIX,github.com"))
        assertTrue(summary.contains("1.1.1.1:53 | UDP | DIRECT | MATCH"))

        val nodeSummary =
            M2mConnectionCopyHelper.formatNodeStatsSummary(
                listOf(Triple("us01", 2, 2048L to 1024L)),
            )
        assertTrue(nodeSummary.startsWith("us01 (2)"))

        val singleJson = JSONObject(M2mConnectionCopyHelper.formatConnectionJson(sampleConn1))
        assertEquals("conn-1", singleJson.getString("id"))
        assertEquals("api.github.com", singleJson.getString("host"))
        assertEquals("github.com", singleJson.getString("rulePayload"))

        val snapshotJson =
            JSONObject(
                M2mConnectionCopyHelper.formatSnapshotJson(
                    M2mConnectionsSnapshot(
                        downloadTotal = 2248L,
                        uploadTotal = 1124L,
                        connections = listOf(sampleConn1, sampleConn2),
                    ),
                ),
            )
        assertEquals(2, snapshotJson.getInt("connectionCount"))
        assertEquals(2, snapshotJson.getJSONArray("connections").length())
    }
}
