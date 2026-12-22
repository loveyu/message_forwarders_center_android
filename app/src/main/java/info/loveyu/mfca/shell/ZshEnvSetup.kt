package info.loveyu.mfca.shell

import android.content.Context
import android.system.Os
import info.loveyu.mfca.util.LogManager
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 内置 Zsh 运行环境初始化器：
 * - 定位 `nativeLibraryDir/libzsh.so`；
 * - 首次按需解压 `assets/shell/terminfo` 与 `assets/shell/zsh-functions.zip`；
 * - 首次在 `$HOME/.zshrc` 生成开箱即用的默认配置（绝不覆盖用户已有修改）；
 * - 在 `files/shell/bin/zsh` 维护符号链接，便于在子 shell 中直接执行 `zsh`。
 */
internal object ZshEnvSetup {
    private const val TAG = "ZSH_ENV"
    private const val ZSH_LIB_NAME = "libzsh.so"
    private const val FUNCTIONS_VERSION = "zsh-5.9-v1"
    private val TERMINFO_ENTRIES =
        listOf(
            "x/xterm-256color",
            "x/xterm",
            "d/dumb",
        )

    private val initLock = Any()

    fun resolveZshBinary(context: Context): File? {
        val nativeDir = context.applicationInfo.nativeLibraryDir ?: return null
        val f = File(nativeDir, ZSH_LIB_NAME)
        return if (f.exists() && f.canExecute()) f else null
    }

    fun terminfoDir(context: Context): File = File(context.filesDir, "shell/terminfo")

    fun functionsDir(context: Context): File = File(context.filesDir, "shell/zsh/functions")

    fun ensureReady(context: Context, homeDir: File) {
        val appCtx = context.applicationContext
        synchronized(initLock) {
            extractTerminfoIfNeeded(appCtx)
            extractFunctionsIfNeeded(appCtx)
            ensureDefaultZshrc(homeDir)
            ensureZshSymlink(appCtx)
        }
    }

    private fun extractTerminfoIfNeeded(context: Context) {
        val dstRoot = terminfoDir(context)
        for (rel in TERMINFO_ENTRIES) {
            val outFile = File(dstRoot, rel)
            if (outFile.exists() && outFile.length() > 0L) continue
            runCatching {
                outFile.parentFile?.mkdirs()
                context.assets.open("shell/terminfo/$rel").use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
            }.onFailure { err ->
                LogManager.logWarn(TAG, "解压 terminfo [$rel] 失败: ${err.message}")
            }
        }
    }

    private fun extractFunctionsIfNeeded(context: Context) {
        val dstDir = functionsDir(context)
        val stamp = File(dstDir, ".version")
        if (stamp.exists() && runCatching { stamp.readText().trim() }.getOrNull() == FUNCTIONS_VERSION) {
            return
        }
        runCatching {
            if (dstDir.exists()) dstDir.deleteRecursively()
            dstDir.mkdirs()
            val canonicalRoot = dstDir.canonicalPath + File.separator
            context.assets.open("shell/zsh-functions.zip").use { raw ->
                ZipInputStream(raw).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val target = File(dstDir, entry.name)
                        if (!target.canonicalPath.startsWith(canonicalRoot)) {
                            continue
                        }
                        target.parentFile?.mkdirs()
                        target.outputStream().use { out -> zis.copyTo(out) }
                    }
                }
            }
            stamp.writeText(FUNCTIONS_VERSION)
            LogManager.logInfo(TAG, "已解压 Zsh 核心补全函数至 ${dstDir.absolutePath}")
        }.onFailure { err ->
            LogManager.logWarn(TAG, "解压 zsh-functions.zip 失败: ${err.message}")
        }
    }

    private fun ensureDefaultZshrc(homeDir: File) {
        val zshrc = File(homeDir, ".zshrc")
        val shouldWrite =
            !zshrc.exists() ||
                runCatching { zshrc.readText().contains(LEGACY_PROMPT_LINE) }.getOrDefault(false)
        if (!shouldWrite) return
        runCatching {
            zshrc.writeText(DEFAULT_ZSHRC)
        }.onFailure { err ->
            LogManager.logWarn(TAG, "写入默认 .zshrc 失败: ${err.message}")
        }
    }

    private fun ensureZshSymlink(context: Context) {
        val zshBin = resolveZshBinary(context) ?: return
        val link = File(CliPluginManager.binDir(context), "zsh")
        val existing = runCatching { Os.readlink(link.absolutePath) }.getOrNull()
        if (existing == zshBin.absolutePath) return
        runCatching { link.delete() }
        runCatching { Os.symlink(zshBin.absolutePath, link.absolutePath) }
    }

    private const val LEGACY_PROMPT_LINE = "PROMPT='%F{green}%Bflowgate%b%f:%F{cyan}%~%f%# '"

    private val DEFAULT_ZSHRC =
        """
        # FlowGate 内置 Zsh 默认配置（可自由修改，不会自动覆盖）
        export HISTFILE="${'$'}HOME/.zsh_history"
        export HISTSIZE=5000
        export SAVEHIST=5000

        setopt AUTO_CD
        setopt HIST_IGNORE_DUPS
        setopt HIST_IGNORE_SPACE
        setopt SHARE_HISTORY
        setopt INTERACTIVE_COMMENTS
        setopt COMPLETE_IN_WORD
        setopt PROMPT_SUBST

        if [ -n "${'$'}FG_ZSH_FPATH" ] && [ -d "${'$'}FG_ZSH_FPATH" ]; then
          fpath=("${'$'}FG_ZSH_FPATH" ${'$'}fpath)
        fi

        autoload -Uz colors compinit
        colors
        compinit -C -d "${'$'}{TMPDIR:-/tmp}/.zcompdump"

        zstyle ':completion:*' menu select
        zstyle ':completion:*' matcher-list 'm:{a-zA-Z}={A-Za-z}'

        # 零子进程轻量 Git 分支提示（仅读取 .git/HEAD，手机端无卡顿）
        _fg_git_branch() {
          local dir="${'$'}PWD" head ref
          while [ -n "${'$'}dir" ]; do
            if [ -f "${'$'}dir/.git/HEAD" ]; then
              read -r head < "${'$'}dir/.git/HEAD" 2>/dev/null || return
              case "${'$'}head" in
                ref:*) ref="${'$'}{head#ref: refs/heads/}" ;;
                *) ref="${'$'}{head[1,7]}" ;;
              esac
              printf ' (%s)' "${'$'}ref"
              return
            fi
            [ "${'$'}dir" = "/" ] && break
            dir="${'$'}{dir%/*}"
            [ -z "${'$'}dir" ] && dir="/"
          done
        }

        # 参考本机两行式 PROMPT（第一行紧凑路径 + Git 分支，第二行全宽输入命令）
        PROMPT='%F{green}fg%f:%B%F{blue}%2~%f%b%F{yellow}${'$'}(_fg_git_branch)%f
        %(!.#.${'$'}) '

        # 常用按键绑定（兼容 xterm.js 与手机扩展键栏）
        bindkey -e
        bindkey '^R' history-incremental-search-backward
        bindkey '^[[A' history-beginning-search-backward
        bindkey '^[[B' history-beginning-search-forward
        bindkey '^[[H' beginning-of-line
        bindkey '^[[F' end-of-line
        bindkey '^[[3~' delete-char

        alias ll='ls -la'
        alias la='ls -A'
        alias l='ls -CF'
        """.trimIndent() + "\n"
}
