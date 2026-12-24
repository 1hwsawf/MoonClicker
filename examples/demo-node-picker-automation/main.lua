-- 实战模板：无障碍节点树链式查找（M3-5 / M4-7）
-- 适用场景：原生 Android 应用自动化（微信/支付宝/系统设置/签到页），不依赖固定分辨率。
-- 提示：可在悬浮窗「节点」模式点选目标控件后一键复制 node.* 链式代码替换下方查询条件。

local TARGET_KEYWORDS = { "搜索", "Search", "设置", "Settings" }

log("启动无障碍节点链式查找模板...")

-- 1. 遍历演示按 text_contains + clickable 链式查找
local matched_node = nil
for _, kw in ipairs(TARGET_KEYWORDS) do
    local found = node.text_contains(kw):clickable(true):find_one()
    if found then
        matched_node = found
        log(string.format("命中可点击节点: text=%s, id=%s", tostring(found.text), tostring(found.id)))
        break
    end
end

-- 2. 若首轮未命中，使用 wait_for 进行 3 秒超时等待（演示 desc_contains 选择器）
if not matched_node then
    log("首轮未找到关键词按钮，尝试 wait_for 等待常见返回/关闭按钮（3s 超时）...")
    matched_node = node.desc_contains("返回"):wait_for(3000)
end

-- 3. 输出节点边界并执行拟人点击
if matched_node then
    local b = matched_node:bounds()
    if b then
        log(string.format("节点边界: [%d,%d,%d,%d]，中心=(%d,%d)", b.left, b.top, b.right, b.bottom, b.cx, b.cy))
    end
    matched_node:human_click()
    data.set("last_node_click", tostring(matched_node.text or matched_node.desc or "unknown"))
    sleep(600)
else
    -- 4. 兜底输出当前窗口节点树摘要，方便调试
    local ok, windows = pcall(node.dump)
    if ok and type(windows) == "table" then
        log("未命中预设节点，当前可见窗口数=" .. tostring(#windows))
    else
        log("未能拉取无障碍节点树，请确认已开启无障碍服务或 Shizuku")
    end
end

log("无障碍节点链式查找演示结束")
