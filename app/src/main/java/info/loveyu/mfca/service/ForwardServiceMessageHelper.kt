package info.loveyu.mfca.service

import info.loveyu.mfca.debug.RuleTraceRecord
import info.loveyu.mfca.debug.RuleTraceRecorder
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.util.LogLevel
import info.loveyu.mfca.util.LogManager

internal fun ForwardService.handleMessage(message: InputMessage) {
    LogManager.log(LogLevel.DEBUG, "FS", "NATIVE handleMessage: source=${message.source}, data=${String(message.data).take(30)}")
    LogManager.log(LogLevel.DEBUG, "TRACE:FS", "handleMessage called: source=${message.source}")
    if (!ForwardService.isReceivingEnabled) {
        LogManager.logDebug("FS", "接收已暂停, 忽略消息: source=${message.source}, data=${String(message.data).take(200)}")
        RuleTraceRecorder.recordShortCircuit(
            inputMessage = message,
            status = RuleTraceRecord.STATUS_PAUSED,
            stage = "service",
            summary = "全局接收已暂停，忽略消息",
        )
        return
    }

    ForwardService.incrementReceived()
    ForwardService.onStatsChanged?.invoke()

    LogManager.logDebug("TRACE:FS", "Calling ruleEngine.process for ${message.source}")
    ruleEngineRef?.process(message)

    if (LogManager.isDebugEnabled()) {
        if (message.headers.isNotEmpty()) {
            LogManager.logDebug("MESSAGE", "Headers: ${info.loveyu.mfca.util.SensitiveRedactor.redactHeaders(message.headers)}")
        }
        LogManager.logDebug("MESSAGE", "Processed: ${message.source} -> ${String(message.data).take(1000)}")
    }
}
