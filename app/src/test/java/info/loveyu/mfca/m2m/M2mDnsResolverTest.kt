package info.loveyu.mfca.m2m

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.M2mDnsRuleConfig
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mProfileManager
import info.loveyu.mfca.m2m.core.M2mDnsResolver
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.core.M2mSwitchCoordinator
import info.loveyu.mfca.m2m.models.M2mEffectiveDnsConfig
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.util.network.NetworkChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

class M2mDnsResolverTest {

    @Test
    fun configLoader_parsesM2mDnsWithoutM2mInputs() {
        val yaml =
            """
            networkGroups:
              office:
                ssid: ["Corp-WiFi"]
            m2mDns:
              - name: global_fixed
                direct: true
                hosts:
                  api.example.com: 1.2.3.4
                  nas.example.com:
                    - 1.2.3.4
                    - 2001:db8::1
              - name: office_dns
                when: wifiGroup=office
                deny: network=mobile
                direct: true
                hosts:
                  nas.example.com: 10.10.1.10
                nameserverPolicy:
                  "*.corp.local": 10.10.0.53
                  "+.internal.org":
                    - 10.10.0.53
                    - https://dns.corp.local/dns-query
            """.trimIndent()

        val config = ConfigLoader.loadConfig(yaml)
        assertTrue("inputs.m2m 为空时 m2mDns 应正常解析不报错", config.inputs.m2m.isEmpty())
        assertEquals(2, config.m2mDns.size)

        val globalRule = config.m2mDns[0]
        assertEquals("global_fixed", globalRule.name)
        assertTrue(globalRule.enabled)
        assertNull(globalRule.whenCondition)
        assertTrue(globalRule.direct)
        assertEquals(listOf("1.2.3.4"), globalRule.hosts["api.example.com"])
        assertEquals(listOf("1.2.3.4", "2001:db8::1"), globalRule.hosts["nas.example.com"])

        val officeRule = config.m2mDns[1]
        assertEquals("office_dns", officeRule.name)
        assertEquals("wifiGroup=office", officeRule.whenCondition)
        assertEquals("network=mobile", officeRule.deny)
        assertEquals(listOf("10.10.0.53"), officeRule.nameserverPolicy["*.corp.local"])
        assertEquals(
            listOf("10.10.0.53", "https://dns.corp.local/dns-query"),
            officeRule.nameserverPolicy["+.internal.org"],
        )
    }

    @Test
    fun resolveWithMatcher_scopedNetworkRuleOverridesGlobalRuleRegardlessOfOrder() {
        val rules =
            listOf(
                // 特定网络规则故意写在全局规则之前，仍应覆盖全局同名域名
                M2mDnsRuleConfig(
                    name = "home",
                    whenCondition = "wifiGroup=home",
                    direct = true,
                    hosts = mapOf("nas.example.com" to listOf("192.168.1.10")),
                    nameserverPolicy = mapOf("*.home.lan" to listOf("192.168.1.1")),
                ),
                M2mDnsRuleConfig(
                    name = "global",
                    hosts = mapOf(
                        "nas.example.com" to listOf("1.2.3.4"),
                        "api.example.com" to listOf("5.6.7.8"),
                    ),
                ),
                M2mDnsRuleConfig(
                    name = "office_disabled",
                    enabled = false,
                    whenCondition = "wifiGroup=home",
                    hosts = mapOf("api.example.com" to listOf("10.0.0.1")),
                ),
                M2mDnsRuleConfig(
                    name = "office_unmatched",
                    whenCondition = "wifiGroup=office",
                    hosts = mapOf("git.corp.local" to listOf("10.10.0.2")),
                ),
            )

        val inHome =
            M2mDnsResolver.resolveWithMatcher(rules) { whenCond, _ ->
                if (whenCond == null || whenCond == "wifiGroup=home") {
                    NetworkChecker.EnableResult(true, null)
                } else {
                    NetworkChecker.EnableResult(false, "WiFi 不匹配")
                }
            }

        assertEquals(listOf("192.168.1.10"), inHome.hosts["nas.example.com"])
        assertEquals(listOf("5.6.7.8"), inHome.hosts["api.example.com"])
        assertFalse(inHome.hosts.containsKey("git.corp.local"))
        assertEquals(listOf("192.168.1.1"), inHome.nameserverPolicy["*.home.lan"])
        assertEquals(
            listOf("DOMAIN,nas.example.com,DIRECT", "DOMAIN-WILDCARD,*.home.lan,DIRECT"),
            inHome.directRules,
        )
        assertEquals(4, inHome.ruleStatuses.size)
        assertTrue(inHome.ruleStatuses[0].matched)
        assertTrue(inHome.ruleStatuses[1].matched)
        assertFalse(inHome.ruleStatuses[2].matched)
        assertFalse(inHome.ruleStatuses[3].matched)

        // 离开家庭 WiFi 后，全局规则继续生效且指纹变化
        val outsideHome =
            M2mDnsResolver.resolveWithMatcher(rules) { whenCond, _ ->
                NetworkChecker.EnableResult(whenCond == null, if (whenCond == null) null else "WiFi 不匹配")
            }
        assertEquals(listOf("1.2.3.4"), outsideHome.hosts["nas.example.com"])
        assertTrue(outsideHome.nameserverPolicy.isEmpty())
        assertTrue(outsideHome.directRules.isEmpty())
        assertNotEquals(inHome.fingerprint, outsideHome.fingerprint)
    }

