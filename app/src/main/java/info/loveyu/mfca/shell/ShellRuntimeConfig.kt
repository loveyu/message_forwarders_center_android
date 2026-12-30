package info.loveyu.mfca.shell

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import info.loveyu.mfca.debug.DebugApiManager
import info.loveyu.mfca.util.Preferences
import java.io.File

/** Shell 执行后端类型：内置本地 Shell 或外部 Termux / 兼容专用包。 */
enum class ShellRuntimeType {
    local,
    termux;

    companion object {
        fun parse(raw: String?, default: ShellRuntimeType = local): ShellRuntimeType {
            return when (raw?.trim()?.lowercase()) {
                "termux" -> termux
                "local", "sh", "system" -> local
                else -> default
            }
        }
    }
}

/** 外部 Termux / 专用包对接配置（允许自定义包名、Service、Action 与权限名）。 */
data class TermuxPluginConfig(
    val defaultRuntime: ShellRuntimeType = ShellRuntimeType.local,
    val packageName: String = DEFAULT_PACKAGE,
    val serviceClass: String = "",
    val runCommandAction: String = DEFAULT_ACTION,
    val permission: String = DEFAULT_PERMISSION,
    val workDir: String = "",
) {
    companion object {
        const val DEFAULT_PACKAGE = "com.termux"
        const val DEFAULT_ACTION = "com.termux.RUN_COMMAND"
        const val DEFAULT_PERMISSION = "com.termux.permission.RUN_COMMAND"

        fun load(context: Context): TermuxPluginConfig {
            val prefs = Preferences(context)
            return TermuxPluginConfig(
                defaultRuntime = ShellRuntimeType.parse(prefs.shellDefaultRuntime),
                packageName = prefs.termuxPackageName.trim().ifEmpty { DEFAULT_PACKAGE },
                serviceClass = prefs.termuxServiceClass.trim(),
                runCommandAction = prefs.termuxRunCommandAction.trim().ifEmpty { DEFAULT_ACTION },
                permission = prefs.termuxPermission.trim().ifEmpty { DEFAULT_PERMISSION },
                workDir = prefs.termuxWorkDir.trim(),
            )
        }

        fun save(context: Context, config: TermuxPluginConfig) {
            val prefs = Preferences(context)
            prefs.shellDefaultRuntime = config.defaultRuntime.name
            prefs.termuxPackageName = config.packageName.trim().ifEmpty { DEFAULT_PACKAGE }
            prefs.termuxServiceClass = config.serviceClass.trim()
            prefs.termuxRunCommandAction = config.runCommandAction.trim().ifEmpty { DEFAULT_ACTION }
            prefs.termuxPermission = config.permission.trim().ifEmpty { DEFAULT_PERMISSION }
            prefs.termuxWorkDir = config.workDir.trim()
        }
    }

    /** 解析目标 RunCommandService 类名；未显式填写时遵循标准 `<packageName>.app.RunCommandService`。 */
    fun resolvedServiceClass(): String {
        if (serviceClass.isNotBlank()) return serviceClass
        return "$packageName.app.RunCommandService"
    }

    /** 推导 Termux 内部默认 shell 路径（用于内联命令包装）。 */
    fun defaultTermuxShellPath(): String = "/data/data/$packageName/files/usr/bin/sh"

    /** 推导 Termux 内部默认工作目录。 */
    fun resolvedWorkDir(): String {
        if (workDir.isNotBlank()) return workDir
        return "/data/data/$packageName/files/home"
    }
}

/** 终端与外部 Termux / 专用包环境诊断结果。 */
data class ShellEnvironmentStatus(
    val localShellPath: String,
    val localShellAvailable: Boolean,
    val interactiveShellPath: String,
    val zshAvailable: Boolean,
    val ptyAvailable: Boolean,
    val ptyError: String?,
    val config: TermuxPluginConfig,
    val termuxInstalled: Boolean,
    val termuxVersionName: String?,
    val termuxPermissionGranted: Boolean,
    val termuxDiagnostic: String?,
)

/** Shell 运行环境检测与本地工作目录/环境变量初始化工具。 */
internal object ShellEnvironmentInspector {
    private const val ANDROID_SH = "/system/bin/sh"
    private const val FALLBACK_SH = "/bin/sh"

    fun resolveLocalShellPath(): String {
        return when {
            File(ANDROID_SH).canExecute() -> ANDROID_SH
            File(FALLBACK_SH).canExecute() -> FALLBACK_SH
            else -> ANDROID_SH
        }
    }

    fun resolveInteractiveShell(context: Context, preferred: String? = null): Pair<String, String> {
        if (!preferred.equals("sh", ignoreCase = true)) {
            val zshBin = ZshEnvSetup.resolveZshBinary(context)
            if (zshBin != null) {
                return zshBin.absolutePath to "zsh"
            }
        }
        return resolveLocalShellPath() to "sh"
    }

