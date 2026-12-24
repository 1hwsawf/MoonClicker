-- 实战模板：多点找色 + 拟人化防检测触控（M3-1 / M3-6）
-- 适用场景：游戏日常按钮检测、状态栏红点识别、防固定坐标检测点击与滑动。
-- 提示：可使用悬浮窗「取色」模式采点并一键复制偏移串替换下方 TARGET_PATTERN。

local W, H = screen.width, screen.height

-- 1. 配置区（可按需修改）
local SEARCH_ROI = { 0, math.floor(H * 0.15), W, math.floor(H * 0.70) }
local BASE_HEX = "0x34D399"
-- 相对主点的偏移特征串：dx|dy|0xRRGGBB（多点用逗号分隔）
local OFFSET_PATTERN = "12|0|0x34D399,0|12|0x10B981,-8|8|0x059669"
local TOLERANCE = 24
local MAX_ROUNDS = 5

-- 2. 读取持久化累计次数（重启后自动恢复）
local total_hits = tonumber(data.get("total_hits")) or 0
log(string.format("启动多点找色模板 (%dx%d)，历史累计命中=%d", W, H, total_hits))

-- 3. 演示实时取色与色差计算
local center_x, center_y = W // 2, H // 2
local r, g, b = color.get(center_x, center_y)
if r then
    local hex = color.hex(r, g, b)
    local diff = color.diff(hex, BASE_HEX)
    log(string.format("中心点 (%d,%d) 色值=%s，与目标色差=%d", center_x, center_y, hex, diff))
end

-- 4. 循环多点找色 + 拟人化点击与滑动
for round = 1, MAX_ROUNDS do
    local t0 = os.clock()
    local hit = color.find(BASE_HEX, OFFSET_PATTERN, {
        roi = SEARCH_ROI,
        tolerance = TOLERANCE,
    })
    local cost_ms = math.floor((os.clock() - t0) * 1000)

    if hit then
        total_hits = total_hits + 1
        data.set("total_hits", total_hits)
        log(string.format("[第%d轮] find_color 命中 (%d,%d) 耗时 %dms，执行拟人点击", round, hit.x, hit.y, cost_ms))
        -- 在命中点附近 8px 高斯随机偏移拟人点击
        input.human_tap(hit.x, hit.y, 8)
        sleep(900)
    else
        log(string.format("[第%d轮] find_color 未命中 耗时 %dms，执行三阶贝塞尔拟人上滑翻页", round, cost_ms))
        input.human_swipe(
            math.floor(W * 0.52), math.floor(H * 0.74),
            math.floor(W * 0.48), math.floor(H * 0.30),
            420
        )
        sleep(1200)
    end
end

log("多点找色与拟人触控演示结束，累计命中=" .. tostring(total_hits))
