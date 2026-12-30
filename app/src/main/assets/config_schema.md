# Config Schema Reference

| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `version` | string |  | `` | Config version identifier |
| `networkGroups` | object |  |  | WiFi 分组定义（可同时包含 ssid 与 bssid 列表，供 when/deny 的 wifiGroup=... 复用） |
| `appMatchProfiles` | object |  |  | 全局 m2m 分应用匹配方案定义（客户端可手动切换全局方案，并可按方案覆盖修改） |
| `m2mDns` | list[object] |  |  | 按网络条件生效的 m2m 域名固定 IP（hosts）与指定上游 DNS（nameserverPolicy）规则；m2m 未启用或未使用时自动忽略 |
| `plugin` | object |  |  | 插件下载配置 |
| `scheduler` | object |  |  | Unified scheduler configuration |
| `geo` | object |  |  | Global geo data file download URLs |
| `links` | list[object] |  |  | Link (connection pool) configurations |
| `inputs` | object |  |  | Input source configurations |
| `queues` | object |  |  | Queue system configuration |
| `outputs` | object |  |  | Output sink configurations |
| `call` | list[object] |  |  | Named call resource definitions (callable from pipeline transform.call) |
| `rules` | list[object] |  |  | Message forwarding rules |
| `deadLetter` | object |  |  | Dead-letter handling for messages that exhausted all retries |
| `quickSettings` | object |  |  | Foreground notification action buttons & quick settings |
| `scripts` | list[object] |  |  | QuickJS 动态脚本与触发规则列表（可随主配置托管，支持 config 注入账号密码等参数） |
| `syncthing` | object |  |  | Syncthing 独立进程文件同步插件配置（通过 plugin.syncthingCore 下发 libsyncthing_plugin.so） |

## `networkGroups`

WiFi 分组定义（可同时包含 ssid 与 bssid 列表，供 when/deny 的 wifiGroup=... 复用）

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | 分组对象：{ ssid: [...], bssid: [...] } |

## `appMatchProfiles`

全局 m2m 分应用匹配方案定义（客户端可手动切换全局方案，并可按方案覆盖修改）

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | 方案对象：{ mode: acceptAll\|include\|exclude, packages: [...] } |

## `m2mDns`

按网络条件生效的 m2m 域名固定 IP（hosts）与指定上游 DNS（nameserverPolicy）规则；m2m 未启用或未使用时自动忽略

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string |  |  | 可选规则名称，用于日志与 DNS 页面展示 |
| `enabled` | boolean |  | `true` | 是否启用该条规则 |
| `when` | string |  |  | 生效网络条件（复用 wifiGroup/ssid/bssid/network/ipRanges 语法；留空表示全部网络生效） |
| `deny` | string |  |  | 禁用网络条件（命中时跳过该条规则） |
| `direct` | boolean |  | `false` | 是否为本条规则中的 hosts 与 nameserverPolicy 域名在 mihomo rules 顶部自动插入 DIRECT 直连规则 |
| `hosts` | object |  |  | 域名固定 IP 映射（合并写入 mihomo 顶层 hosts 并强制 dns.use-hosts=true），值为单个 IP 字符串或 IP 列表 |
| `nameserverPolicy` | object |  |  | 按域名指定上游 DNS（合并写入 mihomo dns.nameserver-policy），值为单个 DNS 地址字符串或列表 |

### `hosts`

域名固定 IP 映射（合并写入 mihomo 顶层 hosts 并强制 dns.use-hosts=true），值为单个 IP 字符串或 IP 列表

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | 单个 IP/域名字符串或字符串列表（支持精确域名与 *. / +. 通配符） |

### `nameserverPolicy`

按域名指定上游 DNS（合并写入 mihomo dns.nameserver-policy），值为单个 DNS 地址字符串或列表

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | 单个 DNS 地址字符串或字符串列表（如 10.10.0.53、https://...、tls://...） |

## `plugin`

插件下载配置

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `udp2rawCore` | string |  |  | udp2raw 核心插件下载地址 |
| `m2mCore` | string |  |  | m2m 核心插件下载地址 |
| `cliCore` | string |  |  | CLI 工具集核心插件下载地址（libcli_plugin.so） |
| `syncthingCore` | string |  |  | Syncthing 核心插件下载地址（libsyncthing_plugin.so，独立进程 :syncthing） |
| `downloadProxy` | string |  |  | 下载代理（如 socks5://127.0.0.1:1080） |
| `input` | list[object] |  |  | Input SO 插件槽位安装列表（slot 0-9） |
| `output` | list[object] |  |  | Output SO 插件槽位安装列表（slot 0-9） |

### `input`

Input SO 插件槽位安装列表（slot 0-9）

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `slot` | int | ✓ |  | 插件槽位编号 (0-9) _(0–9)_ |
| `url` | string | ✓ |  | SO 文件下载地址或本地路径（支持 https://、sdcard://、file://、.so/.gz/.zip） |
| `configUrl` | string |  |  | 插件配置文件下载地址或本地路径（JSON/YAML，支持 https://、http://、sdcard://、file://、data://） |
| `configHeaders` | object |  |  | 拉取 configUrl 时的自定义 HTTP 请求头（如 Authorization） |

