package info.loveyu.mfca.input

import android.content.Context
import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.config.models.ReplayConfig
import info.loveyu.mfca.config.models.ReplayProvider
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.http.GotifyApiConfig
import info.loveyu.mfca.util.http.GotifyApiSupport
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class GotifyReplaySupport(
    context: Context,
    private val config: LinkInputConfig,
    private val dispatchMessage: (InputMessage) -> Unit,
) {
    private data class PendingInput(
        val data: ByteArray,
        val headers: Map<String, String>,
    )

    private enum class EnsureStateResult {
        READY_TO_CATCH_UP,
        INITIALIZED_BASELINE,
        FAILED,
    }

    private val replayConfig: ReplayConfig = config.replay!!
    private val prefs = context.getSharedPreferences("mfca_prefs", Context.MODE_PRIVATE)
    private var scope: CoroutineScope? = null
    private val lock = Any()
    private val pendingInputs = ArrayDeque<PendingInput>()
    private val linkStateListener: (String, Boolean) -> Unit = { linkId, connected ->
        if (connected && linkId == config.linkId) {
            scheduleSync("connected")
        }
    }

    @Volatile private var running = false
    private var stateLoaded = false
    private var syncInProgress = false
    private var catchUpPending = false
    private var resyncNeeded = false
    private var pendingReconnectSync = false
    private var lifecycleEpoch = 0L
    private var lastSeenId = 0L

    private val stateKey = "gotify_replay_last_seen:${config.name}:${config.linkId}"
    private val replayClient =
        GotifyReplayClient(
            appContext = context.applicationContext,
            config = config,
            isRunning = { running },
            extractIdFromJson = ::extractMessageId,
        )

    fun start() {
        if (!isEnabled(config)) return
        val myEpoch: Long
        synchronized(lock) {
            if (running) return
            running = true
            myEpoch = ++lifecycleEpoch
            syncInProgress = false
            catchUpPending = false
            resyncNeeded = false
            pendingReconnectSync = false
            // 启动前同步加载本地持久化水位，防止实时消息在 scheduleSync 前抢跑覆盖旧水位
            if (!stateLoaded && replayConfig.persistState && prefs.contains(stateKey)) {
                lastSeenId = prefs.getLong(stateKey, 0L)
                stateLoaded = true
            }
            scope?.cancel()
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        }
        LinkManager.addLinkStateListener(linkStateListener)
        val stillActive = synchronized(lock) { running && lifecycleEpoch == myEpoch }
        if (!stillActive) {
            LinkManager.removeLinkStateListener(linkStateListener)
            return
        }
        val alreadyConnected = LinkManager.getLink(config.linkId)?.isConnected() == true
        val alreadySyncing = synchronized(lock) { syncInProgress }
        if (alreadyConnected && !alreadySyncing) {
            scheduleSync("startup")
        }
    }

    fun stop() {
        if (!isEnabled(config)) return
        val scopeToCancel =
            synchronized(lock) {
                running = false
                lifecycleEpoch++
                syncInProgress = false
                catchUpPending = false
                resyncNeeded = false
                pendingReconnectSync = false
                pendingInputs.clear()
                scope.also { scope = null }
            }
        replayClient.cancelActiveCall()
        scopeToCancel?.cancel()
        LinkManager.removeLinkStateListener(linkStateListener)
    }

    fun handleRealtimeMessage(data: ByteArray, headers: Map<String, String>) {
        val messageId = extractMessageId(data)
        if (messageId == null) {
            dispatchMessage(InputMessage(source = config.name, data = data.copyOf(), headers = headers))
            return
        }

        val shouldDispatch =
            synchronized(lock) {
                if (!running) return
                if (syncInProgress) {
                    if (pendingInputs.size < MAX_PENDING_INPUTS) {
                        pendingInputs.addLast(PendingInput(data.copyOf(), headers))
                    } else {
                        resyncNeeded = true
                    }
                    return
                }
                if (catchUpPending) {
                    // REST 回放尚未追赶成功时绝不推进水位，避免实时消息跳过未补拉的历史消息
                    !(stateLoaded && messageId <= lastSeenId)
                } else {
                    markSeenIfNewLocked(messageId, persistImmediately = true)
                }
            }

        if (!shouldDispatch) {
            LogManager.logDebug("REPLAY", "Skipped duplicate Gotify message for ${config.name}: id=$messageId")
            return
        }
        dispatchRealtimePayload(data.copyOf(), headers, messageId)
    }

    private fun scheduleSync(reason: String) {
        val pair =
            synchronized(lock) {
                val activeScope = scope
                if (!running || activeScope == null) return
                catchUpPending = true
                if (syncInProgress) {
                    resyncNeeded = true
                    if (reason == "connected") {
                        pendingReconnectSync = true
                    }
                    return
                }
                syncInProgress = true
                lifecycleEpoch to activeScope
            }
        val (myEpoch, activeScope) = pair

        activeScope.launch {
            var currentReason = reason
            var syncSucceeded = false
            try {
                while (true) {
                    // 每轮同步（含 coalesced_reconnect）均重置成功标志，防止前轮成功掩盖后轮失败误推水位
                    syncSucceeded = false
                    ensureActive()
                    if (synchronized(lock) { !running || lifecycleEpoch != myEpoch }) return@launch
                    if (!ForwardService.isReceivingEnabled) {
                        LogManager.logDebug("REPLAY", "Global receiving paused, skipping Gotify replay for ${config.name}")
                        return@launch
                    }
                    val apiConfig = GotifyApiSupport.resolveApiConfig(config.linkId, replayConfig)
                    if (apiConfig == null) {
                        LogManager.logWarn("REPLAY", "No Gotify API config for ${config.name} (${config.linkId}), skipping replay")
                        return@launch
                    }

                    when (ensureStateLoaded(apiConfig)) {
                        EnsureStateResult.FAILED -> {
                            LogManager.logWarn("REPLAY", "Baseline init failed for ${config.name}, will retry on next reconnect")
                            return@launch
                        }
                        EnsureStateResult.INITIALIZED_BASELINE -> {
                            syncSucceeded = true
                        }
                        EnsureStateResult.READY_TO_CATCH_UP -> {
                            val sinceId = synchronized(lock) { lastSeenId }
                            val missingMessages =
                                replayClient.fetchMissingMessages(
                                    apiConfig = apiConfig,
                                    lastProcessedId = sinceId,
                                    rawPageSize = replayConfig.pageSize,
                                    rawMaxPages = replayConfig.maxPages,
                                    rawMaxMessages = replayConfig.maxMessages,
                                )
                            if (missingMessages == null) {
                                LogManager.logWarn("REPLAY", "Replay fetch aborted mid-pagination for ${config.name}, preserving watermark id=$sinceId")
                                return@launch
                            }
                            if (missingMessages.isNotEmpty()) {
                                LogManager.logInfo("REPLAY", "Replaying ${missingMessages.size} Gotify messages for ${config.name} after $currentReason")
                            }
                            var persistedId: Long? = null
                            try {
                                missingMessages.forEachIndexed { idx, payload ->
                                    ensureActive()
                                    if (synchronized(lock) { !running || lifecycleEpoch != myEpoch }) return@launch
                                    if (!ForwardService.isReceivingEnabled) {
                                        LogManager.logDebug("REPLAY", "Receiving paused mid-replay for ${config.name}, stopping at id=${persistedId ?: sinceId}")
                                        return@launch
                                    }
                                    if (deliverReplayPayload(payload)) {
                                        persistedId = payload.id
                                    }
                                    if (idx + 1 < missingMessages.size) {
                                        delay(REPLAY_THROTTLE_MS)
                                    }
                                }
                                syncSucceeded = true
                            } finally {
                                persistedId?.let { persistLastSeenId(it) }
                            }
                        }
                    }

                    while (true) {
                        val batch =
                            synchronized(lock) {
                                if (!running || lifecycleEpoch != myEpoch) {
                                    pendingInputs.clear()
                                    return@launch
                                }
                                if (pendingInputs.isEmpty()) {
                                    if (resyncNeeded) {
                                        resyncNeeded = false
                                        pendingReconnectSync = false
                                        currentReason = "coalesced_reconnect"
                                        null
                                    } else {
                                        syncInProgress = false
                                        if (syncSucceeded) {
                                            catchUpPending = false
                                        }
                                        return@launch
                                    }
                                } else {
                                    val queued = pendingInputs.toList()
                                    pendingInputs.clear()
                                    queued
                                }
                            }
                        if (batch == null) break
                        batch.forEach { pendingInput ->
                            if (synchronized(lock) { !running || lifecycleEpoch != myEpoch }) return@launch
                            deliverRealtimeMessage(
                                data = pendingInput.data,
                                headers = pendingInput.headers,
                                messageId = extractMessageId(pendingInput.data),
                                advanceWatermark = true,
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogManager.logWarn("REPLAY", "Replay sync failed for ${config.name}: ${e.message}")
            } finally {
                // 异常或失败退出时排空 pendingInputs，但 syncSucceeded=false 时绝不推进覆盖未追赶的旧水位；
                // 若期间收到了新的外部 connected 事件，在退出后补发一次重同步避免漏拉
                var triggerFollowUpReconnect = false
                while (true) {
                    val batch: List<PendingInput> =
                        synchronized(lock) {
                            if (lifecycleEpoch != myEpoch) {
                                emptyList()
                            } else if (!running || pendingInputs.isEmpty()) {
                                if (!running) pendingInputs.clear()
                                if (running && pendingReconnectSync) {
                                    triggerFollowUpReconnect = true
                                }
                                syncInProgress = false
                                if (syncSucceeded) {
                                    catchUpPending = false
                                }
                                resyncNeeded = false
                                pendingReconnectSync = false
                                emptyList()
                            } else {
                                val queued = pendingInputs.toList()
                                pendingInputs.clear()
                                queued
                            }
                        }
                    if (batch.isEmpty()) break
                    batch.forEach { pendingInput ->
                        if (synchronized(lock) { !running || lifecycleEpoch != myEpoch }) return@forEach
                        deliverRealtimeMessage(
                            data = pendingInput.data,
                            headers = pendingInput.headers,
                            messageId = extractMessageId(pendingInput.data),
                            advanceWatermark = syncSucceeded,
                        )
                    }
                }
                if (triggerFollowUpReconnect) {
                    scheduleSync("coalesced_reconnect")
                }
            }
        }
    }

    private fun ensureStateLoaded(apiConfig: GotifyApiConfig): EnsureStateResult {
        synchronized(lock) {
            if (stateLoaded) return EnsureStateResult.READY_TO_CATCH_UP
        }

        if (replayConfig.persistState && prefs.contains(stateKey)) {
            val persistedId = prefs.getLong(stateKey, 0L)
            synchronized(lock) {
                lastSeenId = persistedId
                stateLoaded = true
            }
            LogManager.logDebug("REPLAY", "Loaded persisted Gotify replay state for ${config.name}: id=$persistedId")
            return EnsureStateResult.READY_TO_CATCH_UP
        }

        val page = replayClient.fetchPage(apiConfig, limit = 1, since = null) ?: return EnsureStateResult.FAILED
        val latestId = page.messages.firstOrNull()?.id ?: 0L
        synchronized(lock) {
            lastSeenId = latestId
            stateLoaded = true
        }
        persistLastSeenId(latestId)
        LogManager.logInfo("REPLAY", "Initialized Gotify replay baseline for ${config.name}: id=$latestId")
        return EnsureStateResult.INITIALIZED_BASELINE
    }

    private fun deliverReplayPayload(payload: GotifyReplayPayload): Boolean {
        if (!markSeenIfNew(payload.id, persistImmediately = false)) return false
        val headers =
            mutableMapOf(
                "gotify_replay" to "true",
                "gotify_replay_source" to "gotifyApi",
                "gotify_message_id" to payload.id.toString(),
            )
        dispatchMessage(
            InputMessage(
                source = config.name,
                data = payload.json.toByteArray(),
                headers = headers,
            ),
        )
        return true
    }

    private fun deliverRealtimeMessage(
        data: ByteArray,
        headers: Map<String, String>,
        messageId: Long?,
        advanceWatermark: Boolean,
    ) {
        if (messageId != null) {
            if (advanceWatermark) {
                if (!markSeenIfNew(messageId, persistImmediately = true)) {
                    LogManager.logDebug("REPLAY", "Skipped duplicate Gotify message for ${config.name}: id=$messageId")
                    return
                }
            } else if (synchronized(lock) { stateLoaded && messageId <= lastSeenId }) {
                LogManager.logDebug("REPLAY", "Skipped duplicate Gotify message for ${config.name}: id=$messageId")
                return
            }
        }

        dispatchRealtimePayload(data, headers, messageId)
    }

    private fun dispatchRealtimePayload(
        data: ByteArray,
        headers: Map<String, String>,
        messageId: Long?,
    ) {
        val mergedHeaders = headers.toMutableMap()
        if (messageId != null && !mergedHeaders.containsKey("gotify_message_id")) {
            mergedHeaders["gotify_message_id"] = messageId.toString()
        }
        dispatchMessage(InputMessage(source = config.name, data = data, headers = mergedHeaders))
    }

    private fun markSeenIfNew(messageId: Long, persistImmediately: Boolean): Boolean =
        synchronized(lock) { markSeenIfNewLocked(messageId, persistImmediately) }

    private fun markSeenIfNewLocked(messageId: Long, persistImmediately: Boolean): Boolean {
        if (stateLoaded && messageId <= lastSeenId) {
            return false
        }
        if (messageId > lastSeenId) {
            lastSeenId = messageId
            stateLoaded = true
            if (persistImmediately) {
                persistLastSeenId(messageId)
            }
        }
        return true
    }

    private fun persistLastSeenId(messageId: Long) {
        if (!replayConfig.persistState) return
        prefs.edit().putLong(stateKey, messageId).apply()
    }

    private fun extractMessageId(data: ByteArray): Long? =
        try {
            extractMessageId(JSONObject(String(data)))
        } catch (_: Exception) {
            null
        }

    private fun extractMessageId(json: JSONObject): Long? {
        val path = replayConfig.messageIdPath.split('.').filter { it.isNotBlank() }
        if (path.isEmpty()) return null

        var current: Any = json
        for (segment in path) {
            current =
                when (current) {
                    is JSONObject -> if (current.has(segment)) current.get(segment) else return null
                    else -> return null
                }
        }

        return when (current) {
            is Number -> current.toLong()
            is String -> current.toLongOrNull()
            else -> null
        }
    }

    companion object {
        private const val MAX_PENDING_INPUTS = 1000
        private const val REPLAY_THROTTLE_MS = 25L

        fun isEnabled(config: LinkInputConfig): Boolean {
            val replay = config.replay ?: return false
            return replay.enabled && replay.provider == ReplayProvider.gotifyApi
        }
    }
}
