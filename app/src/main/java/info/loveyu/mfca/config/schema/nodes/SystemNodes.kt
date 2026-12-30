package info.loveyu.mfca.config.schema.nodes

import info.loveyu.mfca.config.schema.ObjectNodeBuilder
import info.loveyu.mfca.config.schema.ObjectNodeDef

object NetworkGroupsNode {
    fun ObjectNodeBuilder.networkGroups() {
        objectNode("networkGroups") {
            description = "WiFi 分组定义（可同时包含 ssid 与 bssid 列表，供 when/deny 的 wifiGroup=... 复用）"
            any("*") {
                description = "分组对象：{ ssid: [...], bssid: [...] }"
            }
        }
    }
}

object AppMatchProfilesNode {
    fun ObjectNodeBuilder.appMatchProfiles() {
        objectNode("appMatchProfiles") {
            description = "全局 m2m 分应用匹配方案定义（客户端可手动切换全局方案，并可按方案覆盖修改）"
            any("*") {
                description = "方案对象：{ mode: acceptAll|include|exclude, packages: [...] }"
            }
        }
    }
}

object M2mDnsNode {
    fun ObjectNodeBuilder.m2mDns() {
        objectList(
            "m2mDns",
            block = {
                description = "按网络条件生效的 m2m 域名固定 IP（hosts）与指定上游 DNS（nameserverPolicy）规则；m2m 未启用或未使用时自动忽略"
            },
        ) {
            string("name") {
                description = "可选规则名称，用于日志与 DNS 页面展示"
            }
            boolean("enabled") {
                description = "是否启用该条规则"
                default = true
            }
            string("when") {
                description = "生效网络条件（复用 wifiGroup/ssid/bssid/network/ipRanges 语法；留空表示全部网络生效）"
            }
            string("deny") {
                description = "禁用网络条件（命中时跳过该条规则）"
            }
            boolean("direct") {
                description = "是否为本条规则中的 hosts 与 nameserverPolicy 域名在 mihomo rules 顶部自动插入 DIRECT 直连规则"
                default = false
            }
            objectNode("hosts") {
                description = "域名固定 IP 映射（合并写入 mihomo 顶层 hosts 并强制 dns.use-hosts=true），值为单个 IP 字符串或 IP 列表"
                any("*") {
                    description = "单个 IP/域名字符串或字符串列表（支持精确域名与 *. / +. 通配符）"
                }
            }
            objectNode("nameserverPolicy") {
                description = "按域名指定上游 DNS（合并写入 mihomo dns.nameserver-policy），值为单个 DNS 地址字符串或列表"
                any("*") {
                    description = "单个 DNS 地址字符串或字符串列表（如 10.10.0.53、https://...、tls://...）"
                }
            }
        }
    }
}

object PluginNode {
    fun ObjectNodeBuilder.plugin() {
        objectNode("plugin") {
            description = "插件下载配置"
            string("udp2rawCore") { description = "udp2raw 核心插件下载地址" }
            string("m2mCore") { description = "m2m 核心插件下载地址" }
            string("cliCore") { description = "CLI 工具集核心插件下载地址（libcli_plugin.so）" }
            string("syncthingCore") { description = "Syncthing 核心插件下载地址（libsyncthing_plugin.so，独立进程 :syncthing）" }
            string("downloadProxy") { description = "下载代理（如 socks5://127.0.0.1:1080）" }
            objectList("input", block = { description = "Input SO 插件槽位安装列表（slot 0-9）" }) {
                int("slot") {
                    required()
                    range(0, 9)
                    description = "插件槽位编号 (0-9)"
                }
                string("url") {
                    required()
                    description = "SO 文件下载地址或本地路径（支持 https://、sdcard://、file://、.so/.gz/.zip）"
                }
                string("configUrl") {
                    description = "插件配置文件下载地址或本地路径（JSON/YAML，支持 https://、http://、sdcard://、file://、data://）"
                }
                objectNode("configHeaders") {
                    description = "拉取 configUrl 时的自定义 HTTP 请求头（如 Authorization）"
                    any("*") { description = "HTTP 请求头值" }
                }
            }
            objectList("output", block = { description = "Output SO 插件槽位安装列表（slot 0-9）" }) {
                int("slot") {
                    required()
                    range(0, 9)
                    description = "插件槽位编号 (0-9)"
                }
                string("url") {
                    required()
                    description = "SO 文件下载地址或本地路径（支持 https://、sdcard://、file://、.so/.gz/.zip）"
                }
                string("configUrl") {
                    description = "插件配置文件下载地址或本地路径（JSON/YAML，支持 https://、http://、sdcard://、file://、data://）"
                }
                objectNode("configHeaders") {
                    description = "拉取 configUrl 时的自定义 HTTP 请求头（如 Authorization）"
                    any("*") { description = "HTTP 请求头值" }
                }
            }
        }
    }
}

object SchedulerNode {
    fun ObjectNodeBuilder.scheduler() {
        objectNode("scheduler") {
            description = "Unified scheduler configuration"

            duration("tickInterval") {
                description = "Scheduler tick interval (minimum 20s enforced at runtime)"
                default = "40s"
            }
            duration("chargingTickInterval") {
                description = "Tick interval when charging (defaults to tickInterval if omitted)"
            }
            duration("wakeLockTimeout") {
                description = "Wake lock maximum hold duration"
                default = "1h"
            }
            duration("wifiLockTimeout") {
                description = "WiFi lock maximum hold duration"
                default = "1h"
            }
        }
    }
}

