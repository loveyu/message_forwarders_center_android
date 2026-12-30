package info.loveyu.mfca.plugin.core

import java.util.concurrent.atomic.AtomicLong

class SlotStats {
    private val _callCount = AtomicLong(0L)
    private val _passCount = AtomicLong(0L)
    private val _modifyCount = AtomicLong(0L)
    private val _dropCount = AtomicLong(0L)
    private val _errorCount = AtomicLong(0L)
    private val _totalTimeMs = AtomicLong(0L)

    val callCount: Long get() = _callCount.get()
    val passCount: Long get() = _passCount.get()
    val modifyCount: Long get() = _modifyCount.get()
    val dropCount: Long get() = _dropCount.get()
    val errorCount: Long get() = _errorCount.get()
    val totalTimeMs: Long get() = _totalTimeMs.get()

    internal fun incCall() {
        _callCount.incrementAndGet()
    }

    internal fun incPass() {
        _passCount.incrementAndGet()
    }

    internal fun incModify() {
        _modifyCount.incrementAndGet()
    }

    internal fun incDrop() {
        _dropCount.incrementAndGet()
    }

    internal fun incError() {
        _errorCount.incrementAndGet()
    }

    internal fun addTimeMs(deltaMs: Long) {
        _totalTimeMs.addAndGet(deltaMs)
    }

    /** 返回当前统计计数的独立快照副本。 */
    fun copy(): SlotStats =
        SlotStats().also { snap ->
            snap._callCount.set(_callCount.get())
            snap._passCount.set(_passCount.get())
            snap._modifyCount.set(_modifyCount.get())
            snap._dropCount.set(_dropCount.get())
            snap._errorCount.set(_errorCount.get())
            snap._totalTimeMs.set(_totalTimeMs.get())
        }
}

data class PluginLogEntry(
    val level: String,
    val message: String,
)

enum class PluginAction {
    MODIFY,
    PASS,
    DROP,
}

data class PluginAppliedResult(
    val dataBase64: String? = null,
    val headers: Map<String, String>? = null,
    val metadata: Map<String, String>? = null,
    val statusCode: Int? = null,
    val responseBody: String? = null,
    val responseHeaders: Map<String, String>? = null,
    val dropped: Boolean = false,
)

data class SlotConfigRefreshResult(
    val slot: Int,
    val pluginName: String,
    val success: Boolean,
    val pushed: Boolean = false,
    val sizeBytes: Long = 0L,
    val updatedMs: Long = 0L,
    val error: String? = null,
)