#### `configHeaders`

拉取 configUrl 时的自定义 HTTP 请求头（如 Authorization）

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | HTTP 请求头值 |

### `output`

Output SO 插件槽位安装列表（slot 0-9）

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `slot` | int | ✓ |  | 插件槽位编号 (0-9) _(0–9)_ |
| `url` | string | ✓ |  | SO 文件下载地址或本地路径（支持 https://、sdcard://、file://、.so/.gz/.zip） |
| `configUrl` | string |  |  | 插件配置文件下载地址或本地路径（JSON/YAML，支持 https://、http://、sdcard://、file://、data://） |
| `configHeaders` | object |  |  | 拉取 configUrl 时的自定义 HTTP 请求头（如 Authorization） |

#### `configHeaders`

拉取 configUrl 时的自定义 HTTP 请求头（如 Authorization）

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | HTTP 请求头值 |

## `scheduler`

Unified scheduler configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `tickInterval` | duration |  | `40s` | Scheduler tick interval (minimum 20s enforced at runtime) |
| `chargingTickInterval` | duration |  |  | Tick interval when charging (defaults to tickInterval if omitted) |
| `wakeLockTimeout` | duration |  | `1h` | Wake lock maximum hold duration |
| `wifiLockTimeout` | duration |  | `1h` | WiFi lock maximum hold duration |

## `geo`

Global geo data file download URLs

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `geoip` | string |  | `` | GeoIP database download URL |
| `geosite` | string |  | `` | GeoSite database download URL |
| `country` | string |  | `` | Country MMDB database download URL |
| `asn` | string |  | `` | ASN database download URL |

## `links`

Link (connection pool) configurations

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `id` | string | ✓ |  | Unique link identifier referenced by inputs and outputs |
| `dsn` | string |  |  | Connection string: protocol://[user:pass@]host:port[?params]. Protocol determines link type: mqtt[s]:// \| ws[s]:// \| tcp[s]:// \| http[s]:// |
| `clientId` | string |  |  | Client identifier (MQTT) |
| `host` | string |  |  | Host override when not using dsn |
| `port` | int |  |  | Port override when not using dsn _(1–65535)_ |
| `reconnect` | object |  |  | Reconnection policy |
| `tls` | object |  |  | TLS configuration |
| `when` | string |  |  | Enable condition (e.g. network=wifi,ssid=MyWiFi) |
| `deny` | string |  |  | Disable condition (e.g. network=mobile) |

### `reconnect`

Reconnection policy

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `interval` | duration |  | `10s` | Initial reconnect interval |
| `maxInterval` | duration |  | `60s` | Maximum reconnect interval |

### `tls`

TLS configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `ca` | string |  |  | CA certificate path |
| `cert` | string |  |  | Client certificate path |
| `key` | string |  |  | Client private key path |
| `insecure` | boolean |  | `false` | Skip TLS certificate verification |

## `inputs`

Input source configurations

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `http` | list[object] |  |  | HTTP server input sources |
| `link` | list[object] |  |  | Link-based input sources (MQTT subscriber, WebSocket, TCP) |
| `m2m` | list[object] |  |  | m2m inputs backed by a remote m2m config and a m2m JNI plugin |
| `udp2raw` | list[object] |  |  | udp2raw inputs – plugin loaded dynamically from internal storage |
| `notification` | list[object] |  |  | System notification capture input via NotificationListenerService |
| `action` | list[object] |  |  | Manual quick-action input (foreground notification clipboard / latest image) |
| `system` | list[object] |  |  | Native system event collector (SMS, calls, WiFi/BT network, WiFi scan, cell tower) |
| `appMonitor` | list[object] |  |  | Periodic app runtime health monitor with configurable background popups and rule events |

### `http`

HTTP server input sources

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique input name referenced by rules |
| `dsn` | string | ✓ |  | HTTP listen DSN: http://[user:pass@]host:port[?method=GET&token=xxx] |
| `paths` | list[string] |  |  | URL path filters (empty = all paths) |
| `linkId` | string |  |  | Link to also publish received messages to |
| `when` | string |  |  | Enable condition |
| `deny` | string |  |  | Disable condition |
| `plugins` | object |  |  | Input SO plugin interception configuration |

#### `plugins`

Input SO plugin interception configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `front` | object |  |  | Front interception (before message enters RuleEngine) |
| `rear` | object |  |  | Rear interception (HTTP response modification) |

##### `front`

Front interception (before message enters RuleEngine)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

##### `rear`

Rear interception (HTTP response modification)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

### `link`

Link-based input sources (MQTT subscriber, WebSocket, TCP)

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique input name referenced by rules |
| `linkId` | list[string] | ✓ |  | Link ID(s) to subscribe from (string or list of strings) |
| `role` | enum |  | `consumer` | Link role: consumer (subscribe) or producer (publish) `consumer` / `producer` |
| `topic` | string |  |  | Topic to subscribe (MQTT) |
| `topics` | list[string] |  |  | Multiple topics to subscribe |
| `excludeTopics` | list[string] |  |  | Topics to exclude |
| `qos` | int |  |  | MQTT QoS level _(0–2)_ |
| `replay` | object |  |  | Message replay configuration |
| `when` | string |  |  | Enable condition |
| `deny` | string |  |  | Disable condition |
| `plugins` | object |  |  | Input SO plugin interception configuration |

