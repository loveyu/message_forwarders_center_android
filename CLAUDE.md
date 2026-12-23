# CLAUDE.md

FlowGate - Android 消息转发中心，基于 Foreground Service 常驻架构，支持 MQTT/WebSocket/TCP 链接。

## 常用命令

```bash
./gradlew spotlessApply        # 格式化 Kotlin
./gradlew spotlessCheck        # 检查风格违规
./gradlew assembleDebug        # 调试构建
./gradlew testDebugUnitTest    # 运行单元测试
./gradlew generateConfigDoc    # 更新配置 Schema 文档
adb install -r app/build/outputs/apk/debug/app-debug.apk  # 安装 APK
```

## 必守规则

1. **提交前**：`spotlessApply` → `assembleDebug` → `testDebugUnitTest` 全部通过（涉及 `web/` 变更时额外通过 `pnpm --dir web lint && pnpm --dir web build`）
2. **涉及 Schema 修改**：额外执行 `generateConfigDoc`
3. **涉及 UI/功能变更**：额外用 `adb install` 实机验证，确认无崩溃
4. **禁止**提交 ktlint/ktfmt 违规或测试失败的代码
5. **禁止**在 commit 中添加 `Co-Authored-By`
6. **samples/ 文件变更后**：同步更新 `HelpActivity.kt` 的 `loadSampleFiles` 列表
7. **文件大小**：UI 文件 >300 行时直接拆分到 200 行以下；非 UI 文件 >500 行时直接拆分到 400 行以下
8. **Go 插件进程隔离**：主进程已加载 `libm2m_plugin.so`（mihomo Go runtime），同一进程加载多个 Go `c-shared` `.so` 会因信号处理器冲突引发 `SIGSEGV`；新增 Go 核心/服务类插件必须使用独立 `android:process` 隔离（参考 `:cli` / `CliPluginService`），不将 m2m 迁出主进程；主进程内 Input/Output Slot 插件优先使用 Rust 编写

## 代码风格

Spotless + ktfmt（kotlinlangStyle），详细规范见 `.editorconfig` 和 `app/build.gradle.kts` 中的 spotless 配置。

### 注释

- **公开 API** 使用 KDoc（`/** ... */`），中文描述
- **章节分隔** 用 `// ──` 标注（如 `// ── Public API ──`、`// ── helpers ──`）
- 无文件级许可证头或文件头注释

### 类与包

- **类** PascalCase，**接口** 无 `I` 前缀，**枚举值** UPPER_SNAKE_CASE
- **可见性**：默认 `internal`，仅在测试或其他模块明确需要时用 `public`
- **文件组织**：一个文件一个主类，紧密相关的辅助类型（数据类/枚举/顶层函数）可共存
- **包命名** 扁平单数名词（`config.models`, `pipeline.core`, `ui.main`）

## 配置命名

全部使用 camelCase（如 `linkId`, `batchSize`），不支持下划线。

## 快速索引

| 如果需要 | 请查阅 |
|---------|--------|
| 包结构总览 | `find app/src/main/java -type d` 或 `docs/agents-architecture.md` |
| 插件系统设计 | `docs/agents-plugin-system.md` + `docs/http-input-plugin-design.md` |
| VPN/透明代理 | `docs/agents-vpn-m2m.md` + `docs/vpn-architecture.md` |
| 规则引擎 Pipeline | `pipeline/core/RuleEngine.kt` + `pipeline/expression/` + `pipeline/enrich/` |
| 配置模型 | `config/models/`（按 Link/Input/Queue/Output/Rule 分 6 文件） |
| 配置 Schema DSL | `config/schema/nodes/`（8 文件，每根节点一个 object） |
| 链接 URL / 网络条件 / 规则语法 | `docs/agents-config-syntax.md` |
| 技术栈 | `docs/agents-tech-stack.md` |
| Go/Rust 插件示例 | `plugin-examples/{input,output}/{go,rust}/`、`plugin-examples/cli/` |
| 插件测试界面 | `test/input_plugin/InputPluginTestActivity.kt` / `test/output_plugin/OutputPluginTestActivity.kt` |
| 远程调试 API 与 CLI | `debug/` + `scripts/fg-debug.py`（设置页开启，局域网随机端口 + Token，默认 1 小时自动关闭） |
| 本地 Web 管理控制台 | `web/`（React + Antd + CodeMirror，构建产物输出到 `app/src/main/assets/web/`，由调试服务直接托管） |

## 远程调试 API（无线 ADB / 配置流程调试）

在 App「设置 → 系统设置 → 远程调试 API」开启后，会自动分配并保留局域网随机端口与 Token（1 小时后自动关闭，端口冲突时自动轮换）。开发机可用 `scripts/fg-debug.py` 直接联调：使用 `--adb` 时会自动从 `info.loveyu.mfca.debug` 读取端口与 Token 并建立端口转发（免手工配置）；局域网直连则通过环境变量 `FG_DEBUG_URL` / `FG_DEBUG_TOKEN` 或本地 `.fg-debug.env` 提供凭据：

```bash
python3 scripts/fg-debug.py --adb status
python3 scripts/fg-debug.py --adb settings get
python3 scripts/fg-debug.py --adb settings set --log-level DEBUG --insecure-ssl true --extend-minutes 120
python3 scripts/fg-debug.py --adb components --summary
python3 scripts/fg-debug.py --adb components --errors
python3 scripts/fg-debug.py --adb network --when "network=wifi"
python3 scripts/fg-debug.py --adb logs --since 0 --tag CONFIG,RULE --plain
python3 scripts/fg-debug.py --adb config validate samples/full.yaml
python3 scripts/fg-debug.py --adb config apply samples/full.yaml
python3 scripts/fg-debug.py --adb config download https://example.com/config.yaml
python3 scripts/fg-debug.py --adb config backups
python3 scripts/fg-debug.py --adb action extendDebugApi --minutes 120
python3 scripts/fg-debug.py --adb screenshot --out /tmp/screen.jpg   # 默认 size=small (480px jpeg)
python3 scripts/fg-debug.py --adb inject --source http_in --data '{"title":"test"}'
```

## 本地 Web 控制台（PC 管理与状态查看）

开启「远程调试 API」后，可点击设置页「复制 Web 链接」直接在 PC 浏览器打开内置控制台（`http://<手机IP>:<端口>/#token=<token>`）；前端开发时支持 Vite 本地直连代理到手机 API：

```bash
pnpm --dir web build                                              # 构建并输出到 app/src/main/assets/web/
FG_DEBUG_URL=http://<手机IP>:<端口> pnpm --dir web dev             # 本地热更新开发（自动读取 .fg-debug.env，/api/debug 代理至手机）
FG_DEBUG_URL=http://<手机IP>:<端口> pnpm --dir web dev:tmux start  # 后台 tmux 启动（支持 start/stop/restart/status/logs）
make web-dev-tmux                                                 # 快捷后台 tmux 启动（支持 ACTION=status|logs|restart|stop）
```
