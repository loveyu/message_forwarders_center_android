package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.http.HttpDownloader
import info.loveyu.mfca.util.network.NetworkChecker
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.util.concurrent.Callable
import java.util.concurrent.Executors

internal object M2mBatchOps {
    private const val BATCH_MAX_CONCURRENCY = 4

    fun downloadAllConfigs(
        context: Context,
        configs: List<M2mInputConfig>,
        onlyMatched: Boolean,
        onDownloaded: (configName: String, changed: Boolean) -> Unit,
    ): List<M2mManager.M2mBatchResult> {
        val targets =
            if (onlyMatched) {
                configs.filter {
                    it.enabled &&
                        NetworkChecker.getEnableReason(context, it.whenCondition, it.deny).enabled
                }
            } else {
                configs
            }
        if (targets.isEmpty()) return emptyList()
        val results =
            runBatchBounded(targets) { config ->
                M2mConfigCacheManager.downloadConfig(context, config).fold(
                    onSuccess = { changed ->
                        onDownloaded(config.name, changed)
                        M2mManager.M2mBatchResult(
                            name = config.name,
                            success = true,
                            message = if (changed) "已下载并更新缓存" else "已是最新（内容未变化）",
                        )
                    },
                    onFailure = { error ->
                        M2mManager.M2mBatchResult(
                            name = config.name,
                            success = false,
                            message = error.message ?: "下载失败",
                        )
                    },
                )
            }
        LogManager.logInfo(
            "VPN",
            "Batch download finished: ${results.count { it.success }}/${results.size} succeeded",
        )
        return results
    }

    fun validateAllCachedConfigs(
        context: Context,
        configs: List<M2mInputConfig>,
    ): List<M2mManager.M2mBatchResult> {
        val loader = Load(LoadSettings.builder().build())
        return configs.map { config ->
            val file = M2mConfigCacheManager.getCachedSourceFile(context, config.name)
            val envStatus = envStatusLabel(context, config)
            if (file == null || !file.exists()) {
                return@map M2mManager.M2mBatchResult(
                    name = config.name,
                    success = false,
                    message = "未缓存（$envStatus）",
                )
            }
            runCatching {
                val parsed = loader.loadFromString(file.readText())
                require(parsed is Map<*, *> && parsed.isNotEmpty()) {
                    "缓存内容不是有效的 YAML 映射"
                }
                val proxyCount = (parsed["proxies"] as? List<*>)?.size ?: 0
                val groupCount = (parsed["proxy-groups"] as? List<*>)?.size ?: 0
                M2mManager.M2mBatchResult(
                    name = config.name,
                    success = true,
                    message = "YAML 有效 · $proxyCount 节点 / $groupCount 分组（$envStatus）",
                )
            }.getOrElse { error ->
                M2mManager.M2mBatchResult(
                    name = config.name,
                    success = false,
                    message = "${error.message ?: "YAML 校验失败"}（$envStatus）",
                )
            }
        }
    }

    fun testAllConfigUrls(
        context: Context,
        configs: List<M2mInputConfig>,
    ): List<M2mManager.M2mBatchResult> {
        if (configs.isEmpty()) return emptyList()
        return runBatchBounded(configs) { config ->
            val loader = Load(LoadSettings.builder().build())
            val envStatus = envStatusLabel(context, config)
            val startNs = System.nanoTime()
            runCatching {
                val content =
                    HttpDownloader.downloadString(
                        config.configUrl,
                        HttpDownloader.Config(
                            connectTimeoutMs = 6_000L,
                            readTimeoutMs = 8_000L,
                            writeTimeoutMs = 6_000L,
                            callTimeoutMs = 10_000L,
                            sslRetryCount = 1,
                            tag = "vpn_config_test",
                            userAgent = "FlowGate-Android",
                            insecure = config.insecure,
                        ),
                    )
                val parsed = loader.loadFromString(content)
                require(parsed is Map<*, *> && parsed.isNotEmpty()) {
                    "返回内容不是有效的 YAML 映射"
                }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                val proxyCount = (parsed["proxies"] as? List<*>)?.size ?: 0
                val groupCount = (parsed["proxy-groups"] as? List<*>)?.size ?: 0
                M2mManager.M2mBatchResult(
                    name = config.name,
                    success = true,
                    message = "${elapsedMs}ms · $proxyCount 节点 / $groupCount 分组（$envStatus）",
                )
            }.getOrElse { error ->
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                M2mManager.M2mBatchResult(
                    name = config.name,
                    success = false,
                    message = "${elapsedMs}ms · ${error.message ?: "请求失败"}（$envStatus）",
                )
            }
        }
    }

    private fun envStatusLabel(context: Context, config: M2mInputConfig): String =
        when {
            !config.enabled -> "已禁用"
            NetworkChecker.getEnableReason(context, config.whenCondition, config.deny).enabled -> "当前命中"
            else -> "当前未命中"
        }

    private fun <T, R> runBatchBounded(items: List<T>, block: (T) -> R): List<R> {
        if (items.size <= 1) return items.map(block)
        val executor = Executors.newFixedThreadPool(minOf(BATCH_MAX_CONCURRENCY, items.size))
        return try {
            val futures = executor.invokeAll(items.map { item -> Callable { block(item) } })
            futures.map { it.get() }
        } finally {
            executor.shutdownNow()
        }
    }
}
