package info.loveyu.mfca.config

import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.schema.AppConfigSchema
import info.loveyu.mfca.config.schema.SchemaProcessor
import info.loveyu.mfca.config.schema.SchemaValidationException
import info.loveyu.mfca.util.LogManager
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.io.File

object ConfigLoader {

    private val loadSettings = LoadSettings.builder().build()

    fun loadConfig(yamlString: String): AppConfig {
        return try {
            // SnakeYAML Engine Load 实例持有非线程安全 BaseConstructor，每次解析新建实例
            val rawData =
                Load(loadSettings).loadFromString(yamlString) as? Map<String, Any>
                    ?: throw IllegalArgumentException("Invalid YAML format")

            val data =
                SchemaProcessor.process(AppConfigSchema.schema, rawData) { warning ->
                    LogManager.logWarn("ConfigSchema", warning.toString())
                }

            AppConfig(
                version = data["version"] as? String ?: "",
                networkGroups = parseNetworkGroups(data["networkGroups"]),
                appMatchProfiles = parseAppMatchProfiles(data["appMatchProfiles"]),
                m2mDns = parseM2mDns(data["m2mDns"]),
                plugin = parsePlugin(data["plugin"]),
                scheduler = parseScheduler(data["scheduler"]),
                geo = parseGeo(data["geo"]),
                links = parseLinks(data["links"]),
                inputs = InputConfigParser.parse(data["inputs"]),
                queues = parseQueues(data["queues"]),
                outputs = parseOutputs(data["outputs"]),
                calls = parseCalls(data["call"]),
                rules = parseRules(data["rules"]),
                deadLetter = parseDeadLetter(data["deadLetter"]),
                quickSettings = parseQuickSettings(data["quickSettings"]),
                scripts = parseScripts(data["scripts"]),
                syncthing = parseSyncthing(data["syncthing"]),
            )
        } catch (e: SchemaValidationException) {
            throw ConfigLoadException("Config schema validation failed: ${e.message}", e)
        } catch (e: Exception) {
            throw ConfigLoadException("Failed to parse config: ${e.message}", e)
        }
    }

    fun loadFromFile(path: String): AppConfig {
        val file = File(path)
        if (!file.exists()) {
            throw ConfigLoadException("Config file not found: $path")
        }
        return loadConfig(file.readText())
    }
}

class ConfigLoadException(message: String, cause: Throwable? = null) : Exception(message, cause)
