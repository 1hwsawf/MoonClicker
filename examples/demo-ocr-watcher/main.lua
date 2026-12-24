-- 实战模板：OCR 文字识别 + 多状态并发监控（需在设置页启用 OCR 组件）
-- 适用场景：自动跳过确认弹窗、识别奖励领取文案、检测断线重连提示。

local W, H = screen.width, screen.height

-- 将识别区域收敛到屏幕中下部常见弹窗区，可显著降低单次 OCR 耗时
local DIALOG_ROI = {
    math.floor(W * 0.08),
    math.floor(H * 0.30),
    math.floor(W * 0.84),
    math.floor(H * 0.55),
}

local TARGET_RULES = {
    { text = "领取", roi = DIALOG_ROI },
    { text = "确定", roi = DIALOG_ROI },
    { text = "跳过", roi = DIALOG_ROI },
    { text = "重新连接", roi = DIALOG_ROI },
}

local MAX_CHECKS = 6
local TIMEOUT_MS = 3000

log(string.format("启动 OCR 监控模板 (%dx%d)，监控规则数=%d", W, H, #TARGET_RULES))

local handled = 0
for step = 1, MAX_CHECKS do
    local t0 = os.clock()
    local idx, hit = vision.wait_any(TARGET_RULES, TIMEOUT_MS)
    local cost_ms = math.floor((os.clock() - t0) * 1000)

    if idx and hit then
        handled = handled + 1
        local matched_text = hit.text or TARGET_RULES[idx].text
        log(string.format("[第%d轮] OCR 命中[%s] 中心(%d,%d) 耗时 %dms", step, matched_text, hit.cx, hit.cy, cost_ms))
        data.set("last_ocr_hit", matched_text)

        if idx == 4 then
            device.notify("OCR 监控告警", "检测到断线重连弹窗，已尝试自动点击恢复")
        end
        input.human_tap(hit.cx, hit.cy, 6)
        sleep(1000)
    else
        log(string.format("[第%d轮] OCR 巡检无目标 耗时 %dms", step, cost_ms))
        sleep(800)
    end
end

log("OCR 监控模板运行完成，本轮处理弹窗数=" .. tostring(handled))