    @Test
    fun toDirectRules_convertsExactWildcardSuffixAndMetaPatterns() {
        assertEquals(listOf("DOMAIN,api.example.com,DIRECT"), M2mDnsResolver.toDirectRules("api.example.com"))
        assertEquals(listOf("DOMAIN-SUFFIX,corp.local,DIRECT"), M2mDnsResolver.toDirectRules("+.corp.local"))
        assertEquals(listOf("DOMAIN-WILDCARD,*.corp.local,DIRECT"), M2mDnsResolver.toDirectRules("*.corp.local"))
        assertEquals(listOf("DOMAIN-WILDCARD,*.sub.local,DIRECT"), M2mDnsResolver.toDirectRules(".sub.local"))
        assertEquals(listOf("GEOSITE,cn,DIRECT"), M2mDnsResolver.toDirectRules("geosite:cn"))
        assertEquals(
            listOf("GEOSITE,cn,DIRECT", "GEOSITE,private,DIRECT"),
            M2mDnsResolver.toDirectRules("geosite:cn,private"),
        )
        assertEquals(listOf("RULE-SET,corp,DIRECT"), M2mDnsResolver.toDirectRules("rule-set:corp"))
        assertEquals(
            listOf("RULE-SET,Corp,DIRECT", "RULE-SET,Lan,DIRECT"),
            M2mDnsResolver.toDirectRules("rule-set:Corp,Lan"),
        )
        assertEquals(
            listOf("DOMAIN,a.com,DIRECT", "DOMAIN-SUFFIX,b.com,DIRECT"),
            M2mDnsResolver.toDirectRules("a.com, +.b.com"),
        )
        assertTrue("纯 IP 不应生成 DOMAIN 规则", M2mDnsResolver.toDirectRules("10.0.0.1").isEmpty())
        assertTrue("裸通配符 * 不应劫持全流量直连", M2mDnsResolver.toDirectRules("*").isEmpty())
        assertTrue("裸 + 不应生成非法规则", M2mDnsResolver.toDirectRules("+").isEmpty())
        assertTrue("+.* 应被拦截", M2mDnsResolver.toDirectRules("+.*").isEmpty())
        assertTrue("*. 应被拦截", M2mDnsResolver.toDirectRules("*.").isEmpty())
        assertTrue("连续点域名应被拦截", M2mDnsResolver.toDirectRules("a..b.com").isEmpty())
        assertTrue("尾随点域名应被拦截", M2mDnsResolver.toDirectRules("foo.com.").isEmpty())
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun buildRuntimeProfileContent_mergesHostsPolicyAndDirectRules() {
        val source =
            """
            port: 7890
            hosts:
              existing.local: 192.168.0.1
              nas.example.com: 9.9.9.9
            dns:
              use-hosts: false
              nameserver:
                - 223.5.5.5
              nameserver-policy:
                existing.dns: 8.8.8.8
                "*.corp.local": 1.1.1.1
            rules:
              - DOMAIN,nas.example.com,DIRECT
              - DOMAIN-SUFFIX,google.com,PROXY
              - MATCH,PROXY
            """.trimIndent()

        val effectiveDns =
            M2mEffectiveDnsConfig(
                hosts = linkedMapOf(
                    "nas.example.com" to listOf("192.168.1.10"),
                    "dual.example.com" to listOf("1.2.3.4", "2001:db8::1"),
                ),
                nameserverPolicy = linkedMapOf(
                    "*.corp.local" to listOf("10.10.0.53"),
                    "+.internal.org" to listOf("10.10.0.53", "10.10.0.54"),
                ),
                directRules = listOf("DOMAIN,nas.example.com,DIRECT", "DOMAIN-WILDCARD,*.corp.local,DIRECT"),
                fingerprint = "fp1",
            )

        val rendered =
            M2mProfileManager.buildRuntimeProfileContent(
                source = source,
                localProxyPort = 17890,
                apiPort = 9090,
                apiSecret = "sec",
                effectiveDns = effectiveDns,
            )

        val root = Load(LoadSettings.builder().build()).loadFromString(rendered) as Map<String, Any?>
        val hosts = root["hosts"] as Map<String, Any?>
        assertEquals("192.168.0.1", hosts["existing.local"])
        assertEquals("192.168.1.10", hosts["nas.example.com"])
        assertEquals(listOf("1.2.3.4", "2001:db8::1"), hosts["dual.example.com"])

        val dns = root["dns"] as Map<String, Any?>
        assertEquals(true, dns["use-hosts"])
        assertEquals(true, dns["direct-nameserver-follow-policy"])
        val policy = dns["nameserver-policy"] as Map<String, Any?>
        assertEquals("8.8.8.8", policy["existing.dns"])
        assertEquals("10.10.0.53", policy["*.corp.local"])
        assertEquals(listOf("10.10.0.53", "10.10.0.54"), policy["+.internal.org"])
        // effectiveDns.nameserverPolicy 必须位于源 YAML 已有条目之前，确保先匹配覆盖策略
        val policyKeys = policy.keys.toList()
        assertTrue(
            "预期覆盖策略前置，实际顺序: $policyKeys",
            policyKeys.indexOf("*.corp.local") < policyKeys.indexOf("existing.dns"),
        )

        val rules = root["rules"] as List<String>
        assertEquals(
            listOf(
                "DOMAIN,nas.example.com,DIRECT",
                "DOMAIN-WILDCARD,*.corp.local,DIRECT",
                "DOMAIN-SUFFIX,google.com,PROXY",
                "MATCH,PROXY",
            ),
            rules,
        )
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun buildRuntimeProfileContent_leavesSourceUntouchedWhenEffectiveDnsIsEmpty() {
        val source =
            """
            dns:
              use-hosts: false
            rules:
              - MATCH,PROXY
            """.trimIndent()

        val rendered =
            M2mProfileManager.buildRuntimeProfileContent(
                source = source,
                localProxyPort = 17890,
                apiPort = 9090,
                apiSecret = "sec",
                effectiveDns = M2mEffectiveDnsConfig.EMPTY,
            )

        val root = Load(LoadSettings.builder().build()).loadFromString(rendered) as Map<String, Any?>
        val dns = root["dns"] as Map<String, Any?>
        assertEquals(false, dns["use-hosts"])
        assertNull(root["hosts"])
        assertEquals(listOf("MATCH,PROXY"), root["rules"])
    }

    @Test
    fun switchCoordinator_debouncesDnsChangeOnSameCandidateAndIgnoresOffline() {
        val coordinator = M2mSwitchCoordinator(debounceMs = 5_000L)
        val runningState =
            M2mUiState(
                hasVpnConfig = true,
                isEnabled = true,
                runtimeStatus = M2mRuntimeStatus.running,
                activeCandidateName = "main",
                runningCandidateName = "main",
                runningDnsFingerprint = "fp_old",
                effectiveDns = M2mEffectiveDnsConfig(fingerprint = "fp_new"),
                hasActiveNetwork = true,
                switchMode = M2mSwitchMode.manual,
            )

        val (wait1, changed1) = coordinator.checkDebounceLocked(runningState, "main", nowMs = 1_000L, targetDnsFingerprint = "fp_new")
        assertEquals(5_000L, wait1)
        assertTrue(changed1)
        assertNull("仅 DNS 变更时不应把内部键暴露为 pendingSwitchCandidateName", coordinator.pendingSwitchCandidateName)

        val (wait2, changed2) = coordinator.checkDebounceLocked(runningState, "main", nowMs = 6_000L, targetDnsFingerprint = "fp_new")
        assertEquals(0L, wait2)
        assertFalse(changed2)

        // 断网期间不应触发 DNS 防抖重启
        val offlineState = runningState.copy(hasActiveNetwork = false)
        val (offlineWait, _) = coordinator.checkDebounceLocked(offlineState, "main", nowMs = 7_000L, targetDnsFingerprint = "fp_new")
        assertEquals(0L, offlineWait)
    }

    @Test
    fun computeConfigSyncAction_restartsOnEffectiveDnsChangeAndIgnoresWhenUnused() {
        val coordinator = M2mSwitchCoordinator(debounceMs = 5_000L)
        val candidate = M2mInputConfig(name = "main", configUrl = "https://example.com/a.yaml")
        val state = M2mUiState(activeCandidateName = "main", runningCandidateName = "main")

        // m2m 未运行时，即使 m2mDns 变更也忽略
        assertEquals(
            M2mManager.ConfigSyncAction.NONE,
            coordinator.computeConfigSyncAction(
                hasLiveRuntime = false,
                runningName = null,
                prevConfigs = emptyList(),
                newConfigs = emptyList(),
                prevProfiles = emptyMap(),
                newProfiles = emptyMap(),
                prevCoreUrl = null,
                newCoreUrl = null,
                rebuiltState = state,
                prevDnsFingerprint = "fp1",
                newDnsFingerprint = "fp2",
            ),
        )

        // 运行中且生效 DNS 指纹变化时触发重启
        val onlineState = state.copy(hasActiveNetwork = true)
        assertEquals(
            M2mManager.ConfigSyncAction.RESTART,
            coordinator.computeConfigSyncAction(
                hasLiveRuntime = true,
                runningName = "main",
                prevConfigs = listOf(candidate),
                newConfigs = listOf(candidate),
                prevProfiles = emptyMap(),
                newProfiles = emptyMap(),
                prevCoreUrl = null,
                newCoreUrl = null,
                rebuiltState = onlineState,
                prevDnsFingerprint = "fp1",
                newDnsFingerprint = "fp2",
            ),
        )

        // 断网保活期间仅 DNS 指纹变化时不应强拆重启
        assertEquals(
            M2mManager.ConfigSyncAction.NONE,
            coordinator.computeConfigSyncAction(
                hasLiveRuntime = true,
                runningName = "main",
                prevConfigs = listOf(candidate),
                newConfigs = listOf(candidate),
                prevProfiles = emptyMap(),
                newProfiles = emptyMap(),
                prevCoreUrl = null,
                newCoreUrl = null,
                rebuiltState = state.copy(hasActiveNetwork = false),
                prevDnsFingerprint = "fp1",
                newDnsFingerprint = "fp2",
            ),
        )

        // 生效指纹未变时无需重启
        assertEquals(
            M2mManager.ConfigSyncAction.NONE,
            coordinator.computeConfigSyncAction(
                hasLiveRuntime = true,
                runningName = "main",
                prevConfigs = listOf(candidate),
                newConfigs = listOf(candidate),
                prevProfiles = emptyMap(),
                newProfiles = emptyMap(),
                prevCoreUrl = null,
                newCoreUrl = null,
                rebuiltState = onlineState,
                prevDnsFingerprint = "fp1",
                newDnsFingerprint = "fp1",
            ),
        )
    }

    @Test
    fun resolveWithMatcher_normalizesHostCaseAndPreservesPolicyOrderInFingerprint() {
        val rulesA =
            listOf(
                M2mDnsRuleConfig(
                    name = "r1",
                    hosts = mapOf("API.Example.COM" to listOf("1.1.1.1")),
                    nameserverPolicy = linkedMapOf("a.corp" to listOf("10.0.0.1"), "b.corp" to listOf("10.0.0.2")),
                ),
            )
        val rulesB =
            listOf(
                M2mDnsRuleConfig(
                    name = "r1",
                    hosts = mapOf("api.example.com" to listOf("1.1.1.1")),
                    nameserverPolicy = linkedMapOf("b.corp" to listOf("10.0.0.2"), "a.corp" to listOf("10.0.0.1")),
                ),
            )
        val resA = M2mDnsResolver.resolveWithMatcher(rulesA) { _, _ -> NetworkChecker.EnableResult(true, null) }
        val resB = M2mDnsResolver.resolveWithMatcher(rulesB) { _, _ -> NetworkChecker.EnableResult(true, null) }
        assertEquals(listOf("1.1.1.1"), resA.hosts["api.example.com"])
        assertNotEquals("nameserverPolicy 顺序变更必须改变指纹", resA.fingerprint, resB.fingerprint)

        // 高优特定网络规则的 nameserverPolicy 必须排在低优全局规则之前
        val layered =
            M2mDnsResolver.resolveWithMatcher(
                listOf(
                    M2mDnsRuleConfig(
                        name = "global_policy",
                        nameserverPolicy = linkedMapOf("+.corp.local" to listOf("223.5.5.5")),
                    ),
                    M2mDnsRuleConfig(
                        name = "office_policy",
                        whenCondition = "wifiGroup=office",
                        nameserverPolicy = linkedMapOf("git.corp.local" to listOf("10.10.0.53")),
                    ),
                ),
            ) { _, _ -> NetworkChecker.EnableResult(true, null) }
        val keys = layered.nameserverPolicy.keys.toList()
        assertEquals(listOf("git.corp.local", "+.corp.local"), keys)
    }
}