object GeoNode {
    fun ObjectNodeBuilder.geo() {
        objectNode("geo") {
            description = "Global geo data file download URLs"

            string("geoip") {
                description = "GeoIP database download URL"
                default = ""
            }
            string("geosite") {
                description = "GeoSite database download URL"
                default = ""
            }
            string("country") {
                description = "Country MMDB database download URL"
                default = ""
            }
            string("asn") {
                description = "ASN database download URL"
                default = ""
            }
        }
    }
}

object QuickSettingsNode {
    fun ObjectNodeBuilder.quickSettings() {
        objectNode("quickSettings") {
            description = "Foreground notification action buttons & quick settings"

            boolean("sendClipboard") {
                description = "Show send clipboard action button in foreground notification"
                default = true
            }
            boolean("sendImage") {
                description = "Show send latest image action button in foreground notification"
                default = true
            }
            boolean("status") {
                description = "Show status control action button in foreground notification"
                default = false
            }
            boolean("inputMethodSwitcher") {
                description = "Show input method switcher action button in foreground notification"
                default = false
            }
        }
    }
}

object ScriptsNode {
    fun ObjectNodeBuilder.scripts() {
        objectList("scripts", block = { description = "QuickJS 动态脚本与触发规则列表（可随主配置托管，支持 config 注入账号密码等参数）" }) {
            string("name") {
                required()
                description = "脚本唯一名称（仅允许字母、数字、下划线、短横线）"
            }
            boolean("enabled") {
                description = "是否启用该脚本自动触发"
                default = true
            }
            stringList("events") {
                description = "触发事件列表（如 wifi_captive_portal、wifi_available、wifi_validated、wifi_bssid_changed、wifi_lost；留空匹配全部）"
            }
            string("ssid") {
                description = "可选（兼容旧写法）：单个或逗号分隔的 WiFi SSID，推荐改用 ssids 或 wifiGroups"
            }
            stringList("ssids") {
                description = "可选：限定触发的 WiFi SSID 列表（支持精确匹配与 ~正则 前缀，留空不限）"
            }
            stringList("wifiGroups") {
                description = "可选：引用顶层 networkGroups 分组名列表（命中组内任一 ssid 或 bssid 即触发；与 ssids 同时配置时取并集）"
            }
            boolean("captivePortalOnly") {
                description = "是否仅在 Captive Portal 状态触发"
                default = false
            }
            duration("timeout") {
                description = "单次脚本执行超时时间（默认 10s，最大 60s）"
                default = "10s"
            }
            objectNode("config") {
                description = "可选：注入为 JS 全局变量 config 的任意配置对象（如 portalHost、username、password）"
                any("*") { description = "任意配置项" }
            }
            string("content") {
                description = "JavaScript 源码内容（与 contentUrl 二选一；非空时优先于 contentUrl）"
            }
            string("contentUrl") {
                description = "远端或本地脚本源码地址（支持 https://、http://、data://、sdcard://、file://，首次拉取后缓存到本地私有目录并按需手动刷新）"
            }
            objectNode("contentHeaders") {
                description = "拉取 contentUrl 时的自定义 HTTP 请求头（如 Authorization）"
                any("*") { description = "HTTP 请求头值" }
            }
            boolean("insecure") {
                description = "拉取远端脚本源码时是否跳过 SSL 证书校验（独立于全局配置下载开关，默认 false）"
                default = false
            }
        }
    }
}

object SyncthingNode {
    fun ObjectNodeBuilder.syncthing() {
        objectNode("syncthing") {
            description = "Syncthing 独立进程文件同步插件配置（通过 plugin.syncthingCore 下发 libsyncthing_plugin.so）"
            boolean("enabled") {
                description = "是否随 ForwardService 自动启停 Syncthing 服务"
                default = false
            }
            int("guiPort") {
                range(1024, 65535)
                description = "本地 Web GUI 与 REST API 监听端口（仅绑定 127.0.0.1）"
                default = 18384
            }
            string("when") {
                description = "允许运行的条件表达式（复用网络/WiFi分组/充电条件语法，不满足时自动停止进程）"
            }
            string("deny") {
                description = "禁止运行的条件表达式（命中时自动停止进程）"
            }
            boolean("localDiscovery") {
                description = "是否申请 WiFi MulticastLock 以支持 Android 11+ 局域网本地发现"
                default = true
            }
            string("proxy") {
                description = "可选代理目标配置（如 socks5://127.0.0.1:17890 或 \"m2m\" 自动跟随本机 m2m 代理）；仅作为代理配置，默认关闭，需在工具页手动开启或通过规则动作触发并持久化生效"
                default = ""
            }
            objectNode("env") {
                description = "自定义环境变量（传递给 Syncthing Go 运行时，可覆盖 GOGC/GOMEMLIMIT 或设置 ALL_PROXY_NO_FALLBACK、STTRACE 等）"
                any("*") { description = "环境变量值（标量自动转为字符串）" }
            }
        }
    }
}
