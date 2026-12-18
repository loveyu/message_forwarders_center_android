import assert from "node:assert/strict"
import { EventEmitter } from "node:events"
import { Readable } from "node:stream"
import test from "node:test"
import {
  MAX_ADB_TARGETS,
  normalizeAdbTarget,
  parseAdbTargetList,
  probeTcpReachable,
  sortAdbSerials,
} from "./adb-reconnect.mjs"
import {
  isProxyRequestPath,
  readJsonBody,
  validateProxyAdminRequest,
} from "./debug-proxy-http.mjs"
import { sanitizeDebugPackage } from "./debug-target-resolver.mjs"

test("validateProxyAdminRequest 放行本机与 RFC1918，拦截公网、跨站与非 JSON POST", () => {
  // 公网与非 RFC1918 IP 直接拒绝
  for (const remoteAddress of ["203.0.113.10", "172.32.0.1", "100.64.0.1"]) {
    assert.equal(
      validateProxyAdminRequest({
        method: "GET",
        headers: { host: "10.11.11.8:17325" },
        socket: { remoteAddress },
      }).statusCode,
      403,
    )
  }

  // RFC1918 私网 IP 放行
  for (const remoteAddress of ["10.11.11.20", "172.16.0.5", "172.31.255.254", "::ffff:192.168.1.20"]) {
    assert.equal(
      validateProxyAdminRequest({
        method: "GET",
        headers: { host: "10.11.11.8:17325" },
        socket: { remoteAddress },
      }).ok,
      true,
    )
  }

  // 跨站 Sec-Fetch-Site 拒绝
  assert.equal(
    validateProxyAdminRequest({
      method: "POST",
      headers: {
        host: "127.0.0.1:17325",
        "sec-fetch-site": "cross-site",
        "content-type": "application/json",
      },
      socket: { remoteAddress: "127.0.0.1" },
    }).statusCode,
    403,
  )

  // 非同源 Origin 拒绝
  assert.equal(
    validateProxyAdminRequest({
      method: "POST",
      headers: {
        host: "127.0.0.1:17325",
        origin: "https://evil.example",
        "content-type": "application/json",
      },
      socket: { remoteAddress: "::ffff:127.0.0.1" },
    }).statusCode,
    403,
  )

  // POST 缺少 application/json Content-Type 拒绝（防 no-cors 简单请求 CSRF）
  assert.equal(
    validateProxyAdminRequest({
      method: "POST",
      headers: {
        host: "127.0.0.1:17325",
        "content-type": "text/plain",
      },
      socket: { remoteAddress: "::1" },
    }).statusCode,
    415,
  )

  // 本机同源 JSON POST 放行
  assert.equal(
    validateProxyAdminRequest({
      method: "POST",
      headers: {
        host: "localhost:17325",
        origin: "http://localhost:17325",
        "sec-fetch-site": "same-origin",
        "content-type": "application/json; charset=utf-8",
      },
      socket: { remoteAddress: "::1" },
    }).ok,
    true,
  )
})

test("isProxyRequestPath 拦截路径归一化穿越", () => {
  assert.equal(isProxyRequestPath("/api/debug/status"), true)
  assert.equal(isProxyRequestPath("/api/debug?foo=1"), true)
  assert.equal(isProxyRequestPath("/api/debug/../etc/passwd"), false)
  assert.equal(isProxyRequestPath("/api/debug/../../secret"), false)
  assert.equal(isProxyRequestPath("/api/debug-other"), false)
})

test("readJsonBody 正确处理正常体、非法 JSON 与 413 超限不销毁连接", async () => {
  const okStream = Readable.from(['{"adbAutoConnect":true}'])
  assert.deepEqual(await readJsonBody(okStream, 1024), { adbAutoConnect: true })

  const badStream = Readable.from(["{bad"])
  await assert.rejects(() => readJsonBody(badStream, 1024), { statusCode: 400 })

  const bigStream = new EventEmitter()
  let destroyed = false
  bigStream.setEncoding = () => {}
  bigStream.destroy = () => {
    destroyed = true
  }
  const promise = readJsonBody(bigStream, 16)
  bigStream.emit("data", "a".repeat(32))
  bigStream.emit("end")
  await assert.rejects(() => promise, { statusCode: 413 })
  assert.equal(destroyed, false)
})

test("ADB 目标规范化、上限、排序与越界端口预检安全", async () => {
  assert.equal(normalizeAdbTarget("15553"), "127.0.0.1:15553")
  assert.equal(normalizeAdbTarget("-evil:5555"), "")
  assert.equal(normalizeAdbTarget("10.0.0.1:70000"), "")

  const many = Array.from({ length: 20 }, (_, i) => `10.0.0.${i + 1}:5555`).join(",")
  assert.equal(parseAdbTargetList(many).length, MAX_ADB_TARGETS)

  assert.deepEqual(
    sortAdbSerials(["127.0.0.1:15553", "10.1.1.2:5555", "USB123"], ["127.0.0.1:15553"]),
    ["USB123", "10.1.1.2:5555", "127.0.0.1:15553"],
  )

  assert.equal(await probeTcpReachable("127.0.0.1:99999", 100), false)
})

test("sanitizeDebugPackage 过滤非法包名防 adb shell 注入", () => {
  assert.equal(sanitizeDebugPackage("info.loveyu.mfca.debug"), "info.loveyu.mfca.debug")
  assert.equal(sanitizeDebugPackage("a.b;id"), "info.loveyu.mfca.debug")
  assert.equal(sanitizeDebugPackage(""), "info.loveyu.mfca.debug")
})
