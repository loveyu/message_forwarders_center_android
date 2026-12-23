package info.loveyu.mfca.syncthing

import android.content.Context
import info.loveyu.mfca.util.LogManager
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * Syncthing `config.xml` 最小化读取与接管辅助（只改 `<gui>` 托管项与读取基础属性，不复刻整套 XML 编辑器）。
 */
internal object SyncthingConfigHelper {
    private const val TAG = "SYNCTHING_CFG"
    private const val API_KEY_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private const val API_KEY_LENGTH = 32
    private val secureRandom = SecureRandom()
    private val apiKeyLock = Any()

    // 缓存 config.xml 的 (path, mtime, length) -> apiKey，避免代理/探活高频重复 DOM 解析
    @Volatile private var cachedConfigKey: ConfigKeyCache? = null

    private data class ConfigKeyCache(
        val path: String,
        val lastModified: Long,
        val length: Long,
        val apiKey: String?,
    )

    /**
     * 获取当前有效的 GUI API Key：
     * 优先从 `home/config.xml` 读取，次选缓存文件，都不存在时生成 32 位随机 Key 并持久化。
     */
    fun getOrCreateApiKey(context: Context): String =
        synchronized(apiKeyLock) {
            val fromXml = readApiKeyFromConfig(File(SyncthingPaths.homeDir(context), "config.xml"))
            if (!fromXml.isNullOrBlank()) {
                persistApiKeyLocked(context, fromXml)
                return@synchronized fromXml
            }
            val keyFile = SyncthingPaths.apiKeyFile(context)
            if (keyFile.exists()) {
                val cached = runCatching { keyFile.readText(Charsets.UTF_8).trim() }.getOrNull()
                if (!cached.isNullOrBlank()) return@synchronized cached
            }
            val generated = generateApiKey()
            persistApiKeyLocked(context, generated)
            generated
        }

    fun persistApiKey(context: Context, apiKey: String) =
        synchronized(apiKeyLock) { persistApiKeyLocked(context, apiKey) }

