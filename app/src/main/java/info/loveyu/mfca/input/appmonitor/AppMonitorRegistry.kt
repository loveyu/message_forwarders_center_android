package info.loveyu.mfca.input.appmonitor

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** 当前运行中的 `AppMonitorInput` 全局轻量注册表，供工具页与 Debug API 查询与触发手动测试。 */
internal object AppMonitorRegistry {
    private val active = CopyOnWriteArrayList<AppMonitorInput>()
    private val _stateVersion = MutableStateFlow(0L)

    /** 监控目标状态变更版本号，供首页告警条与组件页实时刷新。 */
    val stateVersion: StateFlow<Long> = _stateVersion.asStateFlow()

    fun notifyStateChanged() {
        _stateVersion.update { it + 1L }
    }

    fun register(input: AppMonitorInput) {
        active.removeAll { it.inputName == input.inputName }
        active.add(input)
        notifyStateChanged()
    }

    fun unregister(input: AppMonitorInput) {
        active.remove(input)
        notifyStateChanged()
    }

    fun listInputs(): List<AppMonitorInput> = active.toList()

    fun findInput(inputName: String): AppMonitorInput? = active.firstOrNull { it.inputName == inputName }

    /** 汇总所有托管监控项的运行态快照。 */
    fun buildAllSnapshotsJson(): JSONObject {
        val nowMs = System.currentTimeMillis()
        val monitors = JSONArray()
        val allTargets = JSONArray()
        active.forEach { input ->
            val snap = input.buildSnapshotJson(nowMs)
            monitors.put(snap)
            val tArr = snap.optJSONArray("targets")
            if (tArr != null) {
                for (i in 0 until tArr.length()) {
                    allTargets.put(tArr.getJSONObject(i))
                }
            }
        }
        return JSONObject().apply {
            put("checkedAtMs", nowMs)
            put("monitorCount", monitors.length())
            put("targetCount", allTargets.length())
            put("monitors", monitors)
            put("targets", allTargets)
        }
    }
}