#### `replay`

Message replay configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `false` |  |
| `provider` | enum |  | `gotifyApi` | Replay data provider `gotifyApi` |
| `messageIdPath` | string |  | `id` | JSON path to the message ID field |
| `pageSize` | int |  | `50` | Messages per page when fetching |
| `maxPages` | int |  | `20` | Maximum pages to fetch |
| `maxMessages` | int |  | `500` | Maximum total messages to replay |
| `persistState` | boolean |  | `true` | Persist last-seen message ID across restarts |
| `baseUrl` | string |  |  | Provider base URL |
| `token` | string |  |  | Provider authentication token |
| `applicationId` | int |  |  | Provider application ID filter |

#### `plugins`

Input SO plugin interception configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `front` | object |  |  | Front interception (before message enters RuleEngine) |
| `rear` | object |  |  | Rear interception (HTTP response modification) |

##### `front`

Front interception (before message enters RuleEngine)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

##### `rear`

Rear interception (HTTP response modification)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

### `m2m`

m2m inputs backed by a remote m2m config and a m2m JNI plugin

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique m2m candidate name |
| `configUrl` | string | ✓ |  | Remote m2m config URL |
| `refreshInterval` | duration |  | `0` | Auto-refresh interval for the config (e.g. '1h', '24h'); omit or set to '0' to disable |
| `enabled` | boolean |  | `true` | Whether this m2m candidate is enabled by default |
| `priority` | int |  | `0` | Auto-switch priority (higher value wins; ties keep config order) |
| `insecure` | boolean |  | `false` | Skip TLS certificate verification for config download |
| `appMatchProfile` | string |  |  | Optional binding to a global appMatchProfiles entry; omit to follow the global selection |
| `accessControlMode` | enum |  | `acceptAll` | Deprecated fallback app access control mode when appMatchProfiles is not configured `acceptAll` / `include` / `exclude` / `proxyOnly` |
| `packages` | list[string] |  |  | Deprecated fallback package names when appMatchProfiles is not configured |
| `when` | string |  |  | Enable condition |
| `deny` | string |  |  | Disable condition |

### `udp2raw`

udp2raw inputs – plugin loaded dynamically from internal storage

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique udp2raw input name referenced by rules |
| `dsn` | string |  |  | Connection DSN: udp2raw://[key@]remoteHost:remotePort?listen=localHost:localPort[&role=client\|server][&rawMode=faketcp\|udp\|icmp]. role: client (default) or server. rawMode: faketcp (default), udp, icmp. Domain names in remoteHost are resolved to IP at every start. If both dsn and args are set, args take precedence. |
| `args` | list[string] |  |  | Raw udp2raw command arguments. Overrides dsn when both are set. Example: ['-c', '-l0.0.0.0:4096', '-r127.0.0.1:53', '--raw-mode', 'faketcp'] |
| `enabled` | boolean |  | `true` | Whether this udp2raw input is enabled |
| `when` | string |  |  | Enable condition |
| `deny` | string |  |  | Disable condition |

### `notification`

System notification capture input via NotificationListenerService

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique notification input name referenced by rules |
| `deviceName` | string |  |  | Device name injected into captured notification JSON |
| `extractIcon` | boolean |  | `true` | Extract notification largeIcon / app icon as Base64 + MD5 |
| `iconCornerRadius` | int |  | `20` | Icon rounded corner percentage (0-50) _(0–50)_ |
| `historyLimit` | int |  | `500` | Maximum captured notifications retained in local SQLite history |
| `includeSelf` | boolean |  | `false` | Include notifications posted by FlowGate itself |
| `excludeSelfNotifyOutput` | boolean |  | `false` | Drop notifications posted by FlowGate NotifyOutput directly without recording in captured history or forwarding |
| `iconUpload` | object |  |  | Optional remote icon upload configuration used by iconUpload enricher |
| `ignoreFilter` | list[object] |  |  | Notification ignore filter rules matched by appName + regex/text |
| `dedupFilter` | object |  |  | Time-window notification deduplication filter |
| `when` | string |  |  | Enable condition |
| `deny` | string |  |  | Disable condition |
| `plugins` | object |  |  | Input SO plugin interception configuration |

#### `iconUpload`

Optional remote icon upload configuration used by iconUpload enricher

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `baseUrl` | string | ✓ |  |  |
| `token` | string |  | `` |  |
| `tag` | string |  | `phone-notify-icon` |  |
| `checkEndpoint` | string |  | `/tools/resource/check` |  |
| `uploadEndpoint` | string |  | `/tools/resource/upload-raw` |  |
| `headerAuthToken` | string |  | `x-auth-token` |  |
| `source` | string |  | `flowgate` |  |

