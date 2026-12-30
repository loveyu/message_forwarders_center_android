package info.loveyu.mfca.pipeline.enrich

/**
 * Enricher 接口
 * 用于在 pipeline 中对消息数据进行丰富（如注入图标 URL）
 */
interface Enricher {
    val type: String

    /** 标记是否会产生外部写副作用（如远端上传/覆写槽位），用于 dryRun 演练隔离。 */
    val hasWriteSideEffect: Boolean
        get() = false

    /**
     * 对消息数据进行丰富处理
     * @param json 原始 JSON 数据
     * @param parameter enricher 参数（如 linkId）
     * @return 丰富后的 JSON 数据，未修改或跳过返回 null
     */
    suspend fun enrich(json: org.json.JSONObject, parameter: String): org.json.JSONObject?
}

/**
 * Enricher 明确要求中止当前规则步骤时抛出的异常（例如大体积中继上传失败，必须阻断而非透传原包）。
 */
class EnrichAbortException(message: String) : RuntimeException(message)
