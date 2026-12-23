package info.loveyu.mfca.debug

import info.loveyu.mfca.config.models.AppConfig
import org.json.JSONArray
import org.json.JSONObject

/** 组件拓扑有向边，供 Web 流程图视图与 Trace 叠加渲染使用。 */
internal data class ComponentTopologyEdge(
    val fromKey: String,
    val toKey: String,
    val kind: String,
    val label: String? = null,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("fromKey", fromKey)
            put("toKey", toKey)
            put("kind", kind)
            if (label != null) put("label", label)
        }
}

internal data class ComponentTopology(
    val edges: List<ComponentTopologyEdge>,
    val sourceMap: Map<String, List<String>>,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("edges", JSONArray(edges.map { it.toJson() }))
            val srcObj = JSONObject()
            sourceMap.forEach { (sourceName, keys) ->
                srcObj.put(sourceName, JSONArray(keys))
            }
            put("sourceMap", srcObj)
        }
}

/**
 * 基于当前 [AppConfig] 构建组件间结构化拓扑边与逻辑 Input source 映射。
 *
 * 所有节点键与 `ComponentStatus` 的 `type:id` 保持严格一致。
 */
internal fun buildComponentTopology(config: AppConfig?): ComponentTopology {
    if (config == null) {
        return ComponentTopology(edges = emptyList(), sourceMap = emptyMap())
    }

    val edges = mutableListOf<ComponentTopologyEdge>()
    val seenEdges = hashSetOf<String>()
    val sourceMap = linkedMapOf<String, MutableList<String>>()

    fun registerSource(sourceName: String, componentKey: String) {
        val list = sourceMap.getOrPut(sourceName) { mutableListOf() }
        if (componentKey !in list) list.add(componentKey)
    }

    fun addEdge(fromKey: String, toKey: String, kind: String, label: String? = null) {
        val dedup = "$fromKey->$toKey:$kind"
        if (seenEdges.add(dedup)) {
            edges.add(ComponentTopologyEdge(fromKey, toKey, kind, label))
        }
    }

    // 1. Inputs & Link -> Input
    config.inputs.http.forEach { http ->
        val id = if (http.linkId != null) "${http.name}@${http.linkId}" else http.name
        val key = "HTTP_INPUT:$id"
        registerSource(http.name, key)
        if (http.linkId != null) {
            addEdge("LINK:${http.linkId}", key, "link_in")
        }
    }

    config.inputs.link.forEach { linkInput ->
        val linkIds = linkInput.linkIds.ifEmpty { listOf(linkInput.linkId) }
        linkIds.forEach { linkId ->
            val key = "LINK_INPUT:${linkInput.name}@$linkId"
            registerSource(linkInput.name, key)
            addEdge("LINK:$linkId", key, "link_in")
        }
    }

    config.inputs.udp2raw.forEach { udp ->
        registerSource(udp.name, "UDP2RAW:${udp.name}")
    }

    config.inputs.notification.forEach { noti ->
        registerSource(noti.name, "SYSTEM_INPUT:${noti.name}")
    }

    config.inputs.action.forEach { action ->
        registerSource(action.name, "SYSTEM_INPUT:${action.name}")
    }

    config.inputs.system.forEach { sys ->
        registerSource(sys.name, "SYSTEM_INPUT:${sys.name}")
    }

    config.inputs.appMonitor.forEach { monitor ->
        registerSource(monitor.name, "SYSTEM_INPUT:${monitor.name}")
    }

    // 2. Input -> Rule & Rule -> Output
    config.rules.forEach { rule ->
        val ruleKey = "RULE:${rule.name}"
        val froms = rule.froms.ifEmpty { listOf(rule.from) }.filter { it.isNotBlank() }
        froms.forEach { src ->
            val inputKeys = sourceMap[src]
            if (!inputKeys.isNullOrEmpty()) {
                inputKeys.forEach { inputKey ->
                    addEdge(inputKey, ruleKey, "rule_from")
                }
            }
        }

        rule.pipeline.forEachIndexed { idx, step ->
            step.to.forEach { outputName ->
                addEdge(
                    fromKey = ruleKey,
                    toKey = "OUTPUT:$outputName",
                    kind = "rule_to",
                    label = if (rule.pipeline.size > 1) "Step ${idx + 1}" else null,
                )
            }
        }

        rule.onError.orEmpty().forEach { step ->
            step.to.forEach { outputName ->
                addEdge(
                    fromKey = ruleKey,
                    toKey = "OUTPUT:$outputName",
                    kind = "rule_error",
                    label = "onError",
                )
            }
        }
    }

    // 3. Output -> Queue / Link
    config.outputs.http.forEach { httpOut ->
        val outKey = "OUTPUT:${httpOut.name}"
        httpOut.queue?.name?.let { q ->
            addEdge(outKey, "QUEUE:queue:$q", "output_queue", label = "queue")
        }
        httpOut.onFailureQueue?.name?.let { q ->
            addEdge(outKey, "QUEUE:queue:$q", "output_fail_queue", label = "onFailure")
        }
    }

    config.outputs.link.forEach { linkOut ->
        val outKey = "OUTPUT:${linkOut.name}"
        linkOut.queue?.name?.let { q ->
            addEdge(outKey, "QUEUE:queue:$q", "output_queue", label = "queue")
        }
        linkOut.onFailureQueue?.name?.let { q ->
            addEdge(outKey, "QUEUE:queue:$q", "output_fail_queue", label = "onFailure")
        }
        val linkIds = linkOut.linkIds.ifEmpty { listOf(linkOut.linkId) }.filter { it.isNotBlank() }
        linkIds.forEach { linkId ->
            addEdge(outKey, "LINK:$linkId", "output_link")
        }
    }

    config.outputs.internal.forEach { internalOut ->
        val outKey = "OUTPUT:${internalOut.name}"
        internalOut.queue?.name?.let { q ->
            addEdge(outKey, "QUEUE:queue:$q", "output_queue", label = "queue")
        }
    }

    return ComponentTopology(edges = edges, sourceMap = sourceMap)
}
