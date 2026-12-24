-- 实战模板：HTTP 远程配置拉取 + Webhook 任务状态上报（搭配 M8-3 Keystore 凭据加密）
-- 适用场景：集中化任务参数下发、定时任务完成通知（飞书/钉钉/企业微信/Bark/自建服务）。

local CONFIG_URL = data.get("remote_config_url") or "https://httpbin.org/json"
local WEBHOOK_URL = data.get("webhook_url") or ""
-- 键名包含 token/secret/webhook 时，ScriptKvStore 会自动通过 Android Keystore AES-256-GCM 加密落盘
local API_TOKEN = data.get("api_token") or ""

log("启动 HTTP 同步与状态上报模板，配置地址=" .. CONFIG_URL)

-- 1. 拉取远程配置
local resp = http.get(CONFIG_URL, {
    headers = {
        ["Accept"] = "application/json",
        ["Authorization"] = API_TOKEN ~= "" and ("Bearer " .. API_TOKEN) or "",
    },
})

if resp and resp.status and resp.status >= 200 and resp.status < 300 then
    log(string.format("HTTP GET 成功 (status=%d, body=%d bytes)", resp.status, #(resp.body or "")))
    local ok, parsed = pcall(cjson.decode, resp.body or "{}")
    if ok and type(parsed) == "table" then
        data.set("last_sync_ok", true)
        log("远程 JSON 解析成功")
    else
        log("远程响应非标准 JSON，跳过解析")
    end
else
    local code = resp and resp.status or -1
    log("HTTP GET 失败，状态码=" .. tostring(code))
end

-- 2. 采集设备电量与屏幕状态并按需推送 Webhook
local battery = device.battery()
local level = type(battery) == "table" and (battery.level or -1) or -1
local payload = cjson.encode({
    event = "moonclicker_heartbeat",
    screen = string.format("%dx%d", screen.width, screen.height),
    battery_level = level,
    timestamp = os.time(),
})

if WEBHOOK_URL ~= "" then
    local post_resp = http.post(WEBHOOK_URL, payload, {
        headers = {
            ["Content-Type"] = "application/json",
        },
    })
    log("Webhook 推送结果 status=" .. tostring(post_resp and post_resp.status or -1))
else
    log("未配置 webhook_url（可通过 data.set('webhook_url', 'https://...') 开启推送），已生成负载: " .. payload)
end