#### `ignoreFilter`

Notification ignore filter rules matched by appName + regex/text

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `appName` | string | ✓ |  | Exact application display name to match |
| `regex` | list[string] |  |  | Regex pattern(s) matching title or content (supports /pattern/flags or plain regex) |
| `text` | list[string] |  |  | Case-insensitive substring(s) matching title or content |

#### `dedupFilter`

Time-window notification deduplication filter

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `false` |  |
| `onlyApps` | boolean |  | `false` | Only deduplicate packages explicitly listed in apps |
| `strategy` | enum |  | `exact` | Comparison strategy for duplicate notifications `exact` / `titleOnly` / `contentOnly` |
| `timeWindow` | any |  |  | Deduplication window in seconds or duration string (e.g. 20 or 20s) |
| `apps` | list[object] |  |  | Per-package deduplication overrides (trailing '.' matches prefix) |

##### `apps`

Per-package deduplication overrides (trailing '.' matches prefix)

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `packageName` | string | ✓ |  |  |
| `strategy` | enum |  |  | `exact` / `titleOnly` / `contentOnly` |
| `timeWindow` | any |  |  |  |

#### `plugins`

Input SO plugin interception configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `front` | object |  |  | Front interception (before message enters RuleEngine) |
| `rear` | object |  |  | Rear interception (HTTP response modification) |

##### `front`

Front interception (before message enters RuleEngine)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

##### `rear`

Rear interception (HTTP response modification)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

### `action`

Manual quick-action input (foreground notification clipboard / latest image)

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique action input name referenced by rules |
| `deviceName` | string |  |  | Device name injected into action payload |
| `relay` | object |  |  | Optional HTTP V2 relay config for clipboard payloads exceeding thresholdKb (default 50, max 256) |
| `when` | string |  |  | Enable condition |
| `deny` | string |  |  | Disable condition |
| `plugins` | object |  |  | Input SO plugin interception configuration |

#### `relay`

Optional HTTP V2 relay config for clipboard payloads exceeding thresholdKb (default 50, max 256)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `thresholdKb` | int |  | `50` | Size threshold in KB above which payloads upload via HTTP center (1..256) _(1–256)_ |
| `endpoints` | list[object] |  |  | Network-scoped relay center endpoints matched in order via when/deny |

##### `endpoints`

