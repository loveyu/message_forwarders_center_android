package info.loveyu.mfca.config.schema.nodes

import info.loveyu.mfca.config.schema.ObjectNodeBuilder
import info.loveyu.mfca.config.schema.ObjectNodeDef

object InputNodes {
    fun ObjectNodeBuilder.inputs(): ObjectNodeDef =
        objectNode("inputs") {
            description = "Input source configurations"

            objectList(
                "http",
                block = { description = "HTTP server input sources" },
            ) {
                string("name") {
                    required()
                    description = "Unique input name referenced by rules"
                }
                string("dsn") {
                    required()
                    description =
                        "HTTP listen DSN: http://[user:pass@]host:port[?method=GET&token=xxx]"
                }
                stringList("paths") { description = "URL path filters (empty = all paths)" }
                string("linkId") { description = "Link to also publish received messages to" }
                string("when") { description = "Enable condition" }
                string("deny") { description = "Disable condition" }
                inputPluginsNode()
            }

            objectList(
                "link",
                block = {
                    description = "Link-based input sources (MQTT subscriber, WebSocket, TCP)"
                },
            ) {
                string("name") {
                    required()
                    description = "Unique input name referenced by rules"
                }
                stringList("linkId") {
                    required()
                    description = "Link ID(s) to subscribe from (string or list of strings)"
                }
                enum("role", listOf("consumer", "producer")) {
                    description = "Link role: consumer (subscribe) or producer (publish)"
                    default = "consumer"
                }
                string("topic") { description = "Topic to subscribe (MQTT)" }
                stringList("topics") { description = "Multiple topics to subscribe" }
                stringList("excludeTopics") { description = "Topics to exclude" }
                int("qos") {
                    description = "MQTT QoS level"
                    range(0, 2)
                }
                objectNode("replay") {
                    description = "Message replay configuration"

                    boolean("enabled") { default = false }
                    enum("provider", listOf("gotifyApi")) {
                        description = "Replay data provider"
                        default = "gotifyApi"
                    }
                    string("messageIdPath") {
                        description = "JSON path to the message ID field"
                        default = "id"
                    }
                    int("pageSize") {
                        description = "Messages per page when fetching"
                        default = 50
                    }
                    int("maxPages") {
                        description = "Maximum pages to fetch"
                        default = 20
                    }
                    int("maxMessages") {
                        description = "Maximum total messages to replay"
                        default = 500
                    }
                    boolean("persistState") {
                        description = "Persist last-seen message ID across restarts"
                        default = true
                    }
                    string("baseUrl") { description = "Provider base URL" }
                    string("token") { description = "Provider authentication token" }
                    int("applicationId") { description = "Provider application ID filter" }
                }
                string("when") { description = "Enable condition" }
                string("deny") { description = "Disable condition" }
                inputPluginsNode()
            }

            objectList(
                "m2m",
                block = { description = "m2m inputs backed by a remote m2m config and a m2m JNI plugin" },
            ) {
                string("name") {
                    required()
                    description = "Unique m2m candidate name"
                }
                string("configUrl") {
                    required()
                    description = "Remote m2m config URL"
                }
                duration("refreshInterval") {
                    description = "Auto-refresh interval for the config (e.g. '1h', '24h'); omit or set to '0' to disable"
                    default = "0"
                }
                boolean("enabled") {
                    description = "Whether this m2m candidate is enabled by default"
                    default = true
                }
                int("priority") {
                    description = "Auto-switch priority (higher value wins; ties keep config order)"
                    default = 0
                }
                boolean("insecure") {
                    description = "Skip TLS certificate verification for config download"
                    default = false
                }
                string("appMatchProfile") {
                    description = "Optional binding to a global appMatchProfiles entry; omit to follow the global selection"
                }
                enum("accessControlMode", listOf("acceptAll", "include", "exclude", "proxyOnly")) {
                    description = "Deprecated fallback app access control mode when appMatchProfiles is not configured"
                    default = "acceptAll"
                }
                stringList("packages") {
                    description = "Deprecated fallback package names when appMatchProfiles is not configured"
                }
                string("when") { description = "Enable condition" }
                string("deny") { description = "Disable condition" }
            }

            objectList(
                "udp2raw",
                block = { description = "udp2raw inputs – plugin loaded dynamically from internal storage" },
            ) {
                string("name") {
                    required()
                    description = "Unique udp2raw input name referenced by rules"
                }
                string("dsn") {
                    description =
                        "Connection DSN: udp2raw://[key@]remoteHost:remotePort?listen=localHost:localPort" +
                            "[&role=client|server][&rawMode=faketcp|udp|icmp]. " +
                            "role: client (default) or server. rawMode: faketcp (default), udp, icmp. " +
                            "Domain names in remoteHost are resolved to IP at every start. " +
                            "If both dsn and args are set, args take precedence."
                }
                stringList("args") {
                    description =
                        "Raw udp2raw command arguments. Overrides dsn when both are set. " +
                            "Example: ['-c', '-l0.0.0.0:4096', '-r127.0.0.1:53', '--raw-mode', 'faketcp']"
                }
                boolean("enabled") {
                    description = "Whether this udp2raw input is enabled"
                    default = true
                }
                string("when") { description = "Enable condition" }
                string("deny") { description = "Disable condition" }
            }

            objectList(
                "notification",
                block = { description = "System notification capture input via NotificationListenerService" },
            ) {
                string("name") {
                    required()
                    description = "Unique notification input name referenced by rules"
                }
                string("deviceName") { description = "Device name injected into captured notification JSON" }
                boolean("extractIcon") {
                    description = "Extract notification largeIcon / app icon as Base64 + MD5"
                    default = true
                }
                int("iconCornerRadius") {
                    description = "Icon rounded corner percentage (0-50)"
                    range(0, 50)
                    default = 20
                }
                int("historyLimit") {
                    description = "Maximum captured notifications retained in local SQLite history"
                    default = 500
                }
                boolean("includeSelf") {
                    description = "Include notifications posted by FlowGate itself"
                    default = false
                }
                boolean("excludeSelfNotifyOutput") {
                    description =
                        "Drop notifications posted by FlowGate NotifyOutput directly without recording in captured history or forwarding"
                    default = false
                }
                objectNode("iconUpload") {
                    description = "Optional remote icon upload configuration used by iconUpload enricher"
                    boolean("enabled") { default = true }
                    string("baseUrl") { required() }
                    string("token") { default = "" }
                    string("tag") { default = "phone-notify-icon" }
                    string("checkEndpoint") { default = "/tools/resource/check" }
                    string("uploadEndpoint") { default = "/tools/resource/upload-raw" }
                    string("headerAuthToken") { default = "x-auth-token" }
                    string("source") { default = "flowgate" }
                }
                objectList(
                    "ignoreFilter",
                    block = { description = "Notification ignore filter rules matched by appName + regex/text" },
                ) {
                    string("appName") {
                        required()
                        description = "Exact application display name to match"
                    }
                    stringList("regex") {
                        description = "Regex pattern(s) matching title or content (supports /pattern/flags or plain regex)"
                    }
                    stringList("text") {
                        description = "Case-insensitive substring(s) matching title or content"
                    }
                }
                objectNode("dedupFilter") {
                    description = "Time-window notification deduplication filter"
                    boolean("enabled") { default = false }
                    boolean("onlyApps") {
                        description = "Only deduplicate packages explicitly listed in apps"
                        default = false
                    }
                    enum("strategy", listOf("exact", "titleOnly", "contentOnly")) {
                        description = "Comparison strategy for duplicate notifications"
                        default = "exact"
                    }
                    any("timeWindow") {
                        description = "Deduplication window in seconds or duration string (e.g. 20 or 20s)"
                    }
                    objectList(
                        "apps",
                        block = { description = "Per-package deduplication overrides (trailing '.' matches prefix)" },
                    ) {
                        string("packageName") { required() }
                        enum("strategy", listOf("exact", "titleOnly", "contentOnly")) {}
                        any("timeWindow") {}
                    }
                }
                string("when") { description = "Enable condition" }
                string("deny") { description = "Disable condition" }
                inputPluginsNode()
            }

            objectList(
                "action",
                block = { description = "Manual quick-action input (foreground notification clipboard / latest image)" },
            ) {
                string("name") {
                    required()
                    description = "Unique action input name referenced by rules"
                }
                string("deviceName") { description = "Device name injected into action payload" }
                objectNode("relay") {
                    description = "Optional HTTP V2 relay config for clipboard payloads exceeding thresholdKb (default 50, max 256)"
                    int("thresholdKb") {
                        description = "Size threshold in KB above which payloads upload via HTTP center (1..256)"
                        range(1, 256)
                        default = 50
                    }
                    objectList(
                        "endpoints",
                        block = { description = "Network-scoped relay center endpoints matched in order via when/deny" },
                    ) {
                        string("url") {
                            required()
                            description = "Clipboard center HTTP base URL (e.g. http://10.11.11.8:17280)"
                        }
                        string("centerId") { default = "home" }
                        string("client") { description = "Client name used in /client/{client}/{msgId}; defaults to deviceName" }
                        string("token") { default = "" }
                        string("imageMsgId") { default = "clipboard-image" }
                        string("textMsgId") { default = "clipboard-text" }
                        enum("encoding", listOf("base64", "raw")) { default = "base64" }
                        string("when") { description = "Network enable condition for this endpoint" }
                        string("deny") { description = "Network disable condition for this endpoint" }
                    }
                }
                string("when") { description = "Enable condition" }
                string("deny") { description = "Disable condition" }
                inputPluginsNode()
            }

            objectList(
                "system",
                block = { description = "Native system event collector (SMS, calls, WiFi/BT network, WiFi scan, cell tower)" },
            ) {
                string("name") {
                    required()
                    description = "Unique system input name referenced by rules"
                }
                string("deviceName") { description = "Device name injected into emitted event JSON" }
                objectNode("sms") {
                    description = "SMS capture toggles"
                    boolean("received") { default = false }
                    boolean("sent") { default = false }
                }
                objectNode("call") {
                    description = "Phone call capture toggles"
                    boolean("incoming") { default = false }
                    boolean("outgoing") { default = false }
                }
                objectNode("network") {
                    description = "WiFi & Bluetooth state change toggles"
                    boolean("wifi") { default = false }
                    boolean("bluetooth") { default = false }
                }
                objectNode("wifiScan") {
                    description = "Periodic WiFi scan configuration"
                    boolean("enabled") { default = false }
                    duration("interval") { default = "5m" }
                }
                objectNode("cellTower") {
                    description = "Cell tower change listener configuration"
                    boolean("enabled") { default = false }
                    duration("minInterval") { default = "15s" }
                    int("minSignalDelta") { default = 5 }
                }
                string("when") { description = "Enable condition" }
                string("deny") { description = "Disable condition" }
                inputPluginsNode()
            }

            objectList(
                "appMonitor",
                block = {
                    description =
                        "Periodic app runtime health monitor with configurable background popups and rule events"
                },
            ) {
                string("name") {
                    required()
                    description = "Unique appMonitor input name referenced by rules"
                }
                string("deviceName") { description = "Device name injected into emitted event JSON" }
                boolean("enabled") {
                    description = "Whether this monitor input is enabled"
                    default = true
                }
                duration("checkInterval") {
                    description = "Default periodic check interval (minimum 10s, default 5m)"
                    default = "5m"
                }
                objectList(
                    "targets",
                    block = { description = "Monitored application targets" },
                ) {
                    string("id") { description = "Optional stable target ID (defaults to packageName or name)" }
                    string("name") {
                        required()
                        description = "Display name of the monitored app/service"
                    }
                    string("packageName") { description = "Android package name (optional if only probing file/TCP)" }
                    boolean("enabled") {
                        description = "Whether this target is active"
                        default = true
                    }
                    duration("checkInterval") {
                        description = "Optional per-target check interval override (minimum 10s)"
                    }
                    boolean("checkNotification") {
                        description = "Require an ongoing foreground notification from packageName"
                        default = true
                    }
                    string("filePathTemplate") {
                        description = "Optional file path template with date placeholders like {yyyyMMdd}"
                    }
                    any("maxFileAgeSeconds") {
                        description = "Max allowed file age in seconds or duration string (0 = existence check only)"
                    }
                    string("tcpHost") { description = "TCP probe host (default 127.0.0.1)" }
                    int("tcpPort") {
                        description = "TCP probe port (1-65535; 0 disables TCP probe)"
                        range(0, 65535)
                        default = 0
                    }
                    enum("emitEvent", listOf("onChange", "onError", "always", "never")) {
                        description = "When to emit events to rules pipeline"
                        default = "onChange"
                    }
                    int("failureThreshold") {
                        description =
                            "Consecutive abnormal checks required before alerting (1-20, default 1; uninstalled/disabled/force-stopped alert immediately)"
                        range(1, 20)
                        default = 1
                    }
                    boolean("notifyOnError") {
                        description =
                            "Post a non-intrusive status bar alert notification on abnormal/invalid targets and auto-clear on recovery"
                        default = true
                    }
                    objectNode("popup") {
                        description = "Background popup alert configuration"
                        boolean("enabled") {
                            description = "Enable background popup for this target"
                            default = true
                        }
                        enum("mode", listOf("onError", "periodic")) {
                            description =
                                "onError: popup immediately on error and repeat every repeatInterval; " +
                                    "periodic: popup every repeatInterval with online or warning copy"
                            default = "onError"
                        }
                        duration("repeatInterval") {
                            description = "Popup repeat/periodic interval (minimum 1m, default 10m)"
                            default = "10m"
                        }
                        boolean("notifyOnRecover") {
                            description = "In onError mode, show one online popup when recovered to healthy"
                            default = false
                        }
                        duration("snoozeDuration") {
                            description = "Mute duration when user taps the snooze button (minimum 1m, default 30m)"
                            default = "30m"
                        }
                        boolean("showOpenApp") {
                            description = "Show launch-app button when packageName is configured"
                            default = true
                        }
                        boolean("showRecheck") {
                            description = "Show immediate recheck button"
                            default = true
                        }
                        boolean("showSnooze") {
                            description = "Show snooze/mute button"
                            default = true
                        }
                        string("openAppLabel") { description = "Custom label for open-app button" }
                        string("recheckLabel") { description = "Custom label for recheck button" }
                        string("snoozeLabel") {
                            description = "Custom label for snooze button (supports {snoozeMinutes})"
                        }
                        string("dismissLabel") { description = "Custom label for dismiss button" }
                        string("onlineTitle") { description = "Online/recovery popup title template" }
                        string("onlineMessage") { description = "Online/recovery popup body template" }
                        string("warningTitle") { description = "Warning popup title template" }
                        string("warningMessage") { description = "Warning popup body template" }
                        objectList(
                            "fields",
                            block = { description = "Custom key/value detail rows rendered in the popup card" },
                        ) {
                            string("key") {
                                required()
                                description = "Row label"
                            }
                            string("value") {
                                required()
                                description = "Row value template"
                            }
                        }
                    }
                }
                string("when") { description = "Enable condition" }
                string("deny") { description = "Disable condition" }
                inputPluginsNode()
            }
        }

    internal fun ObjectNodeBuilder.inputPluginsNode() {
        objectNode("plugins") {
            description = "Input SO plugin interception configuration"
            boolean("enabled") { default = true }
            objectNode("front") {
                description = "Front interception (before message enters RuleEngine)"
                enum("mode", listOf("serial", "parallel")) { default = "serial" }
                any("slots") { description = "List of slot indices (0-9)" }
            }
            objectNode("rear") {
                description = "Rear interception (HTTP response modification)"
                enum("mode", listOf("serial", "parallel")) { default = "serial" }
                any("slots") { description = "List of slot indices (0-9)" }
            }
        }
    }
}