    fun inspect(context: Context): ShellEnvironmentStatus {
        val cfg = TermuxPluginConfig.load(context)
        val localShell = resolveLocalShellPath()
        val localAvailable = File(localShell).canExecute()
        val zshBin = ZshEnvSetup.resolveZshBinary(context)
        val interactiveShell = zshBin?.absolutePath ?: localShell

        var installed = false
        var versionName: String? = null
        try {
            val pkgInfo = context.packageManager.getPackageInfo(cfg.packageName, 0)
            installed = true
            versionName = pkgInfo.versionName
        } catch (_: PackageManager.NameNotFoundException) {
            installed = false
        } catch (_: Exception) {
            installed = false
        }

        val permGranted =
            if (cfg.permission.isBlank()) {
                true
            } else {
                ContextCompat.checkSelfPermission(context, cfg.permission) ==
                    PackageManager.PERMISSION_GRANTED
            }

        val diagnostic =
            when {
                !installed -> "未安装目标包 [${cfg.packageName}]"
                !permGranted -> "未授予 [${cfg.permission}] 权限（请在设置页授权）"
                else -> null
            }

        return ShellEnvironmentStatus(
            localShellPath = localShell,
            localShellAvailable = localAvailable,
            interactiveShellPath = interactiveShell,
            zshAvailable = zshBin != null,
            ptyAvailable = PtyNative.isAvailable(),
            ptyError = PtyNative.getLoadError(),
            config = cfg,
            termuxInstalled = installed,
            termuxVersionName = versionName,
            termuxPermissionGranted = permGranted,
            termuxDiagnostic = diagnostic,
        )
    }

    /** 确保本地终端默认目录就绪并返回主目录（使用 canonicalFile，保证 Zsh `%~` 正确缩略为 `~`）。 */
    fun ensureLocalHomeDir(context: Context): File {
        val home = File(context.filesDir, "shell/home")
        if (!home.exists()) home.mkdirs()
        val tmp = File(context.cacheDir, "shell/tmp")
        if (!tmp.exists()) tmp.mkdirs()
        return runCatching { home.canonicalFile }.getOrDefault(home)
    }

    /**
     * 组装本地 Shell 环境变量（注入 FlowGate 常用目录，避免污染外部不可信路径）。
     *
     * @param includeDebugToken 是否注入 `FG_DEBUG_URL`/`FG_DEBUG_TOKEN`；默认 `false`，
     *   仅交互式终端会话开启，避免非交互规则命令与子进程泄露全权限调试凭据。
     */
    fun buildLocalEnv(
        context: Context?,
        extraEnv: Map<String, String> = emptyMap(),
        includeDebugToken: Boolean = false,
    ): Map<String, String> {
        val env = linkedMapOf<String, String>()
        System.getenv().forEach { (k, v) ->
            if (k != null && v != null) env[k] = v
        }

        val defaultPath = "/system/bin:/system/xbin:/vendor/bin:/product/bin:/bin:/usr/bin"
        val currentPath = env["PATH"]
        env["PATH"] =
            if (currentPath.isNullOrBlank()) {
                defaultPath
            } else {
                "$currentPath:$defaultPath"
            }
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["LANG"] = "C.UTF-8"

        if (context != null) {
            val home = ensureLocalHomeDir(context)
            val tmp = File(context.cacheDir, "shell/tmp").apply { mkdirs() }
            val cliStatus = CliPluginManager.ensureStarted(context)
            ZshEnvSetup.ensureReady(context, home)
            val binPath = CliPluginManager.binDir(context).absolutePath
            env["PATH"] = "$binPath:${env["PATH"]}"
            if (cliStatus.running) {
                env["FG_CLI_SOCK"] = cliStatus.socketPath
            }
            val (interactivePath, _) = resolveInteractiveShell(context)
            env["SHELL"] = interactivePath
            env["HOME"] = home.absolutePath
            env["ZDOTDIR"] = home.absolutePath
            env["TERMINFO"] = ZshEnvSetup.terminfoDir(context).absolutePath
            env["FG_ZSH_FPATH"] = ZshEnvSetup.functionsDir(context).absolutePath
            env["TMPDIR"] = tmp.absolutePath
            env["FG_FILES"] = context.filesDir.absolutePath
            env["FG_CACHE"] = context.cacheDir.absolutePath
            env["FG_LOGS"] = File(context.filesDir, "logs").absolutePath
            // 参考本机两行式 PROMPT（第一行紧凑目录，第二行全宽输入命令）
            env["PS1"] = "\u001B[32mfg\u001B[0m:\u001B[1;34m\${PWD##*/}\u001B[0m\n$ "

            if (includeDebugToken) {
                val debugState = DebugApiManager.state.value
                if (debugState.isRunning && debugState.port > 0) {
                    env["FG_DEBUG_URL"] = "http://127.0.0.1:${debugState.port}"
                    if (debugState.token.isNotBlank()) {
                        env["FG_DEBUG_TOKEN"] = debugState.token
                    }
                }
            }
        }

        extraEnv.forEach { (k, v) ->
            if (k.isNotBlank()) env[k] = v
        }
        return env
    }
}