Network-scoped relay center endpoints matched in order via when/deny

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `url` | string | ✓ |  | Clipboard center HTTP base URL (e.g. http://10.11.11.8:17280) |
| `centerId` | string |  | `home` |  |
| `client` | string |  |  | Client name used in /client/{client}/{msgId}; defaults to deviceName |
| `token` | string |  | `` |  |
| `imageMsgId` | string |  | `clipboard-image` |  |
| `textMsgId` | string |  | `clipboard-text` |  |
| `encoding` | enum |  | `base64` | `base64` / `raw` |
| `when` | string |  |  | Network enable condition for this endpoint |
| `deny` | string |  |  | Network disable condition for this endpoint |

#### `plugins`

Input SO plugin interception configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `front` | object |  |  | Front interception (before message enters RuleEngine) |
| `rear` | object |  |  | Rear interception (HTTP response modification) |

##### `front`

Front interception (before message enters RuleEngine)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

##### `rear`

Rear interception (HTTP response modification)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

### `system`

Native system event collector (SMS, calls, WiFi/BT network, WiFi scan, cell tower)

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique system input name referenced by rules |
| `deviceName` | string |  |  | Device name injected into emitted event JSON |
| `sms` | object |  |  | SMS capture toggles |
| `call` | object |  |  | Phone call capture toggles |
| `network` | object |  |  | WiFi & Bluetooth state change toggles |
| `wifiScan` | object |  |  | Periodic WiFi scan configuration |
| `cellTower` | object |  |  | Cell tower change listener configuration |
| `when` | string |  |  | Enable condition |
| `deny` | string |  |  | Disable condition |
| `plugins` | object |  |  | Input SO plugin interception configuration |

#### `sms`

SMS capture toggles

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `received` | boolean |  | `false` |  |
| `sent` | boolean |  | `false` |  |

#### `call`

Phone call capture toggles

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `incoming` | boolean |  | `false` |  |
| `outgoing` | boolean |  | `false` |  |

#### `network`

WiFi & Bluetooth state change toggles

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `wifi` | boolean |  | `false` |  |
| `bluetooth` | boolean |  | `false` |  |

#### `wifiScan`

Periodic WiFi scan configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `false` |  |
| `interval` | duration |  | `5m` |  |

#### `cellTower`

Cell tower change listener configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `false` |  |
| `minInterval` | duration |  | `15s` |  |
| `minSignalDelta` | int |  | `5` |  |

#### `plugins`

Input SO plugin interception configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `front` | object |  |  | Front interception (before message enters RuleEngine) |
| `rear` | object |  |  | Rear interception (HTTP response modification) |

##### `front`

Front interception (before message enters RuleEngine)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

##### `rear`

Rear interception (HTTP response modification)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

### `appMonitor`

Periodic app runtime health monitor with configurable background popups and rule events

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique appMonitor input name referenced by rules |
| `deviceName` | string |  |  | Device name injected into emitted event JSON |
| `enabled` | boolean |  | `true` | Whether this monitor input is enabled |
| `checkInterval` | duration |  | `5m` | Default periodic check interval (minimum 10s, default 5m) |
| `targets` | list[object] |  |  | Monitored application targets |
| `when` | string |  |  | Enable condition |
| `deny` | string |  |  | Disable condition |
| `plugins` | object |  |  | Input SO plugin interception configuration |

#### `targets`

Monitored application targets

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `id` | string |  |  | Optional stable target ID (defaults to packageName or name) |
| `name` | string | ✓ |  | Display name of the monitored app/service |
| `packageName` | string |  |  | Android package name (optional if only probing file/TCP) |
| `enabled` | boolean |  | `true` | Whether this target is active |
| `checkInterval` | duration |  |  | Optional per-target check interval override (minimum 10s) |
| `checkNotification` | boolean |  | `true` | Require an ongoing foreground notification from packageName |
| `filePathTemplate` | string |  |  | Optional file path template with date placeholders like {yyyyMMdd} |
| `maxFileAgeSeconds` | any |  |  | Max allowed file age in seconds or duration string (0 = existence check only) |
| `tcpHost` | string |  |  | TCP probe host (default 127.0.0.1) |
| `tcpPort` | int |  | `0` | TCP probe port (1-65535; 0 disables TCP probe) _(0–65535)_ |
| `emitEvent` | enum |  | `onChange` | When to emit events to rules pipeline `onChange` / `onError` / `always` / `never` |
| `failureThreshold` | int |  | `1` | Consecutive abnormal checks required before alerting (1-20, default 1; uninstalled/disabled/force-stopped alert immediately) _(1–20)_ |
| `notifyOnError` | boolean |  | `true` | Post a non-intrusive status bar alert notification on abnormal/invalid targets and auto-clear on recovery |
| `popup` | object |  |  | Background popup alert configuration |

##### `popup`

Background popup alert configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` | Enable background popup for this target |
| `mode` | enum |  | `onError` | onError: popup immediately on error and repeat every repeatInterval; periodic: popup every repeatInterval with online or warning copy `onError` / `periodic` |
| `repeatInterval` | duration |  | `10m` | Popup repeat/periodic interval (minimum 1m, default 10m) |
| `notifyOnRecover` | boolean |  | `false` | In onError mode, show one online popup when recovered to healthy |
| `snoozeDuration` | duration |  | `30m` | Mute duration when user taps the snooze button (minimum 1m, default 30m) |
| `showOpenApp` | boolean |  | `true` | Show launch-app button when packageName is configured |
| `showRecheck` | boolean |  | `true` | Show immediate recheck button |
| `showSnooze` | boolean |  | `true` | Show snooze/mute button |
| `openAppLabel` | string |  |  | Custom label for open-app button |
| `recheckLabel` | string |  |  | Custom label for recheck button |
| `snoozeLabel` | string |  |  | Custom label for snooze button (supports {snoozeMinutes}) |
| `dismissLabel` | string |  |  | Custom label for dismiss button |
| `onlineTitle` | string |  |  | Online/recovery popup title template |
| `onlineMessage` | string |  |  | Online/recovery popup body template |
| `warningTitle` | string |  |  | Warning popup title template |
| `warningMessage` | string |  |  | Warning popup body template |
| `fields` | list[object] |  |  | Custom key/value detail rows rendered in the popup card |

###### `fields`

Custom key/value detail rows rendered in the popup card

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `key` | string | ✓ |  | Row label |
| `value` | string | ✓ |  | Row value template |

#### `plugins`

Input SO plugin interception configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `front` | object |  |  | Front interception (before message enters RuleEngine) |
| `rear` | object |  |  | Rear interception (HTTP response modification) |

##### `front`

Front interception (before message enters RuleEngine)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

##### `rear`

Rear interception (HTTP response modification)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

## `queues`

Queue system configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `memory` | map[object] |  |  |  |
| `sqlite` | map[object] |  |  |  |

### `memory`

- **Type**: map[object]


*每个命名实例的属性如下：*

| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `capacity` | int |  | `1000` | Maximum queue capacity |
| `workers` | int |  | `1` | Number of consumer coroutines |
| `overflow` | enum |  | `dropOldest` | Overflow strategy when queue is full `dropOldest` / `dropNew` / `block` |
| `retryInterval` | duration |  | `5s` | Initial retry delay on consumer failure |
| `maxRetry` | int |  | `10` | Maximum delivery attempts before dead-lettering |
| `backoff` | object |  |  | Retry backoff configuration |

#### `backoff`

Retry backoff configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `type` | enum |  | `exponential` | Backoff calculation strategy `exponential` / `linear` |
| `initial` | duration |  | `2s` | Initial backoff duration |
| `max` | duration |  | `5m` | Maximum backoff duration |

### `sqlite`

- **Type**: map[object]


*每个命名实例的属性如下：*

| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `path` | string | ✓ |  | Database path. Protocols: data:// \| sdcard:// \| file:// \| cache:// |
| `batchSize` | int |  | `20` | Messages to dequeue per tick |
| `retryInterval` | duration |  | `5s` | Minimum interval between retry attempts |
| `maxRetry` | int |  | `10` | Maximum delivery attempts before dead-lettering |
| `backoff` | object |  |  | Retry backoff configuration |
| `cleanup` | object |  |  | Completed-message cleanup policy |

#### `backoff`

Retry backoff configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `type` | enum |  | `exponential` | Backoff calculation strategy `exponential` / `linear` |
| `initial` | duration |  | `2s` | Initial backoff duration |
| `max` | duration |  | `5m` | Maximum backoff duration |

#### `cleanup`

Completed-message cleanup policy

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `maxAge` | duration |  | `7d` | Retain completed messages for this duration |

## `outputs`

Output sink configurations

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `http` | list[object] |  |  | HTTP output sinks |
| `link` | list[object] |  |  | Link output sinks (MQTT publish, WebSocket send, TCP send) |
| `internal` | list[object] |  |  | Internal output sinks (clipboard, file, broadcast, notify) |

### `http`

HTTP output sinks

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique output name referenced by rules |
| `url` | string | ✓ |  | Target HTTP URL |
| `method` | string |  | `POST` | HTTP method |
| `headers` | any |  |  | Additional HTTP request headers; values support template variables |
| `body` | string |  |  | Request body template (defaults to message data) |
| `timeout` | duration |  | `5s` | Request timeout |
| `retry` | object |  |  | Retry policy on transient failure |
| `onFailureQueue` | object |  |  | Queue to enqueue message after all retries are exhausted (for async retry) |
| `queue` | object |  |  | Queue reference for async delivery |
| `format` | any |  |  | Output format: string template or list of format steps |
| `successExpr` | string |  |  | Optional response body filter expression (e.g. 'data.code == 0'); if evaluated to false, delivery fails and triggers retry/queue |
| `when` | string |  |  | Enable condition (e.g. network=wifi&ssid=MyWiFi) |
| `deny` | string |  |  | Disable condition (e.g. network=mobile) |
| `plugins` | object |  |  | Output SO plugin interception configuration |

#### `retry`

Retry policy on transient failure

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `maxAttempts` | int |  | `1` | Maximum delivery attempts |
| `interval` | duration |  | `1s` | Interval between retry attempts |

#### `onFailureQueue`

Queue to enqueue message after all retries are exhausted (for async retry)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Queue name as defined in queues section |
| `delay` | duration |  | `0s` | Enqueue delay before the message becomes eligible for retry |

#### `queue`

Queue reference for async delivery

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Queue name as defined in queues section |
| `delay` | duration |  | `0s` | Enqueue delay before the message is first processed |

#### `plugins`

Output SO plugin interception configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `front` | object |  |  | Front interception (before output sends data) |

##### `front`

Front interception (before output sends data)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

### `link`

Link output sinks (MQTT publish, WebSocket send, TCP send)

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique output name referenced by rules |
| `linkId` | list[string] | ✓ |  | Target link ID(s) — single string or list for fan-out to multiple links |
| `role` | enum |  | `producer` | Link role `consumer` / `producer` |
| `topic` | string |  |  | Target topic (MQTT) |
| `qos` | int |  |  | MQTT QoS level _(0–2)_ |
| `retain` | boolean |  | `false` | MQTT retain flag |
| `retry` | object |  |  |  |
| `onFailureQueue` | object |  |  | Queue to enqueue message after all retries are exhausted (for async retry) |
| `queue` | object |  |  |  |
| `when` | string |  |  | Enable condition |
| `deny` | string |  |  | Disable condition |
| `format` | any |  |  | Output format: string template or list of format steps |
| `plugins` | object |  |  | Output SO plugin interception configuration |

#### `retry`

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `maxAttempts` | int |  | `1` |  |
| `interval` | duration |  | `1s` |  |

#### `onFailureQueue`

Queue to enqueue message after all retries are exhausted (for async retry)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  |  |
| `delay` | duration |  | `0s` | Enqueue delay before the message becomes eligible for retry |

#### `queue`

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  |  |
| `delay` | duration |  | `0s` | Enqueue delay before the message is first processed |

#### `plugins`

Output SO plugin interception configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `front` | object |  |  | Front interception (before output sends data) |

##### `front`

Front interception (before output sends data)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

### `internal`

Internal output sinks (clipboard, file, broadcast, notify)

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique output name referenced by rules |
| `type` | enum | ✓ |  | Internal output type `clipboard` / `file` / `broadcast` / `notify` / `clipboardHistory` / `shell` / `syncthing` |
| `basePath` | string |  |  | Base path for file output |
| `fileName` | string |  |  | File name template for file output |
| `channel` | string |  |  | Notification channel ID or broadcast channel |
| `options` | any |  |  | Type-specific options (file: append; notify: title/popup/persistent; broadcast: mode=explicit, action, package, receiver, extras; shell: runtime=local\|termux, command, args, workingDir, timeout, env, passDataAsStdin, background; syncthing: action=proxyEnable\|proxyDisable\|proxyToggle\|start\|stop\|restart, debounceMs) |
| `queue` | object |  |  |  |
| `format` | any |  |  | Output format: string template or list of format steps |
| `when` | string |  |  | Enable condition (e.g. network=wifi&ssid=MyWiFi) |
| `deny` | string |  |  | Disable condition (e.g. network=mobile) |
| `plugins` | object |  |  | Output SO plugin interception configuration |

#### `queue`

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  |  |
| `delay` | duration |  | `0s` | Enqueue delay before the message is first processed |

#### `plugins`

Output SO plugin interception configuration

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `true` |  |
| `front` | object |  |  | Front interception (before output sends data) |

##### `front`

Front interception (before output sends data)

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `mode` | enum |  | `serial` | `serial` / `parallel` |
| `slots` | any |  |  | List of slot indices (0-9) |

## `call`

Named call resource definitions (callable from pipeline transform.call)

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique call resource name referenced in pipeline transform.call |
| `type` | enum |  | `http` | Call resource type: http or shell `http` / `shell` |
| `url` | string |  |  | Target URL for http calls, supports format templates (e.g. '{args[0]}') |
| `method` | string |  | `POST` | HTTP method (type=http) |
| `headers` | object |  |  | HTTP request headers (type=http); values support format templates |
| `body` | string |  |  | Request body template (type=http); if omitted, current data is sent. Supports format templates. |
| `runtime` | enum |  | `local` | Shell execution runtime (type=shell): local (/system/bin/sh) or termux (external plugin package) `local` / `termux` |
| `command` | string |  |  | Shell command or executable path (required for type=shell); supports format templates |
| `args` | list[string] |  |  | Optional command arguments passed safely as positional params (type=shell) |
| `workingDir` | string |  |  | Working directory for shell execution (type=shell) |
| `stdin` | string |  |  | Standard input template (type=shell); if omitted, current message data is piped to stdin |
| `env` | object |  |  | Extra environment variables passed safely to shell (type=shell); values support format templates |
| `background` | boolean |  | `true` | Run Termux command in background without opening Termux UI (type=shell, runtime=termux) |
| `response` | string |  |  | Response processing template; '{response}' is the raw response body. Can return string, map, or list. If result has 'data'/'headers' keys they override current pipeline variables. |
| `timeout` | duration |  | `15s` | Request timeout |
| `retry` | object |  |  | Retry policy |

### `headers`

HTTP request headers (type=http); values support format templates

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | Header value (supports format templates) |

### `env`

Extra environment variables passed safely to shell (type=shell); values support format templates

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | Environment variable value |

### `retry`

Retry policy

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `maxAttempts` | int |  | `3` | Maximum number of attempts |
| `interval` | duration |  | `1s` | Delay between retries |

## `rules`

Message forwarding rules

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | Unique rule name |
| `from` | list[string] | ✓ |  | Source input name(s): single string or list of strings |
| `pipeline` | list[object] |  |  | Processing pipeline steps |
| `onError` | list[object] |  |  | Pipeline executed on error |
| `when` | string |  |  | Enable condition |
| `deny` | string |  |  | Disable condition |

### `pipeline`

Processing pipeline steps

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `transform` | object |  |  | Data transformation to apply |
| `to` | list[string] |  |  | Output names to forward to after this step |

#### `transform`

Data transformation to apply

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `decode` | string |  |  | Decode pipeline, e.g. 'base64Decode', 'jsonDecode', 'gzDecode' |
| `detect` | string |  |  | Type detection: 'image', 'json', 'text' |
| `enrich` | string |  |  | Enrichment spec, e.g. 'gotifyIcon:linkId' |
| `filter` | string |  |  | Filter expression, e.g. 'data.type == "alert"' |
| `extract` | string |  |  | GJSON path or '$raw', e.g. 'data.temperature' |
| `format` | any |  |  | Template string (e.g. '{data.title}: {data.message}') or structured format step list |
| `formatSteps` | list[object] |  |  | Structured format steps (mutually exclusive with format) |
| `call` | any |  |  | List of call invocations: [{varName: 'callName(arg1, arg2)'}]. Executed sequentially; later entries may use vars from earlier ones. |
| `breakOnReject` | boolean |  | `false` | Abort pipeline when filter rejects |

### `onError`

Pipeline executed on error

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `transform` | object |  |  |  |
| `to` | list[string] |  |  |  |

## `deadLetter`

Dead-letter handling for messages that exhausted all retries

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `false` |  |
| `maxRetry` | int |  | `10` | Maximum retry attempts in dead-letter processing |
| `pipeline` | list[object] |  |  | Pipeline executed on dead-letter messages (same structure as rules.pipeline) |

### `pipeline`

Pipeline executed on dead-letter messages (same structure as rules.pipeline)

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `transform` | object |  |  | Data transformation to apply |
| `to` | list[string] |  |  | Output names to forward to after this step |

#### `transform`

Data transformation to apply

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `decode` | string |  |  | Decode pipeline |
| `detect` | string |  |  | Type detection: 'image', 'json', 'text' |
| `enrich` | string |  |  | Enrichment spec |
| `filter` | string |  |  | Filter expression |
| `extract` | string |  |  | GJSON path or '$raw' |
| `format` | any |  |  | Template string (e.g. '{data.title}: {data.message}') or structured format step list |
| `formatSteps` | list[object] |  |  | Structured format steps (mutually exclusive with format) |
| `call` | any |  |  | List of call invocations: [{varName: 'callName(arg1, arg2)'}]. |
| `breakOnReject` | boolean |  | `false` | Abort pipeline when filter rejects |

## `quickSettings`

Foreground notification action buttons & quick settings

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `sendClipboard` | boolean |  | `true` | Show send clipboard action button in foreground notification |
| `sendImage` | boolean |  | `true` | Show send latest image action button in foreground notification |
| `status` | boolean |  | `false` | Show status control action button in foreground notification |
| `inputMethodSwitcher` | boolean |  | `false` | Show input method switcher action button in foreground notification |

## `scripts`

QuickJS 动态脚本与触发规则列表（可随主配置托管，支持 config 注入账号密码等参数）

- **Type**: list[object]


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `name` | string | ✓ |  | 脚本唯一名称（仅允许字母、数字、下划线、短横线） |
| `enabled` | boolean |  | `true` | 是否启用该脚本自动触发 |
| `events` | list[string] |  |  | 触发事件列表（如 wifi_captive_portal、wifi_available、wifi_validated、wifi_bssid_changed、wifi_lost；留空匹配全部） |
| `ssid` | string |  |  | 可选（兼容旧写法）：单个或逗号分隔的 WiFi SSID，推荐改用 ssids 或 wifiGroups |
| `ssids` | list[string] |  |  | 可选：限定触发的 WiFi SSID 列表（支持精确匹配与 ~正则 前缀，留空不限） |
| `wifiGroups` | list[string] |  |  | 可选：引用顶层 networkGroups 分组名列表（命中组内任一 ssid 或 bssid 即触发；与 ssids 同时配置时取并集） |
| `captivePortalOnly` | boolean |  | `false` | 是否仅在 Captive Portal 状态触发 |
| `timeout` | duration |  | `10s` | 单次脚本执行超时时间（默认 10s，最大 60s） |
| `config` | object |  |  | 可选：注入为 JS 全局变量 config 的任意配置对象（如 portalHost、username、password） |
| `content` | string |  |  | JavaScript 源码内容（与 contentUrl 二选一；非空时优先于 contentUrl） |
| `contentUrl` | string |  |  | 远端或本地脚本源码地址（支持 https://、http://、data://、sdcard://、file://，首次拉取后缓存到本地私有目录并按需手动刷新） |
| `contentHeaders` | object |  |  | 拉取 contentUrl 时的自定义 HTTP 请求头（如 Authorization） |
| `insecure` | boolean |  | `false` | 拉取远端脚本源码时是否跳过 SSL 证书校验（独立于全局配置下载开关，默认 false） |

### `config`

可选：注入为 JS 全局变量 config 的任意配置对象（如 portalHost、username、password）

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | 任意配置项 |

### `contentHeaders`

拉取 contentUrl 时的自定义 HTTP 请求头（如 Authorization）

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | HTTP 请求头值 |

## `syncthing`

Syncthing 独立进程文件同步插件配置（通过 plugin.syncthingCore 下发 libsyncthing_plugin.so）

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `enabled` | boolean |  | `false` | 是否随 ForwardService 自动启停 Syncthing 服务 |
| `guiPort` | int |  | `18384` | 本地 Web GUI 与 REST API 监听端口（仅绑定 127.0.0.1） _(1024–65535)_ |
| `when` | string |  |  | 允许运行的条件表达式（复用网络/WiFi分组/充电条件语法，不满足时自动停止进程） |
| `deny` | string |  |  | 禁止运行的条件表达式（命中时自动停止进程） |
| `localDiscovery` | boolean |  | `true` | 是否申请 WiFi MulticastLock 以支持 Android 11+ 局域网本地发现 |
| `proxy` | string |  | `` | 可选代理目标配置（如 socks5://127.0.0.1:17890 或 "m2m" 自动跟随本机 m2m 代理）；仅作为代理配置，默认关闭，需在工具页手动开启或通过规则动作触发并持久化生效 |
| `env` | object |  |  | 自定义环境变量（传递给 Syncthing Go 运行时，可覆盖 GOGC/GOMEMLIMIT 或设置 ALL_PROXY_NO_FALLBACK、STTRACE 等） |

### `env`

自定义环境变量（传递给 Syncthing Go 运行时，可覆盖 GOGC/GOMEMLIMIT 或设置 ALL_PROXY_NO_FALLBACK、STTRACE 等）

- **Type**: object


| 字段 | 类型 | 必填 | 默认值 | 说明 |
|------|------|:----:|--------|------|
| `*` | any |  |  | 环境变量值（标量自动转为字符串） |
