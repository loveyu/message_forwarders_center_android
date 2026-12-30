package info.loveyu.mfca.pipeline.core

import android.content.Context
import android.provider.Settings
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.CallConfig
import info.loveyu.mfca.config.models.RuleConfig
import info.loveyu.mfca.debug.RuleTraceRecord
import info.loveyu.mfca.debug.RuleTraceRecorder
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.pipeline.enrich.Enricher
import info.loveyu.mfca.pipeline.enrich.GotifyIconEnricher
import info.loveyu.mfca.pipeline.enrich.ClipboardRelayEnricher
import info.loveyu.mfca.pipeline.enrich.IconUploadEnricher
import info.loveyu.mfca.pipeline.expression.*
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

class RuleEngine(
    private val config: AppConfig,
    internal val context: Context? = null,
    internal val onForwarded: (() -> Unit)? = null,
) {
    private val rules = mutableMapOf<String, RuleConfig>()
    private val inputRulesMap = ConcurrentHashMap<String, MutableList<RuleConfig>>()
    internal val callConfigs = ConcurrentHashMap<String, CallConfig>()

    internal val expressionEngine = ExpressionEngine()
    internal val clipboardCheckedTexts = ThreadLocal<MutableSet<String>>()

    private val workerPool =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "fg-rule-engine").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    private val scope = CoroutineScope(workerPool + SupervisorJob())

    internal val enrichers = ConcurrentHashMap<String, Enricher>()

    // 复用 HttpOutput 共享连接池与 Dispatcher，避免每个 RuleEngine 额外常驻独立 OkHttp 线程池
    private val callTag = Any()
    private val callHttpClientLazy = lazy {
        info.loveyu.mfca.output.http.HttpOutput.newSharedClientBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
    private val callHttpClient: OkHttpClient
        get() = callHttpClientLazy.value

    internal val callHandler by lazy {
        RuleEngineCallHandler(callConfigs, callHttpClient, expressionEngine, context, callTag)
    }
    internal val outputDispatcher =
        RuleEngineOutputDispatcher(
            dispatcherLookup = { name -> OutputManager.getOutputPluginDispatcher(name) },
        )

    init {
        config.rules.forEach { rule ->
            rules[rule.name] = rule
            rule.froms.forEach { from ->
                inputRulesMap.getOrPut(from) { mutableListOf() }.add(rule)
            }
        }
        config.calls.forEach { call -> callConfigs[call.name] = call }

        val gotifyIconEnricher = GotifyIconEnricher(context)
        enrichers[gotifyIconEnricher.type] = gotifyIconEnricher
        val iconUploadEnricher = IconUploadEnricher(context)
        enrichers[iconUploadEnricher.type] = iconUploadEnricher
        val clipboardRelayEnricher = ClipboardRelayEnricher(context)
        enrichers[clipboardRelayEnricher.type] = clipboardRelayEnricher

        context?.let { ctx ->
            val appCtx = ctx.applicationContext

            expressionEngine.clipboardUpdateBeforeFn = { text ->
                clipboardCheckedTexts.get()?.add(text)
                ClipboardHistoryDbHelper.getSecondsSinceLastUpdate(appCtx, text)
            }

            expressionEngine.registerRawDataFunction(
                "clipboardNew",
                RawDataFunction("clipboardNew") { data, args ->
                    val seconds = args.getOrNull(0)
                    val maxAgeMs =
                        when (seconds) {
                            is Long -> seconds * 1000L
                            is Double -> (seconds * 1000).toLong()
                            is String -> seconds.toLongOrNull()?.times(1000L) ?: 10_000L
                            else -> 10_000L
                        }
                    val text = String(data)
                    val sec = expressionEngine.clipboardUpdateBeforeFn?.invoke(text) ?: -1L
                    sec < 0 || sec * 1000 > maxAgeMs
                },
            )

            expressionEngine.deviceIdValue =
                Settings.Secure.getString(appCtx.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        }

        precompileExpressions()
    }

    private fun precompileExpressions() {
        val expressions = mutableListOf<String>()
        config.rules.forEach { rule ->
            rule.pipeline.forEach { step ->
                step.transform?.filter?.let { expressions.add(it) }
            }
        }
        config.deadLetter.pipeline.forEach { step ->
            step.transform?.filter?.let { expressions.add(it) }
        }
        expressionEngine.precompileExpressions(expressions)
        LogManager.logDebug("RULE", "Precompiled ${expressions.size} filter expressions")
    }

    fun process(inputMessage: InputMessage) {
        LogManager.logDebug("RULE", "process: source=${inputMessage.source}, dataLen=${inputMessage.data.size}")
        val matchingRules = inputRulesMap[inputMessage.source]
        if (matchingRules == null) {
            LogManager.logDebug("RULE", "No rules for source=${inputMessage.source}")
            RuleTraceRecorder.recordShortCircuit(
                inputMessage = inputMessage,
                status = RuleTraceRecord.STATUS_NO_RULE,
                stage = "rule_match",
                summary = "未匹配到任何规则 (source=${inputMessage.source})",
            )
            return
        }
        LogManager.logDebug("RULE", "Source ${inputMessage.source} matched ${matchingRules.size} rules")
        val traceSession = RuleTraceRecorder.startSession(inputMessage, matchingRules.size)

        matchingRules.forEachIndexed { ruleIndex, rule ->
            val collector = traceSession?.let { RuleLiveTraceCollector(it, ruleIndex, rule.name) }
            if (context != null && (!rule.whenCondition.isNullOrBlank() || !rule.deny.isNullOrBlank())) {
                if (!info.loveyu.mfca.util.network.NetworkChecker.shouldEnable(context, rule.whenCondition, rule.deny)) {
                    LogManager.logDebug("RULE", "Rule [${rule.name}] skipped by when/deny condition")
                    collector?.finishRule()
                    return@forEachIndexed
                }
            }
            scope.launch {
                try {
                    executeRulePipeline(rule, inputMessage, collector)
                    collector?.finishRule()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogManager.logError("RULE", "Error processing rule ${rule.name}: ${e.message}")
                    collector?.finishRule(e.message ?: e::class.java.simpleName)
                    handleError(rule, inputMessage, e)
                }
            }
        }
    }

    fun processSync(inputMessage: InputMessage) {
        val matchingRules = inputRulesMap[inputMessage.source] ?: return

        matchingRules.forEach { rule ->
            if (context != null && (!rule.whenCondition.isNullOrBlank() || !rule.deny.isNullOrBlank())) {
                if (!info.loveyu.mfca.util.network.NetworkChecker.shouldEnable(context, rule.whenCondition, rule.deny)) {
                    LogManager.logDebug("RULE", "Rule [${rule.name}] skipped by when/deny condition")
                    return@forEach
                }
            }
            try {
                executeRulePipelineSync(rule, inputMessage, collector = null)
            } catch (e: Exception) {
                LogManager.logError("RULE", "Error processing rule ${rule.name}: ${e.message}")
                handleError(rule, inputMessage, e)
            }
        }
    }

    fun processDeadLetter(message: InputMessage) {
        val dlConfig = config.deadLetter
        if (!dlConfig.enabled || dlConfig.pipeline.isEmpty()) {
            LogManager.logDebug("RULE", "Dead letter pipeline not configured, dropping message")
            return
        }

        val syntheticRule =
            RuleConfig(
                name = "_deadLetter",
                froms = listOf(message.source),
                pipeline = dlConfig.pipeline,
            )

        LogManager.logDebug("RULE", "Processing dead letter message from=${message.source}")
        val traceSession =
            RuleTraceRecorder.startSession(
                inputMessage = message,
                expectedRuleCount = 1,
                triggerType = RuleTraceRecord.TRIGGER_DEAD_LETTER,
            )
        val collector = traceSession?.let { RuleLiveTraceCollector(it, 0, syntheticRule.name) }
        // 异步执行死信流水线，避免在队列消费协程内 runBlocking 阻塞后续消息或忽视停机取消
        scope.launch {
            try {
                executeRulePipeline(syntheticRule, message, collector)
                collector?.finishRule()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LogManager.logWarn("RULE", "Dead letter pipeline error: ${e.message}")
                collector?.finishRule(e.message ?: e::class.java.simpleName)
            }
        }
    }

    private fun handleError(rule: RuleConfig, inputMessage: InputMessage, error: Exception) {
        rule.onError?.forEach { step ->
            var effectiveData = inputMessage.data
            var effectiveHeaders = inputMessage.headers
            if (step.transform != null) {
                val transformed =
                    applyTransform(
                        transform = step.transform,
                        data = effectiveData,
                        preParsedJson = null,
                        inputMessage = inputMessage,
                        expressionEngine = expressionEngine,
                        ruleName = rule.name,
                    )
                if (transformed != null) {
                    effectiveData = transformed.first
                    effectiveHeaders = transformed.second
                }
            }
            step.to.forEach { outputName ->
                val output = OutputManager.getOutput(outputName)
                if (output != null) {
                    val item =
                        info.loveyu.mfca.queue.QueueItem(
                            data = effectiveData,
                            headers = effectiveHeaders,
                            metadata =
                                mapOf(
                                    "rule" to rule.name,
                                    "error" to (error.message ?: "Unknown error"),
                                ),
                        )
                    LogManager.logDebug("RULE", "Error handler sending to $outputName for rule [${rule.name}]")
                    output.send(item, null)
                } else {
                    LogManager.logWarn("RULE", "Error handler: output not found: $outputName for rule [${rule.name}]")
                }
            }
        }
    }

    fun getRulesForInput(inputName: String): List<RuleConfig> = inputRulesMap[inputName] ?: emptyList()

    fun getAllRules(): Map<String, RuleConfig> = rules.toMap()

    fun getExpressionEngine(): ExpressionEngine = expressionEngine

    fun clearEnricherCaches() {
        enrichers.values.forEach { enricher ->
            when (enricher) {
                is GotifyIconEnricher -> enricher.clearCache()
                is IconUploadEnricher -> enricher.clearCache()
            }
        }
    }

    fun shutdown(clearGlobalCaches: Boolean = true) {
        scope.cancel()
        workerPool.close()
        expressionEngine.shutdown(clearRegexCache = clearGlobalCaches)
        enrichers.values.forEach { enricher ->
            when (enricher) {
                is GotifyIconEnricher -> enricher.shutdown()
                is IconUploadEnricher -> enricher.shutdown()
                is ClipboardRelayEnricher -> enricher.shutdown()
            }
        }
        // 仅取消本 RuleEngine 发出的在途 HTTP call，绝不销毁全局共享的 HttpOutput Dispatcher/连接池
        runCatching {
            val client =
                if (callHttpClientLazy.isInitialized()) callHttpClientLazy.value else null
            client?.dispatcher?.let { d ->
                d.queuedCalls().forEach { if (it.request().tag() === callTag) it.cancel() }
                d.runningCalls().forEach { if (it.request().tag() === callTag) it.cancel() }
            }
        }
    }
}
