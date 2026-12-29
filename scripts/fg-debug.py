#!/usr/bin/env python3
"""FlowGate 远程调试 API CLI 工具（纯标准库，支持局域网直连与无线 ADB 端口转发）。

配置优先级：命令行参数 > 环境变量 > 仓库根目录 `.fg-debug.env`。
常用环境变量：
  FG_DEBUG_URL    例如 http://192.168.1.20:34567
  FG_DEBUG_PORT   配合 --adb 使用，例如 34567
  FG_DEBUG_TOKEN  App 系统设置页生成的调试 Token
  FG_ADB_SERIAL   多设备时指定 adb -s 序列号
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

DEFAULT_DEBUG_PACKAGE = "info.loveyu.mfca.debug"


def load_dotenv_file() -> dict[str, str]:
    env_path = Path(__file__).resolve().parent.parent / ".fg-debug.env"
    if not env_path.is_file():
        return {}
    values: dict[str, str] = {}
    for raw_line in env_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("export "):
            line = line[len("export ") :].strip()
        if "=" not in line:
            continue
        k, v = line.split("=", 1)
        v = v.strip().strip('"').strip("'")
        values[k.strip()] = v
    return values


def get_cfg(args_val: str | None, env_key: str, dotenv: dict[str, str]) -> str:
    if args_val:
        return args_val
    return os.environ.get(env_key) or dotenv.get(env_key) or ""


def ensure_adb_forward(port: int, serial: str | None) -> None:
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += ["forward", f"tcp:{port}", f"tcp:{port}"]
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        msg = (result.stderr or result.stdout).strip()
        raise SystemExit(f"adb forward 失败: {msg}")


def read_adb_debug_prefs(
    serial: str | None, package: str
) -> tuple[int | None, str, int]:
    """仅对 debuggable 包有效：通过 adb run-as 自动读取持久化的调试端口与 Token。"""
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += ["shell", "run-as", package, "cat", "shared_prefs/mfca_prefs.xml"]
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        msg = (result.stderr or result.stdout).strip()
        raise SystemExit(
            f"无法通过 adb run-as 读取 {package} 调试凭据（{msg}）。"
            "请确认安装的是 debug 包，或手动提供 --port / --token。"
        )
    try:
        root = ET.fromstring(result.stdout)
    except ET.ParseError as err:
        raise SystemExit(f"解析 mfca_prefs.xml 失败: {err}")

    port: int | None = None
    token = ""
    expires_at_ms = 0
    for elem in root:
        name = elem.attrib.get("name")
        if name == "debug_api_port":
            val = elem.attrib.get("value", "")
            if val.isdigit() and int(val) > 0:
                port = int(val)
        elif name == "debug_api_token":
            token = (elem.text or "").strip()
        elif name == "debug_api_expires_at_ms":
            val = elem.attrib.get("value", "")
            if val.isdigit():
                expires_at_ms = int(val)
    return port, token, expires_at_ms


def resolve_connection(args: argparse.Namespace, dotenv: dict[str, str]) -> tuple[str, str]:
    url = get_cfg(args.url, "FG_DEBUG_URL", dotenv).rstrip("/")
    port_str = get_cfg(args.port, "FG_DEBUG_PORT", dotenv)
    token = get_cfg(args.token, "FG_DEBUG_TOKEN", dotenv)
    serial = get_cfg(args.serial, "FG_ADB_SERIAL", dotenv) or None
    package = get_cfg(args.package, "FG_DEBUG_PACKAGE", dotenv) or DEFAULT_DEBUG_PACKAGE

    if args.adb:
        port: int | None = int(port_str) if port_str.isdigit() else None
        if port is None and url:
            parsed = urllib.parse.urlparse(url)
            port = parsed.port

        if not port or not token:
            adb_port, adb_token, expires_at_ms = read_adb_debug_prefs(serial, package)
            if expires_at_ms <= int(time.time() * 1000):
                raise SystemExit(
                    "设备上的远程调试 API 当前未开启或已过期，请在 App「设置 → 系统设置 → 远程调试 API」开启开关。"
                )
            port = port or adb_port
            token = token or adb_token

        if not port:
            raise SystemExit("未获取到调试端口，请在 App 开启远程调试 API 或手动传 --port。")
        if not token:
            raise SystemExit("未获取到调试 Token，请在 App 开启远程调试 API 或手动传 --token。")

        ensure_adb_forward(port, serial)
        return f"http://127.0.0.1:{port}", token

    if not token:
        raise SystemExit("缺少调试 Token。请设置 FG_DEBUG_TOKEN / 传 --token，或使用 --adb 自动获取。")
    if url:
        return url, token
    if port_str.isdigit():
        return f"http://127.0.0.1:{port_str}", token
    raise SystemExit(
        "未指定目标地址。请设置 FG_DEBUG_URL（或传 --url），或使用 --adb 自动连接。"
    )


def request_api(
    base_url: str,
    token: str,
    method: str,
    path: str,
    query: dict[str, str] | None = None,
    body: bytes | None = None,
    content_type: str = "application/json; charset=utf-8",
    timeout: float = 20.0,
) -> tuple[int, dict[str, Any]]:
    qs = urllib.parse.urlencode({k: v for k, v in (query or {}).items() if v is not None and v != ""})
    full_url = f"{base_url}{path}" + (f"?{qs}" if qs else "")
    headers = {"Authorization": f"Bearer {token}"}
    if body is not None:
        headers["Content-Type"] = content_type
    req = urllib.request.Request(full_url, data=body, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, json.loads(raw)
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(raw)
        except json.JSONDecodeError:
            parsed = {"ok": False, "error": raw or str(err)}
        return err.code, parsed
    except urllib.error.URLError as err:
        raise SystemExit(f"连接失败 ({full_url}): {err.reason}")


def print_result(status: int, payload: dict[str, Any], raw_json: bool) -> int:
    if raw_json or not payload.get("ok", False):
        print(json.dumps(payload, ensure_ascii=False, indent=2))
        return 0 if (200 <= status < 300 and payload.get("ok")) else 1
    print(json.dumps(payload.get("data", payload), ensure_ascii=False, indent=2))
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="fg-debug.py",
        description="FlowGate 远程调试 API CLI 工具",
    )
    parser.add_argument("--url", help="调试 API 地址 (默认读 FG_DEBUG_URL)")
    parser.add_argument("--port", help="端口号，配合 --adb 使用 (默认读 FG_DEBUG_PORT)")
    parser.add_argument("--token", help="调试 Token (默认读 FG_DEBUG_TOKEN)")
    parser.add_argument("--adb", action="store_true", help="自动通过 adb forward 经 127.0.0.1 访问（未提供端口/Token 时自动从 debug 包读取）")
    parser.add_argument("-s", "--serial", help="指定 adb 设备序列号 (默认读 FG_ADB_SERIAL)")
    parser.add_argument("--package", help=f"ADB 自动读取凭据的目标包名 (默认 {DEFAULT_DEBUG_PACKAGE})")
    parser.add_argument("--raw", action="store_true", help="输出完整 JSON 信封")

    sub = parser.add_subparsers(dest="cmd", required=True)

    sub.add_parser("status", help="查看服务、M2M、日志游标与调试 API 状态")

    p_comp = sub.add_parser("components", help="查看所有组件状态（支持按类型/错误/关键词过滤）")
    p_comp.add_argument("--summary", action="store_true", help="仅返回分类计数与异常/未运行组件")
    p_comp.add_argument("--errors", action="store_true", help="仅显示存在错误的组件")
    p_comp.add_argument("--type", help="组件类型过滤，逗号分隔，如 LINK,RULE,OUTPUT")
    p_comp.add_argument("--enabled", choices=["true", "false"], help="按是否启用过滤")
    p_comp.add_argument("--running", choices=["true", "false"], help="按是否运行过滤")
    p_comp.add_argument("--id", help="按组件 id 或名称精确过滤")
    p_comp.add_argument("--q", help="按关键词模糊搜索")

    p_net = sub.add_parser("network", help="查看网络上下文并可现场评估 when/deny 条件")
    p_net.add_argument("--when", help="测试 when 条件表达式")
    p_net.add_argument("--deny", help="测试 deny 条件表达式")
    p_net.add_argument("--refresh", action="store_true", help="强制刷新网络缓存")

    sub.add_parser("m2m", help="查看 M2M / VPN 详细状态与流量统计")

    p_logs = sub.add_parser("logs", help="查询内存日志（支持游标 sinceId 增量拉取）")
    p_logs.add_argument("--since", type=int, default=0, help="仅拉取 id 大于此值的新日志")
    p_logs.add_argument("--level", help="最低日志级别: DEBUG/INFO/WARN/ERROR")
    p_logs.add_argument("--tag", help="标签过滤，逗号分隔，如 CONFIG,RULE")
    p_logs.add_argument("--q", help="内容关键词过滤")
    p_logs.add_argument("--limit", type=int, default=200, help="最多返回条数 (1-1000)")
    p_logs.add_argument("--plain", action="store_true", help="以紧凑文本行输出日志")

    p_lvl = sub.add_parser("log-level", help="动态切换日志级别")
    p_lvl.add_argument("level", choices=["DEBUG", "INFO", "WARN", "ERROR"])

    p_cfg = sub.add_parser("config", help="配置读取、校验、下载、备份与热更新")
    cfg_sub = p_cfg.add_subparsers(dest="cfg_cmd", required=True)
    p_cfg_get = cfg_sub.add_parser("get", help="获取当前保存的 YAML 配置")
    p_cfg_get.add_argument("--yaml-only", action="store_true", help="仅输出纯 YAML 文本")
    p_cfg_val = cfg_sub.add_parser("validate", help="校验本地 YAML 文件")
    p_cfg_val.add_argument("file", help="YAML 文件路径")
    p_cfg_apply = cfg_sub.add_parser("apply", help="推送本地 YAML 并同步等待热加载完成")
    p_cfg_apply.add_argument("file", help="YAML 文件路径")
    p_cfg_apply.add_argument("--persist", action="store_true", help="同时持久化到手机存储")
    p_cfg_apply.add_argument("--config-url", default="", help="可选：更新记录的 configUrl")
    p_cfg_dl = cfg_sub.add_parser("download", help="通过 App 自身网络从 URL 下载并校验/应用配置")
    p_cfg_dl.add_argument("url", nargs="?", default="", help="配置 URL（省略则复用已保存的 configUrl）")
    p_cfg_dl.add_argument("--insecure", choices=["true", "false"], help="是否跳过 SSL 校验（默认跟随系统设置）")
    p_cfg_dl.add_argument("--no-apply", action="store_true", help="仅下载校验，不应用到运行态")
    p_cfg_dl.add_argument("--no-persist", action="store_true", help="不持久化到手机存储")
    p_cfg_dl.add_argument("--no-backup", action="store_true", help="应用前不备份旧配置")
    cfg_sub.add_parser("backups", help="列出手机端保存的配置备份")
    p_cfg_restore = cfg_sub.add_parser("restore", help="从指定备份文件恢复配置")
    p_cfg_restore.add_argument("file_name", help="备份文件名（从 config backups 获取）")
    p_cfg_restore.add_argument("--no-apply", action="store_true", help="仅读取/保存，不立即应用")
    p_cfg_restore.add_argument("--no-persist", action="store_true", help="不覆盖已持久化配置")

    p_set = sub.add_parser("settings", help="查看或调整系统设置页开关与运行参数")
    set_sub = p_set.add_subparsers(dest="set_cmd", required=True)
    set_sub.add_parser("get", help="获取所有系统设置、缓存/备份统计与调试 API 剩余时间")
    p_set_upd = set_sub.add_parser("set", help="局部修改一项或多项系统设置")
    p_set_upd.add_argument("--auto-start", choices=["true", "false"], help="开机自启动")
    p_set_upd.add_argument("--show-tab-label", choices=["true", "false"], help="显示底部标签文字")
    p_set_upd.add_argument("--insecure-ssl", choices=["true", "false"], help="跳过配置下载 SSL 校验")
    p_set_upd.add_argument("--theme", choices=["auto", "light", "dark"], help="主题样式")
    p_set_upd.add_argument("--log-level", choices=["DEBUG", "INFO", "WARN", "ERROR"], help="日志等级")
    p_set_upd.add_argument("--log-to-file", choices=["true", "false"], help="日志保存到文件")
    p_set_upd.add_argument("--logcat-all", choices=["true", "false"], help="所有日志记录到 Logcat")
    p_set_upd.add_argument("--max-log-lines", type=int, help="内存日志最大条数 (100..20000)")
    p_set_upd.add_argument("--receive", choices=["true", "false"], help="接收消息开关")
    p_set_upd.add_argument("--forward", choices=["true", "false"], help="转发消息开关")
    p_set_upd.add_argument("--wakelock", choices=["true", "false"], help="WakeLock 开关")
    p_set_upd.add_argument("--wifilock", choices=["true", "false"], help="WiFiLock 开关")
    p_set_upd.add_argument("--extend-minutes", type=int, help="重置远程调试 API 剩余分钟数 (1..1440)")

    p_act = sub.add_parser("action", help="执行服务控制或维护动作")
    p_act.add_argument(
        "name",
        choices=[
            "start",
            "stop",
            "reload",
            "tick",
            "toggleReceive",
            "toggleForward",
            "toggleWakeLock",
            "toggleWifiLock",
            "clearLogs",
            "clearAllLogs",
            "clearIconCache",
            "clearBackups",
            "refreshNetwork",
            "refreshPluginConfigs",
            "extendDebugApi",
            "disableDebugApi",
            "m2mStart",
            "m2mStop",
            "m2mRestart",
            "m2mSetAuto",
            "m2mBatchDownload",
            "m2mBatchValidate",
            "m2mBatchTest",
        ],
    )
    p_act.add_argument("--minutes", type=int, help="配合 extendDebugApi 指定延长分钟数 (默认 60)")
    p_act.add_argument("--kind", choices=["input", "output"], help="配合 refreshPluginConfigs 指定插件类型")
    p_act.add_argument("--slot", type=int, help="配合 refreshPluginConfigs 指定槽位 (0..9)")
    p_act.add_argument("--candidate", help="配合 m2mStart / m2mRestart 指定候选配置名称")

    p_inj = sub.add_parser("inject", help="注入测试消息并追踪规则引擎完整 Pipeline")
    p_inj.add_argument("--source", default="", help="输入源名称 (rule.from)")
    p_inj.add_argument("--rule", default="", help="可选：指定追踪某条规则名称")
    p_inj.add_argument("--data", default=None, help="UTF-8 消息正文")
    p_inj.add_argument("--data-file", default=None, help="从本地文件读取消息正文（支持二进制）")
    p_inj.add_argument(
        "--header",
        action="append",
        default=[],
        help="请求头 Key:Value，可重复多次",
    )
    p_inj.add_argument("--live", action="store_true", help="非 dryRun，实际派发到 Output")
    p_inj.add_argument("--execute-calls", action="store_true", help="dryRun 时也执行外部 HTTP call")
    p_inj.add_argument("--yaml", default=None, help="使用本地临时 YAML 文件离线演练（强制 dryRun）")

    p_shot = sub.add_parser("screenshot", help="获取 App 当前页面截图（默认 small 压缩档位）")
    p_shot.add_argument(
        "--size",
        default="small",
        choices=["small", "medium", "large", "original"],
        help="分辨率档位（默认 small）: small(480px) / medium(720px) / large(1080px) / original(原图)",
    )
    p_shot.add_argument("--format", choices=["png", "jpeg", "webp"], default="", help="可选图片格式（默认压缩档用 jpeg，original 用 png）")
    p_shot.add_argument("--quality", type=int, default=0, help="可选压缩质量 1-100（默认按档位自动选择）")
    p_shot.add_argument("--out", default="", help="可选：解码并保存到本地图片文件（输出精简元信息）")
    p_shot.add_argument("--base64-only", action="store_true", help="仅输出纯 Base64 字符串")

    sub.add_parser("plugins", help="查看已配置/已加载插件槽位状态与统计")

    p_lf = sub.add_parser("log-files", help="日志文件列表、滚动查看、清空与删除")
    lf_sub = p_lf.add_subparsers(dest="lf_cmd", required=True)
    lf_sub.add_parser("list", help="列出所有可用日志文件")
    p_lf_read = lf_sub.add_parser("read", help="分块读取日志文件内容（默认末尾）")
    p_lf_read.add_argument("id", help="日志文件 ID（来自 log-files list）")
    p_lf_read.add_argument("--direction", choices=["tail", "backward", "forward"], default="tail")
    p_lf_read.add_argument("--offset", type=int, default=None, help="字节偏移量")
    p_lf_read.add_argument("--limit", type=int, default=32768, help="本次读取最大字节数")
    p_lf_read.add_argument("--plain", action="store_true", help="直接打印文本内容")
    p_lf_clear = lf_sub.add_parser("clear", help="清空指定日志文件内容")
    p_lf_clear.add_argument("id", help="日志文件 ID")
    p_lf_del = lf_sub.add_parser("delete", help="删除一个或多个日志文件")
    p_lf_del.add_argument("ids", nargs="+", help="日志文件 ID 列表")

    p_files = sub.add_parser("files", help="白名单目录文件浏览、上传、下载与删除")
    files_sub = p_files.add_subparsers(dest="files_cmd", required=True)
    p_fl = files_sub.add_parser("list", help="列出目录内容")
    p_fl.add_argument("--root", default="sdcard", choices=["sdcard", "data", "cache"], help="根目录")
    p_fl.add_argument("--path", default="", help="相对路径")
    p_fu = files_sub.add_parser("upload", help="上传本地文件到设备")
    p_fu.add_argument("local_file", help="本地文件路径")
    p_fu.add_argument("--root", default="sdcard", choices=["sdcard", "data", "cache"], help="根目录")
    p_fu.add_argument("--path", required=True, help="设备目标相对路径（如 plugins/libm2m_plugin.so）")
    p_fd = files_sub.add_parser("download", help="从设备下载文件到本地")
    p_fd.add_argument("--root", default="sdcard", choices=["sdcard", "data", "cache"], help="根目录")
    p_fd.add_argument("--path", required=True, help="设备文件相对路径")
    p_fd.add_argument("--out", required=True, help="本地保存路径")
    p_fdel = files_sub.add_parser("delete", help="删除设备文件或空目录")
    p_fdel.add_argument("--root", default="sdcard", choices=["sdcard", "data", "cache"], help="根目录")
    p_fdel.add_argument("--path", required=True, help="设备目标相对路径")

    p_backup = sub.add_parser("backup", help="应用私有数据 ZIP 导出与恢复")
    backup_sub = p_backup.add_subparsers(dest="backup_cmd", required=True)
    p_bexp = backup_sub.add_parser("export", help="导出应用私有数据为 ZIP")
    p_bexp.add_argument("--out", required=True, help="本地保存 ZIP 路径")
    p_bexp.add_argument("--include-plugins", action="store_true", help="包含 files/plugins/ 下的 .so 文件")
    p_bimp = backup_sub.add_parser("import", help="上传 ZIP 恢复应用私有数据")
    p_bimp.add_argument("zip_file", help="本地备份 ZIP 路径")

    p_tools = sub.add_parser("tools", help="实用工具箱（Wi-Fi/蓝牙/基站扫描与程序运行状态检查）")
    tools_sub = p_tools.add_subparsers(dest="tools_cmd", required=True)
    p_tw = tools_sub.add_parser("wifi", help="扫描周边 Wi-Fi 列表")
    p_tw.add_argument("--no-refresh", action="store_true", help="仅读取系统缓存而不触发主动扫描")
    p_tc = tools_sub.add_parser("cell", help="扫描可见蜂窝基站（含主小区与邻区）")
    p_tc.add_argument("--no-refresh", action="store_true", help="仅读取系统缓存而不触发主动刷新")
    p_tb = tools_sub.add_parser("bt", help="蓝牙状态与异步扫描会话")
    p_tb.add_argument("bt_action", nargs="?", choices=["status", "start", "stop"], default="status")
    p_tb.add_argument("--mode", choices=["all", "ble", "classic"], default="all")
    p_tb.add_argument("--duration-ms", type=int, default=8000)
    p_ta = tools_sub.add_parser("app-check", help="执行程序运行状态检查（不传参数检查全部清单）")
    p_ta.add_argument("--package", dest="package_name", default="", help="临时检查指定包名")
    p_ta.add_argument("--name", default="", help="临时检查展示名称")
    p_ta.add_argument("--file", dest="file_path", default="", help="文件路径或日期模板（支持 {yyyyMMdd}）")
    p_ta.add_argument("--max-age", type=int, default=0, help="文件最大允许未更新秒数")
    p_ta.add_argument("--tcp-host", default="127.0.0.1", help="TCP 探活主机")
    p_ta.add_argument("--tcp-port", type=int, default=0, help="TCP 探活端口")
    p_ta.add_argument("--include-disabled", action="store_true", help="检查清单时包含已禁用项")
    p_tt = tools_sub.add_parser("targets", help="查看或管理程序检查清单")
    p_tt.add_argument("target_action", nargs="?", choices=["list", "delete"], default="list")
    p_tt.add_argument("--id", default="", help="删除时指定检查项 id")
    p_tm = tools_sub.add_parser("monitors", help="查看主配置托管的后台程序监控状态或执行测试动作")
    p_tm.add_argument(
        "monitor_action",
        nargs="?",
        choices=["list", "recheck", "test-warning", "test-online", "clear-snooze"],
        default="list",
    )
    p_tm.add_argument("--input", dest="monitor_input", default="", help="appMonitor 输入源名称")
    p_tm.add_argument("--target", dest="monitor_target", default="", help="监控目标 id")
    p_tm.add_argument("--force-popup", action="store_true", help="recheck 时强制弹出一次最新状态卡片")

    p_script = sub.add_parser("script", help="独立 JS 脚本管理与试跑")
    sc_sub = p_script.add_subparsers(dest="script_cmd", required=True)
    sc_sub.add_parser("list", help="列出已保存脚本与触发规则")
    p_sc_save = sc_sub.add_parser("save", help="保存本地脚本文件到设备")
    p_sc_save.add_argument("name", help="脚本名称（不含 .js 后缀）")
    p_sc_save.add_argument("file", help="本地 JS 文件路径")
    p_sc_save.add_argument("--events", default="", help="逗号分隔的触发事件名")
    p_sc_save.add_argument("--ssid", default="", help="可选：限定触发 SSID")
    p_sc_save.add_argument("--captive-portal-only", action="store_true", help="仅在 Captive Portal 时触发")
    p_sc_del = sc_sub.add_parser("delete", help="删除脚本及其触发规则")
    p_sc_del.add_argument("name", help="脚本名称")
    p_sc_run = sc_sub.add_parser("run", help="试跑一段脚本或已保存脚本")
    p_sc_run.add_argument("--name", default="", help="已保存脚本名称")
    p_sc_run.add_argument("--code", default="", help="直接传入 JS 源码")
    p_sc_run.add_argument("--file", default="", help="从本地 JS 文件读取源码")
    p_sc_run.add_argument("--event", default="", help="可选：模拟 event JSON 字符串")
    p_sc_run.add_argument("--timeout", type=int, default=10000, help="超时毫秒数")

    p_popup = sub.add_parser("popup", help="通用弹窗组件测试")
    pp_sub = p_popup.add_subparsers(dest="popup_cmd", required=True)
    p_pp_test = pp_sub.add_parser("test", help="发送 JSON 请求弹出 card/html/url 弹窗")
    p_pp_test.add_argument("--json", required=True, help="PopupRequest JSON 字符串")

    sub.add_parser("wifi-status", help="查看 WifiEventMonitor 当前状态与最近事件")

    p_ui = sub.add_parser("ui", help="查看页面清单、直达打开任意 App 页面或返回主页（免 ADB 模拟点击）")
    ui_sub = p_ui.add_subparsers(dest="ui_cmd", required=True)
    ui_sub.add_parser("pages", help="列出所有可打开的预置页面与当前前台 Activity")
    p_ui_open = ui_sub.add_parser("open", help="直接打开指定页面（支持预置页面名或任意已注册 Activity 类名）")
    p_ui_open.add_argument("page", help="页面名（如 notify-detail/main/tools）或 Activity 类名")
    p_ui_open.add_argument("--param", action="append", default=[], help="页面参数 Key=Value，可重复多次")
    p_ui_open.add_argument("--extra", action="append", default=[], help="透传 Intent extra Key=Value，可重复多次")
    p_ui_open.add_argument("--no-replace", action="store_true", help="打开新页面时不关闭上一个非主页子页")
    p_ui_open.add_argument("--wait-ms", type=int, default=1500, help="等待页面进入前台的最大毫秒数 (0..5000)")
    p_ui_back = ui_sub.add_parser("back", help="关闭当前非主页子页，或直接回到主页指定 Tab")
    p_ui_back.add_argument("--home", action="store_true", help="清空子页栈并直接回到 MainActivity")
    p_ui_back.add_argument("--tab", default="", help="配合 --home 指定回到主页的 Tab (home/notify/clipboard/vpn)")
    p_ui_back.add_argument("--wait-ms", type=int, default=1500, help="等待页面就绪的最大毫秒数")

    p_clip = sub.add_parser("clipboard", help="查询剪贴板历史或执行置顶/删除/注入测试记录")
    clip_sub = p_clip.add_subparsers(dest="clip_cmd", required=True)
    p_clip_list = clip_sub.add_parser("list", help="查询剪贴板历史（支持关键词/类型/置顶筛选）")
    p_clip_list.add_argument("--q", default="", help="关键词过滤")
    p_clip_list.add_argument("--type", default="", help="类型过滤: text/json/yaml/markdown/html")
    p_clip_list.add_argument("--pinned", action="store_true", help="仅查看已置顶记录")
    p_clip_list.add_argument("--limit", type=int, default=30, help="返回条数 (1-200)")
    p_clip_list.add_argument("--offset", type=int, default=0, help="偏移量")
    p_clip_list.add_argument("--full", action="store_true", help="返回完整内容（默认返回前 2000 字预览）")
    p_clip_pin = clip_sub.add_parser("pin", help="置顶指定剪贴板记录")
    p_clip_pin.add_argument("id", type=int, help="记录 ID")
    p_clip_unpin = clip_sub.add_parser("unpin", help="取消置顶指定剪贴板记录")
    p_clip_unpin.add_argument("id", type=int, help="记录 ID")
    p_clip_del = clip_sub.add_parser("delete", help="删除一条或多条剪贴板记录")
    p_clip_del.add_argument("ids", nargs="+", type=int, help="记录 ID 列表")
    p_clip_add = clip_sub.add_parser("add", help="向剪贴板历史写入一条测试记录")
    p_clip_add.add_argument("content", help="内容文本")
    p_clip_add.add_argument("--type", default="", help="可选：显式指定类型 text/json/yaml/markdown/html")

    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    dotenv = load_dotenv_file()

    base_url, token = resolve_connection(args, dotenv)

    if args.cmd == "status":
        status, payload = request_api(base_url, token, "GET", "/api/debug/status")
        return print_result(status, payload, args.raw)

    if args.cmd == "components":
        query = {
            "summary": "true" if args.summary else "",
            "hasError": "true" if args.errors else "",
            "type": args.type or "",
            "enabled": args.enabled or "",
            "running": args.running or "",
            "id": args.id or "",
            "q": args.q or "",
        }
        status, payload = request_api(base_url, token, "GET", "/api/debug/components", query=query)
        return print_result(status, payload, args.raw)

    if args.cmd == "network":
        query = {
            "when": args.when or "",
            "deny": args.deny or "",
            "refresh": "true" if args.refresh else "",
        }
        status, payload = request_api(base_url, token, "GET", "/api/debug/network", query=query)
        return print_result(status, payload, args.raw)

    if args.cmd == "m2m":
        status, payload = request_api(base_url, token, "GET", "/api/debug/m2m")
        return print_result(status, payload, args.raw)

    if args.cmd == "logs":
        query = {
            "sinceId": str(args.since) if args.since > 0 else "",
            "level": args.level or "",
            "tag": args.tag or "",
            "q": args.q or "",
            "limit": str(args.limit),
        }
        status, payload = request_api(base_url, token, "GET", "/api/debug/logs", query=query)
        if args.plain and payload.get("ok"):
            data = payload["data"]
            for item in data.get("items", []):
                ctx = f" {item['context']}" if "context" in item else ""
                print(
                    f"#{item['id']} [{item['timestamp']}] [{item['level']}:{item['tag']}] {item['message']}{ctx}"
                )
            print(
                f"--- count={data.get('count')} lastLogId={data.get('lastLogId')} level={data.get('logLevel')} ---",
                file=sys.stderr,
            )
            return 0
        return print_result(status, payload, args.raw)

    if args.cmd == "log-level":
        body = json.dumps({"level": args.level}).encode("utf-8")
        status, payload = request_api(base_url, token, "POST", "/api/debug/log-level", body=body)
        return print_result(status, payload, args.raw)

    if args.cmd == "config":
        if args.cfg_cmd == "get":
            status, payload = request_api(base_url, token, "GET", "/api/debug/config")
            if args.yaml_only and payload.get("ok"):
                print(payload["data"].get("yaml", ""), end="")
                return 0
            return print_result(status, payload, args.raw)

        if args.cfg_cmd == "backups":
            status, payload = request_api(base_url, token, "GET", "/api/debug/config/backups")
            return print_result(status, payload, args.raw)

        if args.cfg_cmd == "restore":
            req_body = json.dumps(
                {
                    "fileName": args.file_name,
                    "apply": not args.no_apply,
                    "persist": not args.no_persist,
                }
            ).encode("utf-8")
            status, payload = request_api(
                base_url,
                token,
                "POST",
                "/api/debug/config/backups/restore",
                body=req_body,
                timeout=30.0,
            )
            return print_result(status, payload, args.raw)

        if args.cfg_cmd == "download":
            req_obj: dict[str, Any] = {
                "apply": not args.no_apply,
                "persist": not args.no_persist,
                "backup": not args.no_backup,
            }
            if args.url:
                req_obj["url"] = args.url
            if args.insecure is not None:
                req_obj["insecure"] = args.insecure == "true"
            status, payload = request_api(
                base_url,
                token,
                "POST",
                "/api/debug/config/download",
                body=json.dumps(req_obj).encode("utf-8"),
                timeout=30.0,
            )
            return print_result(status, payload, args.raw)

        yaml_text = Path(args.file).read_text(encoding="utf-8")
        if args.cfg_cmd == "validate":
            status, payload = request_api(
                base_url,
                token,
                "POST",
                "/api/debug/config/validate",
                body=yaml_text.encode("utf-8"),
                content_type="text/yaml; charset=utf-8",
            )
            return print_result(status, payload, args.raw)

        if args.cfg_cmd == "apply":
            req_body = json.dumps(
                {
                    "yaml": yaml_text,
                    "persist": bool(args.persist),
                    "configUrl": args.config_url,
                }
            ).encode("utf-8")
            status, payload = request_api(
                base_url, token, "POST", "/api/debug/config/apply", body=req_body, timeout=30.0
            )
            return print_result(status, payload, args.raw)

    if args.cmd == "settings":
        if args.set_cmd == "get":
            status, payload = request_api(base_url, token, "GET", "/api/debug/settings")
            return print_result(status, payload, args.raw)

        if args.set_cmd == "set":
            updates: dict[str, Any] = {}
            bool_map = [
                ("auto_start", "autoStart"),
                ("show_tab_label", "showTabLabel"),
                ("insecure_ssl", "insecureConfigDownload"),
                ("log_to_file", "logToFile"),
                ("logcat_all", "logToLogcatAll"),
                ("receive", "receivingEnabled"),
                ("forward", "forwardingEnabled"),
                ("wakelock", "wakeLockEnabled"),
                ("wifilock", "wifiLockEnabled"),
            ]
            for attr, field in bool_map:
                val = getattr(args, attr, None)
                if val is not None:
                    updates[field] = val == "true"
            if args.theme is not None:
                updates["themeMode"] = args.theme
            if args.log_level is not None:
                updates["logLevel"] = args.log_level
            if args.max_log_lines is not None:
                updates["maxLogLines"] = args.max_log_lines
            if args.extend_minutes is not None:
                updates["debugApiExtendMinutes"] = args.extend_minutes
            if not updates:
                raise SystemExit("请至少指定一项需要修改的设置参数（可运行 settings set --help 查看）")
            status, payload = request_api(
                base_url,
                token,
                "POST",
                "/api/debug/settings",
                body=json.dumps(updates).encode("utf-8"),
            )
            return print_result(status, payload, args.raw)

    if args.cmd == "action":
        act_obj: dict[str, Any] = {"action": args.name}
        if args.minutes is not None:
            act_obj["minutes"] = args.minutes
        if args.kind is not None:
            act_obj["kind"] = args.kind
        if args.slot is not None:
            act_obj["slot"] = args.slot
        if args.candidate is not None:
            act_obj["candidate"] = args.candidate
        body = json.dumps(act_obj).encode("utf-8")
        status, payload = request_api(base_url, token, "POST", "/api/debug/action", body=body)
        return print_result(status, payload, args.raw)

    if args.cmd == "inject":
        headers: dict[str, str] = {}
        for item in args.header:
            if ":" not in item:
                raise SystemExit(f"无效 --header 格式（应为 Key:Value）: {item}")
            k, v = item.split(":", 1)
            headers[k.strip()] = v.strip()

        req_obj: dict[str, Any] = {
            "source": args.source,
            "headers": headers,
            "dryRun": not args.live,
            "executeCalls": bool(args.execute_calls),
        }
        if args.rule:
            req_obj["ruleName"] = args.rule
        if args.data_file:
            raw_bytes = Path(args.data_file).read_bytes()
            req_obj["dataBase64"] = base64.b64encode(raw_bytes).decode("ascii")
        elif args.data is not None:
            req_obj["data"] = args.data
        if args.yaml:
            req_obj["yaml"] = Path(args.yaml).read_text(encoding="utf-8")

        body = json.dumps(req_obj).encode("utf-8")
        status, payload = request_api(
            base_url, token, "POST", "/api/debug/inject", body=body, timeout=30.0
        )
        return print_result(status, payload, args.raw)

    if args.cmd == "screenshot":
        query = {
            "size": args.size,
            "format": args.format,
            "quality": str(args.quality) if args.quality > 0 else "",
        }
        status, payload = request_api(
            base_url, token, "GET", "/api/debug/screenshot", query=query, timeout=15.0
        )
        if not payload.get("ok"):
            return print_result(status, payload, args.raw)
        data = payload["data"]
        if args.out:
            img_bytes = base64.b64decode(data["base64"])
            out_path = Path(args.out)
            out_path.parent.mkdir(parents=True, exist_ok=True)
            out_path.write_bytes(img_bytes)
            meta = {k: v for k, v in data.items() if k != "base64"}
            meta["savedTo"] = str(out_path.resolve())
            print(json.dumps(meta, ensure_ascii=False, indent=2))
            return 0
        if args.base64_only:
            print(data.get("base64", ""), end="")
            return 0
        return print_result(status, payload, args.raw)

    if args.cmd == "plugins":
        status, payload = request_api(base_url, token, "GET", "/api/debug/plugins")
        return print_result(status, payload, args.raw)

    if args.cmd == "log-files":
        if args.lf_cmd == "list":
            status, payload = request_api(base_url, token, "GET", "/api/debug/log-files")
            return print_result(status, payload, args.raw)
        if args.lf_cmd == "read":
            query = {
                "id": args.id,
                "direction": args.direction,
                "limit": str(args.limit),
                "offset": str(args.offset) if args.offset is not None else "",
            }
            status, payload = request_api(base_url, token, "GET", "/api/debug/log-files/content", query=query)
            if args.plain and payload.get("ok"):
                data = payload["data"]
                print(data.get("content", ""), end="")
                print(
                    f"\n--- range={data.get('startOffset')}..{data.get('endOffset')}/{data.get('fileSize')} "
                    f"before={data.get('hasMoreBefore')} after={data.get('hasMoreAfter')} ---",
                    file=sys.stderr,
                )
                return 0
            return print_result(status, payload, args.raw)
        if args.lf_cmd == "clear":
            body = json.dumps({"id": args.id}).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/log-files/clear", body=body)
            return print_result(status, payload, args.raw)
        if args.lf_cmd == "delete":
            body = json.dumps({"ids": args.ids}).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/log-files/delete", body=body)
            return print_result(status, payload, args.raw)

    if args.cmd == "files":
        if args.files_cmd == "list":
            q = {"root": args.root, "path": args.path}
            status, payload = request_api(base_url, token, "GET", "/api/debug/files/list", query=q)
            return print_result(status, payload, args.raw)
        if args.files_cmd == "delete":
            body = json.dumps({"root": args.root, "path": args.path}).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/files/delete", body=body)
            return print_result(status, payload, args.raw)
        if args.files_cmd == "upload":
            local_path = Path(args.local_file)
            if not local_path.is_file():
                print(f"本地文件不存在: {local_path}", file=sys.stderr)
                return 1
            file_size = local_path.stat().st_size
            qs = urllib.parse.urlencode({"root": args.root, "path": args.path})
            url = f"{base_url.rstrip('/')}/api/debug/files/upload?{qs}"
            with local_path.open("rb") as fh:
                req = urllib.request.Request(
                    url,
                    data=fh,
                    method="POST",
                    headers={
                        "Authorization": f"Bearer {token}",
                        "Content-Type": "application/octet-stream",
                        "Content-Length": str(file_size),
                    },
                )
                try:
                    with urllib.request.urlopen(req, timeout=300.0) as resp:
                        payload = json.loads(resp.read().decode("utf-8"))
                        return print_result(resp.status, payload, args.raw)
                except urllib.error.HTTPError as e:
                    raw_err = e.read().decode("utf-8", errors="replace")
                    try:
                        payload = json.loads(raw_err)
                    except json.JSONDecodeError:
                        payload = {"ok": False, "error": raw_err or str(e)}
                    return print_result(e.code, payload, args.raw)
        if args.files_cmd == "download":
            qs = urllib.parse.urlencode({"root": args.root, "path": args.path})
            url = f"{base_url.rstrip('/')}/api/debug/files/download?{qs}"
            req = urllib.request.Request(
                url,
                method="GET",
                headers={"Authorization": f"Bearer {token}"},
            )
            try:
                out_path = Path(args.out)
                out_path.parent.mkdir(parents=True, exist_ok=True)
                total = 0
                with urllib.request.urlopen(req, timeout=300.0) as resp, out_path.open("wb") as fh:
                    while True:
                        chunk = resp.read(65536)
                        if not chunk:
                            break
                        fh.write(chunk)
                        total += len(chunk)
                print(json.dumps({"out": str(out_path), "size": total}, ensure_ascii=False, indent=2))
                return 0
            except urllib.error.HTTPError as e:
                raw_err = e.read().decode("utf-8", errors="replace")
                print(raw_err or str(e), file=sys.stderr)
                return 1

    if args.cmd == "backup":
        if args.backup_cmd == "export":
            qs = urllib.parse.urlencode({"includePlugins": "true" if args.include_plugins else "false"})
            url = f"{base_url.rstrip('/')}/api/debug/backup/export?{qs}"
            req = urllib.request.Request(
                url,
                method="GET",
                headers={"Authorization": f"Bearer {token}"},
            )
            try:
                out_path = Path(args.out)
                out_path.parent.mkdir(parents=True, exist_ok=True)
                total = 0
                with urllib.request.urlopen(req, timeout=300.0) as resp, out_path.open("wb") as fh:
                    while True:
                        chunk = resp.read(65536)
                        if not chunk:
                            break
                        fh.write(chunk)
                        total += len(chunk)
                    entries = resp.headers.get("X-Backup-Entries")
                print(json.dumps({"out": str(out_path), "size": total, "entries": entries}, ensure_ascii=False, indent=2))
                return 0
            except urllib.error.HTTPError as e:
                print(e.read().decode("utf-8", errors="replace") or str(e), file=sys.stderr)
                return 1
        if args.backup_cmd == "import":
            zip_path = Path(args.zip_file)
            if not zip_path.is_file():
                print(f"备份文件不存在: {zip_path}", file=sys.stderr)
                return 1
            file_size = zip_path.stat().st_size
            url = f"{base_url.rstrip('/')}/api/debug/backup/import"
            with zip_path.open("rb") as fh:
                req = urllib.request.Request(
                    url,
                    data=fh,
                    method="POST",
                    headers={
                        "Authorization": f"Bearer {token}",
                        "Content-Type": "application/zip",
                        "Content-Length": str(file_size),
                    },
                )
                try:
                    with urllib.request.urlopen(req, timeout=300.0) as resp:
                        payload = json.loads(resp.read().decode("utf-8"))
                        return print_result(resp.status, payload, args.raw)
                except urllib.error.HTTPError as e:
                    raw_err = e.read().decode("utf-8", errors="replace")
                    try:
                        payload = json.loads(raw_err)
                    except json.JSONDecodeError:
                        payload = {"ok": False, "error": raw_err or str(e)}
                    return print_result(e.code, payload, args.raw)

    if args.cmd == "tools":
        if args.tools_cmd == "wifi":
            q = {"refresh": "false" if args.no_refresh else "true"}
            status, payload = request_api(base_url, token, "GET", "/api/debug/tools/wifi-scan", query=q)
            return print_result(status, payload, args.raw)
        if args.tools_cmd == "cell":
            q = {"refresh": "false" if args.no_refresh else "true"}
            status, payload = request_api(base_url, token, "GET", "/api/debug/tools/cell-scan", query=q, timeout=15.0)
            return print_result(status, payload, args.raw)
        if args.tools_cmd == "bt":
            if args.bt_action == "start":
                body = json.dumps({"mode": args.mode, "durationMs": args.duration_ms}).encode("utf-8")
                status, payload = request_api(base_url, token, "POST", "/api/debug/tools/bluetooth/start", body=body)
            elif args.bt_action == "stop":
                status, payload = request_api(base_url, token, "POST", "/api/debug/tools/bluetooth/stop", body=b"{}")
            else:
                status, payload = request_api(base_url, token, "GET", "/api/debug/tools/bluetooth")
            return print_result(status, payload, args.raw)
        if args.tools_cmd == "app-check":
            req: dict[str, Any] = {"includeDisabled": bool(args.include_disabled)}
            if args.package_name or args.file_path or args.tcp_port > 0:
                req.update({
                    "packageName": args.package_name,
                    "name": args.name,
                    "filePathTemplate": args.file_path,
                    "maxFileAgeSeconds": args.max_age,
                    "tcpHost": args.tcp_host,
                    "tcpPort": args.tcp_port,
                })
            body = json.dumps(req).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/tools/app-check/run", body=body, timeout=20.0)
            return print_result(status, payload, args.raw)
        if args.tools_cmd == "targets":
            if args.target_action == "delete":
                body = json.dumps({"id": args.id}).encode("utf-8")
                status, payload = request_api(base_url, token, "POST", "/api/debug/tools/app-check/targets/delete", body=body)
            else:
                status, payload = request_api(base_url, token, "GET", "/api/debug/tools/app-check/targets")
            return print_result(status, payload, args.raw)
        if args.tools_cmd == "monitors":
            if args.monitor_action == "list":
                status, payload = request_api(base_url, token, "GET", "/api/debug/tools/app-check/monitors")
            else:
                action_map = {
                    "recheck": "recheck",
                    "test-warning": "test_warning_popup",
                    "test-online": "test_online_popup",
                    "clear-snooze": "clear_snooze",
                }
                req_body: dict[str, Any] = {
                    "inputName": args.monitor_input,
                    "targetId": args.monitor_target,
                    "action": action_map[args.monitor_action],
                    "forcePopup": bool(args.force_popup),
                }
                body = json.dumps(req_body).encode("utf-8")
                status, payload = request_api(
                    base_url,
                    token,
                    "POST",
                    "/api/debug/tools/app-check/monitors/action",
                    body=body,
                    timeout=20.0,
                )
            return print_result(status, payload, args.raw)

    if args.cmd == "script":
        if args.script_cmd == "list":
            status, payload = request_api(base_url, token, "GET", "/api/debug/scripts")
            return print_result(status, payload, args.raw)
        if args.script_cmd == "save":
            content = Path(args.file).read_text(encoding="utf-8")
            req_data: dict[str, Any] = {"name": args.name, "content": content}
            if args.events or args.ssid or args.captive_portal_only:
                req_data["rule"] = {
                    "enabled": True,
                    "events": [e.strip() for e in args.events.split(",") if e.strip()],
                    "ssid": args.ssid or None,
                    "captivePortalOnly": bool(args.captive_portal_only),
                }
            body = json.dumps(req_data).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/scripts/save", body=body)
            return print_result(status, payload, args.raw)
        if args.script_cmd == "delete":
            body = json.dumps({"name": args.name}).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/scripts/delete", body=body)
            return print_result(status, payload, args.raw)
        if args.script_cmd == "run":
            req_data = {"timeoutMs": args.timeout}
            if args.name:
                req_data["name"] = args.name
            if args.code:
                req_data["script"] = args.code
            elif args.file:
                req_data["script"] = Path(args.file).read_text(encoding="utf-8")
            if args.event:
                req_data["event"] = json.loads(args.event)
            body = json.dumps(req_data).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/scripts/run", body=body, timeout=max(20.0, args.timeout / 1000.0 + 10.0))
            return print_result(status, payload, args.raw)

    if args.cmd == "popup" and args.popup_cmd == "test":
        body = json.dumps(json.loads(args.json)).encode("utf-8")
        status, payload = request_api(base_url, token, "POST", "/api/debug/popup/test", body=body, timeout=70.0)
        return print_result(status, payload, args.raw)

    if args.cmd == "wifi-status":
        status, payload = request_api(base_url, token, "GET", "/api/debug/wifi/status")
        return print_result(status, payload, args.raw)

    if args.cmd == "ui":
        if args.ui_cmd == "pages":
            status, payload = request_api(base_url, token, "GET", "/api/debug/ui/pages")
            return print_result(status, payload, args.raw)
        if args.ui_cmd == "open":
            def parse_kv(items: list[str], keep_typed_prefix: bool = False) -> dict[str, Any]:
                out: dict[str, Any] = {}
                for raw in items:
                    if "=" not in raw:
                        raise SystemExit(f"无效参数格式（应为 Key=Value）: {raw}")
                    k, v = raw.split("=", 1)
                    k = k.strip()
                    if v.startswith(("long:", "int:", "bool:", "double:")):
                        out[k] = v if keep_typed_prefix else v.split(":", 1)[1]
                        continue
                    if v.startswith("str:"):
                        out[k] = v[4:]
                        continue
                    low = v.lower()
                    if low == "true":
                        out[k] = True
                    elif low == "false":
                        out[k] = False
                    else:
                        try:
                            out[k] = int(v)
                        except ValueError:
                            out[k] = v
                return out

            req_obj: dict[str, Any] = {
                "page": args.page,
                "replace": not args.no_replace,
                "waitMs": args.wait_ms,
            }
            if args.param:
                req_obj["params"] = parse_kv(args.param, keep_typed_prefix=False)
            if args.extra:
                req_obj["extras"] = parse_kv(args.extra, keep_typed_prefix=True)
            body = json.dumps(req_obj).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/ui/open", body=body, timeout=20.0)
            return print_result(status, payload, args.raw)
        if args.ui_cmd == "back":
            req_obj = {"home": bool(args.home), "waitMs": args.wait_ms}
            if args.tab:
                req_obj["tab"] = args.tab
            body = json.dumps(req_obj).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/ui/back", body=body, timeout=20.0)
            return print_result(status, payload, args.raw)

    if args.cmd == "clipboard":
        if args.clip_cmd == "list":
            query = {
                "q": args.q,
                "contentType": args.type,
                "pinned": "true" if args.pinned else "",
                "limit": str(args.limit),
                "offset": str(args.offset),
                "includeFullContent": "true" if args.full else "",
            }
            status, payload = request_api(base_url, token, "GET", "/api/debug/clipboard/history", query=query)
            return print_result(status, payload, args.raw)
        if args.clip_cmd in ("pin", "unpin"):
            body = json.dumps({"action": args.clip_cmd, "id": args.id}).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/clipboard/action", body=body)
            return print_result(status, payload, args.raw)
        if args.clip_cmd == "delete":
            body = json.dumps({"action": "delete", "ids": args.ids}).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/clipboard/action", body=body)
            return print_result(status, payload, args.raw)
        if args.clip_cmd == "add":
            req_obj = {"action": "add", "content": args.content}
            if args.type:
                req_obj["contentType"] = args.type
            body = json.dumps(req_obj).encode("utf-8")
            status, payload = request_api(base_url, token, "POST", "/api/debug/clipboard/action", body=body)
            return print_result(status, payload, args.raw)

    return 1


if __name__ == "__main__":
    raise SystemExit(main())
