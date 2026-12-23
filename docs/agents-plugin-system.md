# 插件系统

项目包含两类原生 `.so` 插件：

1. **核心/服务插件（`PluginCore` + `PluginManager`）**：如 `libm2m_plugin.so`（mihomo，主进程）、`libcli_plugin.so`（CLI 工具集，独立进程 `:cli` / `CliPluginService`），支持远程/本地安装、ELF 校验、`.bak` 回滚与 Android 14+ 只读加载。
   - **进程隔离硬约束**：主进程已加载 `libm2m_plugin.so` 的 Go runtime；同一进程加载多个 Go `c-shared` `.so` 会因信号处理器冲突引发 `SIGSEGV`。新增 Go 核心/服务类插件必须运行在独立 `android:process` 中（一个 Go runtime 一个独立进程），**不要**将 m2m 迁出主进程。
2. **管道拦截插件（`PluginEngine`）**：Input/Output 各支持 10 个 Slot（0-9），通过 SO 插件（Go/Rust 编译）实现前置/后置拦截。
   - 因主进程已存在 mihomo Go runtime，主进程内加载的 Input/Output Slot 插件**优先使用 Rust 编写**。

完整设计文档见 `docs/http-input-plugin-design.md`。

## 架构

```
PluginEngine (plugin/core/)
├── loadPlugin(soPath, slotIndex)           # System.load + 反射
├── runFront(slotIndex, data, headers)      # 前置处理
├── runRear(slotIndex, data, headers)       # 后置处理（仅 Input）
├── runSerial(slots, data, headers)         # 串行执行
└── runParallel(slots, data, headers)       # 并行执行
```

## 核心接口

- `PluginBase` — 抽象基类，封装 `System.load` + `process` + `getCapabilities`
- `PluginEngine` — 管理加载/串行/并行/后置/日志收集
- `SlotStats`, `PluginLogEntry`, `PluginAppliedResult` — 数据模型
- 数据交换格式：JSON（`{"type":"front|rear","data":"...","headers":{}}`）
- 日志通过 JSON `logs` 数组带回，异步写入 LogManager

## 配置

```yaml
plugin:
  input:
    - so: "/path/to/input_plugin_slot_0.so"
      slot: 0
      enabled: true
  output:
    - so: "/path/to/output_plugin_slot_0.so"
      slot: 0
      enabled: true
```

各 Input/Output 配置中可额外指定 `plugins` 字段覆盖全局。

## 插件示例

`plugin-examples/` 下包含 Go/Rust 两种语言的插件源码：

| 示例 | 说明 |
|------|------|
| `input/go/input_plugin_slot_0` | 穿透（不修改数据） |
| `input/go/input_plugin_slot_1` | 修改（前缀添加） |
| `input/rust/input_plugin_slot_0` | Rust 穿透 |
| `input/rust/input_plugin_slot_1` | Rust 修改 |
| `output/go/output_plugin_slot_0` | 输出穿透 |
| `output/go/output_plugin_slot_1` | 输出修改 |
| `output/rust/output_plugin_slot_0` | Rust 输出穿透 |
| `output/rust/output_plugin_slot_1` | Rust 输出修改 |

## 测试模块

- `test/input_plugin/InputPluginTestActivity.kt` — 10 个 MockSlot + UI 测试引擎
- `test/output_plugin/OutputPluginTestActivity.kt` — 10 个 MockSlot + UI 测试引擎
- 测试入口在 `TestHubActivity`