    private fun persistApiKeyLocked(context: Context, apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) return
        var tmp: File? = null
        runCatching {
            val file = SyncthingPaths.apiKeyFile(context)
            // 已存在且内容一致时跳过写盘，避免轮询等只读路径产生无谓磁盘写入
            if (file.isFile && runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull() == trimmed) {
                return
            }
            val parent = file.parentFile?.apply { mkdirs() } ?: return
            val tmpFile = File(parent, ".api_key.${System.nanoTime()}.tmp")
            tmp = tmpFile
            tmpFile.writeText(trimmed, Charsets.UTF_8)
            if (!tmpFile.renameTo(file)) {
                tmpFile.copyTo(file, overwrite = true)
                tmpFile.delete()
            }
        }.onFailure {
            tmp?.let { f -> runCatching { f.delete() } }
        }
    }

    fun readApiKeyFromConfig(configFile: File): String? {
        if (!configFile.exists() || !configFile.isFile) return null
        val path = configFile.absolutePath
        val mod = configFile.lastModified()
        val len = configFile.length()
        val snap = cachedConfigKey
        if (snap != null && snap.path == path && snap.lastModified == mod && snap.length == len) {
            return snap.apiKey
        }
        val parsed =
            runCatching {
                val doc = parseXml(configFile)
                val gui = doc.getElementsByTagName("gui").item(0) as? Element ?: return@runCatching null
                childText(gui, "apikey")?.trim()?.takeIf { it.isNotEmpty() }
            }.getOrNull()
        cachedConfigKey = ConfigKeyCache(path, mod, len, parsed)
        return parsed
    }

    /** 读取 `config.xml` 中的 `localAnnounceEnabled`，解析失败默认返回 true。 */
    fun isLocalDiscoveryEnabled(configFile: File, fallback: Boolean = true): Boolean {
        if (!configFile.exists() || !configFile.isFile) return fallback
        return runCatching {
            val doc = parseXml(configFile)
            val options = doc.getElementsByTagName("options").item(0) as? Element ?: return@runCatching fallback
            val raw = childText(options, "localAnnounceEnabled")?.trim()
            raw?.toBooleanStrictOrNull() ?: fallback
        }.getOrDefault(fallback)
    }

    /**
     * 接管从 `syncthing-android` 或其他实例导入的 `config.xml`：
     * - 将 `<gui>` 绑定为 `127.0.0.1:<guiPort>`、`enabled="true"`、`tls="false"`
     * - 清除旧 `<user>` / `<password>`（避免旧端密文密码导致本机 WebView 无法免密登录）
     * - 保留现有 `<apikey>`（若为空则生成新 Key），返回最终使用的 API Key
     * - 保留全部目录、设备及业务同步配置不变
     */
    fun adoptImportedConfig(configFile: File, guiPort: Int): String {
        require(configFile.exists() && configFile.isFile) { "导入配置缺少 config.xml" }
        val doc = parseXml(configFile)
        val root = doc.documentElement ?: error("config.xml 缺少根节点")

        val gui =
            (root.getElementsByTagName("gui").item(0) as? Element)
                ?: doc.createElement("gui").also { root.appendChild(it) }

        gui.setAttribute("enabled", "true")
        gui.setAttribute("tls", "false")
        gui.setAttribute("debugging", "false")

        setOrCreateChildText(doc, gui, "address", "127.0.0.1:$guiPort")
        removeChildrenByTag(gui, "user")
        removeChildrenByTag(gui, "password")

        val apiKey =
            childText(gui, "apikey")?.trim()?.takeIf { it.isNotEmpty() }
                ?: generateApiKey().also { setOrCreateChildText(doc, gui, "apikey", it) }

        // 确保 Android 存储上所有已导入目录均开启 ignorePerms，避免 FUSE 权限报错
        val folders = root.getElementsByTagName("folder")
        for (i in 0 until folders.length) {
            val folderEl = folders.item(i) as? Element ?: continue
            folderEl.setAttribute("ignorePerms", "true")
        }

        writeXmlAtomically(doc, configFile)
        LogManager.logInfo(TAG, "已接管导入的 config.xml: gui=127.0.0.1:$guiPort, tls=false")
        return apiKey
    }

    private fun generateApiKey(): String =
        buildString(API_KEY_LENGTH) {
            repeat(API_KEY_LENGTH) {
                append(API_KEY_CHARS[secureRandom.nextInt(API_KEY_CHARS.length)])
            }
        }

    private fun parseXml(file: File): Document {
        val factory =
            DocumentBuilderFactory.newInstance().apply {
                isExpandEntityReferences = false
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
        return file.inputStream().use { factory.newDocumentBuilder().parse(it) }
    }

    private fun writeXmlAtomically(doc: Document, target: File) {
        val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            val transformer =
                TransformerFactory.newInstance().newTransformer().apply {
                    setOutputProperty(OutputKeys.ENCODING, "UTF-8")
                    setOutputProperty(OutputKeys.INDENT, "yes")
                }
            FileOutputStream(tmp).use { out ->
                transformer.transform(DOMSource(doc), StreamResult(out))
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            throw e
        }
    }

    private fun childText(parent: Element, tagName: String): String? {
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element && node.tagName == tagName) {
                return node.textContent
            }
        }
        return null
    }

    private fun setOrCreateChildText(doc: Document, parent: Element, tagName: String, value: String) {
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element && node.tagName == tagName) {
                node.textContent = value
                return
            }
        }
        val el = doc.createElement(tagName)
        el.textContent = value
        parent.appendChild(el)
    }

    private fun removeChildrenByTag(parent: Element, tagName: String) {
        val toRemove = mutableListOf<org.w3c.dom.Node>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element && node.tagName == tagName) {
                toRemove.add(node)
            }
        }
        toRemove.forEach { parent.removeChild(it) }
    }
}
