package info.loveyu.mfca.config.schema.nodes

import info.loveyu.mfca.config.schema.ListNodeDef
import info.loveyu.mfca.config.schema.ObjectNodeBuilder

object CallNodes {
    fun ObjectNodeBuilder.call(): ListNodeDef =
        objectList(
            "call",
            block = { description = "Named call resource definitions (callable from pipeline transform.call)" },
        ) {
            string("name") {
                required()
                description = "Unique call resource name referenced in pipeline transform.call"
            }
            enum("type", listOf("http", "shell")) {
                description = "Call resource type: http or shell"
                default = "http"
            }
            string("url") {
                description = "Target URL for http calls, supports format templates (e.g. '{args[0]}')"
            }
            string("method") {
                description = "HTTP method (type=http)"
                default = "POST"
            }
            objectNode("headers") {
                description = "HTTP request headers (type=http); values support format templates"
                any("*") { description = "Header value (supports format templates)" }
            }
            string("body") {
                description =
                    "Request body template (type=http); if omitted, current data is sent. Supports format templates."
            }
            enum("runtime", listOf("local", "termux")) {
                description = "Shell execution runtime (type=shell): local (/system/bin/sh) or termux (external plugin package)"
                default = "local"
            }
            string("command") {
                description = "Shell command or executable path (required for type=shell); supports format templates"
            }
            stringList("args") {
                description = "Optional command arguments passed safely as positional params (type=shell)"
            }
            string("workingDir") {
                description = "Working directory for shell execution (type=shell)"
            }
            string("stdin") {
                description = "Standard input template (type=shell); if omitted, current message data is piped to stdin"
            }
            objectNode("env") {
                description = "Extra environment variables passed safely to shell (type=shell); values support format templates"
                any("*") { description = "Environment variable value" }
            }
            boolean("background") {
                description = "Run Termux command in background without opening Termux UI (type=shell, runtime=termux)"
                default = true
            }
            string("response") {
                description =
                    "Response processing template; '{response}' is the raw response body. " +
                        "Can return string, map, or list. If result has 'data'/'headers' keys they " +
                        "override current pipeline variables."
            }
            duration("timeout") {
                description = "Request timeout"
                default = "15s"
            }
            objectNode("retry") {
                description = "Retry policy"

                int("maxAttempts") {
                    description = "Maximum number of attempts"
                    default = 3
                    min = 1
                }
                duration("interval") {
                    description = "Delay between retries"
                    default = "1s"
                }
            }
        }
}
