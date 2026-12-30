package info.loveyu.mfca.service

import info.loveyu.mfca.debug.RuleTraceRecord
import info.loveyu.mfca.debug.RuleTraceRecorder
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.pipeline.core.previewBytes
import info.loveyu.mfca.util.LogLevel
import info.loveyu.mfca.util.LogManager

internal fun ForwardService.handleMessage(message: InputMessage) {
    val debugEnabled = LogManager.isDebugEnabled()
    if (debugEnabled) {
        LogManager.log(
            LogLevel.DEBUG,
            "FS",
            "NATIVE handleMessage: source=${message.source}, len=${message.data.size}, preview=${previewBytes(message.data)}",
        )
        LogManager.log(LogLevel.DEBUG, "TRACE:FS", "handleMessage called: source=${message.source}")
    }
    if (!ForwardService.isReceivingEnabled) {
        if (debugEnabled) {
            LogManager.logDebug(
                "FS",
                "接收已暂停, 忽略消息: source=${message.source}, len=${message.data.size}, preview=${previewBytes(message.data)}",
            )
        }
        RuleTraceRecorder.recordShortCircuit(
            inputMessage = message,
            status = RuleTraceRecord.STATUS_PAUSED,
            stage = "service",
            summary = "全局接收已暂停，忽略消息",
        )
        return
    }

    ForwardService.incrementReceived()
    ForwardService.notifyStatsChanged()

    if (debugEnabled) {
        LogManager.logDebug("TRACE:FS", "Calling ruleEngine.process for ${message.source}")
    }
    ruleEngineRef?.process(message)

    if (debugEnabled) {
        if (message.headers.isNotEmpty()) {
            LogManager.logDebug("MESSAGE", "Headers: ${info.loveyu.mfca.util.SensitiveRedactor.redactHeaders(message.headers)}")
        }
        LogManager.logDebug("MESSAGE", "Processed: ${message.source} (len=${message.data.size}) -> ${previewBytes(message.data)}")
    }
}
