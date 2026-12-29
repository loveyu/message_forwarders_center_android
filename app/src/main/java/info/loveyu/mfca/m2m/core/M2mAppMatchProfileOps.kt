package info.loveyu.mfca.m2m.core

import info.loveyu.mfca.config.models.AppMatchProfileConfig
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.util.LogManager

/**
 * 分应用匹配方案（全局与自定义方案）的定义合并及增删改查逻辑。
 * 由 [M2mManager] 在 `stateLock` 保护下委托调用。
 */
internal object M2mAppMatchProfileOps {
    val builtInLockedProfiles: Set<String> = setOf("global", "proxyOnly")

    val defaultProfiles: Map<String, AppMatchProfileConfig> =
        linkedMapOf(
            "global" to AppMatchProfileConfig(mode = M2mAccessControlMode.acceptAll, packages = emptyList()),
            "proxyOnly" to AppMatchProfileConfig(mode = M2mAccessControlMode.proxyOnly, packages = emptyList()),
        )

    fun baseProfileDefs(appMatchProfiles: Map<String, AppMatchProfileConfig>): Map<String, AppMatchProfileConfig> =
        appMatchProfiles.ifEmpty { defaultProfiles }

    fun effectiveProfileDefs(
        appMatchProfiles: Map<String, AppMatchProfileConfig>,
        store: M2mStateStore?,
    ): Map<String, AppMatchProfileConfig> {
        val base = baseProfileDefs(appMatchProfiles)
        val customNames = store?.getCustomAppMatchProfileNames().orEmpty()
        if (customNames.isEmpty()) return base
        val merged = LinkedHashMap(base)
        customNames.forEach { name ->
            if (name !in builtInLockedProfiles && !merged.containsKey(name)) {
                merged[name] = AppMatchProfileConfig(mode = M2mAccessControlMode.include, packages = emptyList())
            }
        }
        return merged
    }

    private val PROFILE_NAME_REGEX = Regex("^[a-zA-Z0-9._-]+$")

    fun create(
        profileName: String,
        mode: M2mAccessControlMode,
        packages: List<String>,
        appMatchProfiles: Map<String, AppMatchProfileConfig>,
        store: M2mStateStore?,
        currentState: M2mUiState,
        onMarkNeedsRestart: (String) -> Unit,
    ): Result<Unit> {
        val trimmed = profileName.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("方案名称不能为空"))
        }
        if (!trimmed.matches(PROFILE_NAME_REGEX)) {
            return Result.failure(IllegalArgumentException("方案名称仅支持字母、数字、点、下划线和短横线"))
        }
        if (trimmed in builtInLockedProfiles) {
            return Result.failure(IllegalArgumentException("不能覆盖内置方案 $trimmed"))
        }
        val stateStore = store ?: return Result.failure(IllegalStateException("M2mManager 尚未初始化"))
        if (!baseProfileDefs(appMatchProfiles).containsKey(trimmed)) {
            stateStore.addCustomAppMatchProfileName(trimmed)
        }
        stateStore.setAppMatchProfileOverride(trimmed, mode, packages)
        if (isRunningOnProfile(currentState, trimmed)) {
            onMarkNeedsRestart("分应用方案 $trimmed 已更新，需重启生效")
        }
        return Result.success(Unit)
    }

    fun deleteCustom(
        profileName: String,
        appMatchProfiles: Map<String, AppMatchProfileConfig>,
        store: M2mStateStore?,
        currentState: M2mUiState,
        onMarkNeedsRestart: (String) -> Unit,
    ): Boolean {
        val stateStore = store ?: return false
        if (profileName in builtInLockedProfiles) return false
        if (baseProfileDefs(appMatchProfiles).containsKey(profileName)) {
            // YAML 中已定义的方案只允许恢复默认，不删除
            reset(profileName, stateStore, currentState, onMarkNeedsRestart)
            return true
        }
        stateStore.removeCustomAppMatchProfileName(profileName)
        stateStore.clearAppMatchProfileOverride(profileName)
        if (stateStore.getSelectedAppMatchProfile() == profileName) {
            stateStore.setSelectedAppMatchProfile(null)
        }
        if (isRunningOnProfile(currentState, profileName)) {
            onMarkNeedsRestart("分应用方案 $profileName 已删除，需重启生效")
        }
        return true
    }

    fun selectGlobal(
        profileName: String,
        appMatchProfiles: Map<String, AppMatchProfileConfig>,
        store: M2mStateStore?,
        currentState: M2mUiState,
        onMarkNeedsRestart: (String) -> Unit,
    ): Boolean {
        if (!effectiveProfileDefs(appMatchProfiles, store).containsKey(profileName)) {
            LogManager.logWarn("VPN", "Attempted to select unknown appMatchProfile: $profileName")
            return false
        }
        val stateStore = store ?: return false
        val prev = stateStore.getSelectedAppMatchProfile()
        stateStore.setSelectedAppMatchProfile(profileName)
        if (prev == profileName) return false
        val running = currentState.runningCandidateName
        val runningBound =
            running?.let { name ->
                currentState.candidates.firstOrNull { it.config.name == name }?.boundAppMatchProfileName
            }
        if (running != null && runningBound == null) {
            onMarkNeedsRestart("全局分应用方案已切换至 $profileName，需重启生效")
        }
        return true
    }

    fun update(
        profileName: String,
        mode: M2mAccessControlMode,
        packages: List<String>,
        appMatchProfiles: Map<String, AppMatchProfileConfig>,
        store: M2mStateStore?,
        currentState: M2mUiState,
        onMarkNeedsRestart: (String) -> Unit,
    ): Boolean {
        if (profileName in builtInLockedProfiles) {
            LogManager.logWarn("VPN", "Attempted to modify built-in read-only appMatchProfile: $profileName")
            return false
        }
        if (!effectiveProfileDefs(appMatchProfiles, store).containsKey(profileName)) {
            LogManager.logWarn("VPN", "Attempted to update unknown appMatchProfile: $profileName")
            return false
        }
        store?.setAppMatchProfileOverride(profileName, mode, packages)
        if (isRunningOnProfile(currentState, profileName)) {
            onMarkNeedsRestart("分应用方案 $profileName 已修改，需重启生效")
        }
        return true
    }

    fun reset(
        profileName: String,
        store: M2mStateStore?,
        currentState: M2mUiState,
        onMarkNeedsRestart: (String) -> Unit,
    ) {
        store?.clearAppMatchProfileOverride(profileName)
        if (isRunningOnProfile(currentState, profileName)) {
            onMarkNeedsRestart("分应用方案 $profileName 已恢复 YAML 默认，需重启生效")
        }
    }

    private fun isRunningOnProfile(state: M2mUiState, profileName: String): Boolean {
        val running = state.runningCandidateName ?: return false
        val runningProfile =
            state.candidates.firstOrNull { it.config.name == running }?.effectiveAppMatchProfileName
        return runningProfile == profileName
    }
}
