#ifndef MOONCLICKER_NODE_MODULE_H
#define MOONCLICKER_NODE_MODULE_H

/**
 * `node` 無障礙節點鏈式查詢與超時等待模組（M3-5）。
 *
 * 支援流式鏈式選擇器：
 *   local btn = node.text("確定"):clickable(true):enabled(true):waitFor(5000)
 *   if btn then btn:click() end
 *
 * 與既有 `ui.*` 完全並行、100% 向後相容。
 * 由 registerNode 以 (tree_json, now_ms, decode, sleep, tap, human_tap, swipe, type_text) 初始化。
 */
constexpr const char *kNodeModuleSource = R"lua(
local tree_json, now_ms, decode, sleep, tap_fn, human_tap_fn, swipe_fn, type_fn = ...
local error, ipairs, pairs, pcall, type, tostring, setmetatable =
    error, ipairs, pairs, pcall, type, tostring, setmetatable
local tointeger, min, max = math.tointeger, math.min, math.max
local find, sub, gsub = string.find, string.sub, string.gsub

local DEFAULT_TIMEOUT_MS = 10000
local DEFAULT_STEP_MS = 200

local INTEGER_FIELDS = { "x", "y", "w", "h", "cx", "cy" }

local function ends_with(value, suffix)
    return value ~= nil and #value >= #suffix and sub(value, -#suffix) == suffix
end

local function starts_with(value, prefix)
    return value ~= nil and #value >= #prefix and sub(value, 1, #prefix) == prefix
end

local function contains_plain(value, part)
    return value ~= nil and find(value, part, 1, true) ~= nil
end

local function matches_pattern(value, pattern)
    return value ~= nil and find(value, pattern) ~= nil
end

-- 節點方法表（保留所有原始欄位，並提供 click / bounds / parent / clickableParent / setText 等方法）
local NodeMT = {}
NodeMT.__index = NodeMT

function NodeMT:bounds()
    local x = self.x or 0
    local y = self.y or 0
    local w = self.w or 0
    local h = self.h or 0
    return {
        left = x,
        top = y,
        right = x + w,
        bottom = y + h,
        x = x,
        y = y,
        w = w,
        h = h,
        width = w,
        height = h,
        cx = self.cx or (x + w // 2),
        cy = self.cy or (y + h // 2),
    }
end

function NodeMT:center()
    local x = self.x or 0
    local y = self.y or 0
    local w = self.w or 0
    local h = self.h or 0
    return self.cx or (x + w // 2), self.cy or (y + h // 2)
end

function NodeMT:click(opts)
    local cx, cy = self:center()
    if type(opts) == "table" and opts.human then
        human_tap_fn(cx, cy, opts)
        return true
    end
    tap_fn(cx, cy)
    return true
end

function NodeMT:long_click(duration_ms)
    local cx, cy = self:center()
    local dur = tointeger(duration_ms) or 650
    if dur < 100 then dur = 100 end
    swipe_fn(cx, cy, cx, cy, dur)
    return true
end
NodeMT.longClick = NodeMT.long_click

function NodeMT:set_text(text, clear_or_opts)
    self:click()
    sleep(80)
    if clear_or_opts == nil then
        return type_fn(tostring(text), true)
    end
    return type_fn(tostring(text), clear_or_opts)
end
NodeMT.setText = NodeMT.set_text

function NodeMT:parent()
    return self._parent
end

function NodeMT:clickable_parent()
    local cur = self
    while cur ~= nil do
        if cur.clickable then return cur end
        cur = cur._parent
    end
    return nil
end
NodeMT.clickableParent = NodeMT.clickable_parent

function NodeMT:child_count()
    local ch = self.children
    return ch and #ch or 0
end
NodeMT.childCount = NodeMT.child_count

function NodeMT:child(idx)
    local ch = self.children
    if not ch then return nil end
    return ch[idx]
end

local function normalize_node(n, package, parent, depth, index_in_parent)
    for _, key in ipairs(INTEGER_FIELDS) do
        n[key] = tointeger(n[key]) or n[key]
    end
    n.package = package
    n._parent = parent
    n.depth = depth
    n.index = index_in_parent
    setmetatable(n, NodeMT)
    local children = n.children
    if type(children) == "table" then
        for i, child in ipairs(children) do
            normalize_node(child, package, n, depth + 1, i)
        end
    else
        n.children = {}
    end
end

local function dump_tree(fn)
    local ok, json = pcall(tree_json, fn)
    if not ok then return nil, (gsub(tostring(json), "^node:%d+: ", "")) end
    local windows = decode(json)
    for _, window in ipairs(windows) do
        if window.root then
            normalize_node(window.root, window.package, nil, 0, 1)
        end
    end
    return windows
end

local function match_node(n, criteria)
    for key, want in pairs(criteria) do
        if key == "text" then
            if n.text ~= want then return false end
        elseif key == "text_contains" then
            if not contains_plain(n.text, want) then return false end
        elseif key == "text_starts_with" then
            if not starts_with(n.text, want) then return false end
        elseif key == "text_ends_with" then
            if not ends_with(n.text, want) then return false end
        elseif key == "text_matches" then
            if not matches_pattern(n.text, want) then return false end
        elseif key == "desc" then
            if n.desc ~= want then return false end
        elseif key == "desc_contains" then
            if not contains_plain(n.desc, want) then return false end
        elseif key == "desc_starts_with" then
            if not starts_with(n.desc, want) then return false end
        elseif key == "desc_ends_with" then
            if not ends_with(n.desc, want) then return false end
        elseif key == "desc_matches" then
            if not matches_pattern(n.desc, want) then return false end
        elseif key == "id" then
            local v = n.id
            if v == nil or (v ~= want and not ends_with(v, ":id/" .. want)) then return false end
        elseif key == "id_contains" then
            if not contains_plain(n.id, want) then return false end
        elseif key == "class" then
            local v = n.class
            if v == nil or (v ~= want and not ends_with(v, "." .. want)) then return false end
        elseif key == "package" then
            if n.package ~= want then return false end
        elseif key == "bounds_inside" then
            local x, y, w, h = n.x or 0, n.y or 0, n.w or 0, n.h or 0
            if x < want.x or y < want.y or (x + w) > (want.x + want.w) or (y + h) > (want.y + want.h) then
                return false
            end
        elseif key == "depth" then
            if n.depth ~= want then return false end
        elseif key == "index" then
            if n.index ~= want then return false end
        else
            if n[key] ~= want then return false end
        end
    end
    return true
end

local function walk_node(root, criteria, all, out)
    if match_node(root, criteria) then
        if not all then return root end
        out[#out + 1] = root
    end
    for _, child in ipairs(root.children) do
        local hit = walk_node(child, criteria, all, out)
        if hit then return hit end
    end
    return nil
end

local function search_windows(windows, criteria, all)
    local out = all and {} or nil
    for _, window in ipairs(windows) do
        if window.root then
            local hit = walk_node(window.root, criteria, all, out)
            if hit then return hit end
        end
    end
    if all then return out end
    return nil
end

local function integer_arg(value, default, name, fn)
    if value == nil then return default end
    local n = tointeger(value)
    if n == nil or n < 0 then
        error(fn .. ": " .. name .. " must be a non-negative integer", 3)
    end
    return n
end

-- 鏈式選擇器（每次條件調用返回新副本或更新自身，這裡採用不可變拷貝以支援複用基礎選擇器）
local SelectorMT = {}
SelectorMT.__index = SelectorMT

local function new_selector(seed)
    local criteria = { visible = true }
    if type(seed) == "table" then
        for k, v in pairs(seed) do
            if k == "className" or k == "class_name" then
                criteria.class = v
            elseif k == "packageName" or k == "package_name" then
                criteria.package = v
            else
                criteria[k] = v
            end
        end
    end
    return setmetatable({ _c = criteria }, SelectorMT)
end

local function clone_with(sel, key, value)
    local next_c = {}
    for k, v in pairs(sel._c) do next_c[k] = v end
    next_c[key] = value
    return setmetatable({ _c = next_c }, SelectorMT)
end

local function assert_str(v, fn)
    if type(v) ~= "string" then error(fn .. ": expected string", 3) end
    return v
end

local function assert_bool(v, fn)
    if v == nil then return true end
    if type(v) ~= "boolean" then error(fn .. ": expected boolean", 3) end
    return v
end

-- 條件鏈式方法
function SelectorMT:text(v) return clone_with(self, "text", assert_str(v, "node:text")) end
function SelectorMT:text_contains(v) return clone_with(self, "text_contains", assert_str(v, "node:text_contains")) end
SelectorMT.textContains = SelectorMT.text_contains
function SelectorMT:text_starts_with(v) return clone_with(self, "text_starts_with", assert_str(v, "node:text_starts_with")) end
SelectorMT.textStartsWith = SelectorMT.text_starts_with
function SelectorMT:text_ends_with(v) return clone_with(self, "text_ends_with", assert_str(v, "node:text_ends_with")) end
SelectorMT.textEndsWith = SelectorMT.text_ends_with
function SelectorMT:text_matches(v) return clone_with(self, "text_matches", assert_str(v, "node:text_matches")) end
SelectorMT.textMatches = SelectorMT.text_matches

function SelectorMT:desc(v) return clone_with(self, "desc", assert_str(v, "node:desc")) end
function SelectorMT:desc_contains(v) return clone_with(self, "desc_contains", assert_str(v, "node:desc_contains")) end
SelectorMT.descContains = SelectorMT.desc_contains
function SelectorMT:desc_starts_with(v) return clone_with(self, "desc_starts_with", assert_str(v, "node:desc_starts_with")) end
SelectorMT.descStartsWith = SelectorMT.desc_starts_with
function SelectorMT:desc_ends_with(v) return clone_with(self, "desc_ends_with", assert_str(v, "node:desc_ends_with")) end
SelectorMT.descEndsWith = SelectorMT.desc_ends_with
function SelectorMT:desc_matches(v) return clone_with(self, "desc_matches", assert_str(v, "node:desc_matches")) end
SelectorMT.descMatches = SelectorMT.desc_matches

function SelectorMT:id(v) return clone_with(self, "id", assert_str(v, "node:id")) end
function SelectorMT:id_contains(v) return clone_with(self, "id_contains", assert_str(v, "node:id_contains")) end
SelectorMT.idContains = SelectorMT.id_contains

function SelectorMT:class_name(v) return clone_with(self, "class", assert_str(v, "node:class_name")) end
SelectorMT.className = SelectorMT.class_name
function SelectorMT:package_name(v) return clone_with(self, "package", assert_str(v, "node:package_name")) end
SelectorMT.packageName = SelectorMT.package_name

function SelectorMT:clickable(v) return clone_with(self, "clickable", assert_bool(v, "node:clickable")) end
function SelectorMT:long_clickable(v) return clone_with(self, "long_clickable", assert_bool(v, "node:long_clickable")) end
SelectorMT.longClickable = SelectorMT.long_clickable
function SelectorMT:checkable(v) return clone_with(self, "checkable", assert_bool(v, "node:checkable")) end
function SelectorMT:checked(v) return clone_with(self, "checked", assert_bool(v, "node:checked")) end
function SelectorMT:enabled(v) return clone_with(self, "enabled", assert_bool(v, "node:enabled")) end
function SelectorMT:focusable(v) return clone_with(self, "focusable", assert_bool(v, "node:focusable")) end
function SelectorMT:focused(v) return clone_with(self, "focused", assert_bool(v, "node:focused")) end
function SelectorMT:selected(v) return clone_with(self, "selected", assert_bool(v, "node:selected")) end
function SelectorMT:scrollable(v) return clone_with(self, "scrollable", assert_bool(v, "node:scrollable")) end
function SelectorMT:editable(v) return clone_with(self, "editable", assert_bool(v, "node:editable")) end
function SelectorMT:visible(v) return clone_with(self, "visible", assert_bool(v, "node:visible")) end

function SelectorMT:depth(n)
    local d = tointeger(n)
    if d == nil or d < 0 then error("node:depth: expected non-negative integer", 2) end
    return clone_with(self, "depth", d)
end

function SelectorMT:index(n)
    local idx = tointeger(n)
    if idx == nil or idx < 1 then error("node:index: expected positive integer (1-based)", 2) end
    return clone_with(self, "index", idx)
end

function SelectorMT:bounds_inside(x, y, w, h)
    local bx, by, bw, bh = tointeger(x), tointeger(y), tointeger(w), tointeger(h)
    if not (bx and by and bw and bh) or bw <= 0 or bh <= 0 then
        error("node:bounds_inside: expected (x, y, w, h) with positive w, h", 2)
    end
    return clone_with(self, "bounds_inside", { x = bx, y = by, w = bw, h = bh })
end
SelectorMT.boundsInside = SelectorMT.bounds_inside

-- 終端查詢與等待方法
function SelectorMT:find_one()
    local windows, err = dump_tree("node.find_one")
    if not windows then error(err, 2) end
    return search_windows(windows, self._c, false)
end
SelectorMT.findOne = SelectorMT.find_one

function SelectorMT:find_all()
    local windows, err = dump_tree("node.find_all")
    if not windows then error(err, 2) end
    return search_windows(windows, self._c, true)
end
SelectorMT.findAll = SelectorMT.find_all
SelectorMT.find = SelectorMT.find_all

function SelectorMT:exists()
    return self:find_one() ~= nil
end

function SelectorMT:count()
    return #self:find_all()
end

function SelectorMT:wait_for(timeout_ms, step_ms)
    local timeout = integer_arg(timeout_ms, DEFAULT_TIMEOUT_MS, "timeout_ms", "node:wait_for")
    local step = integer_arg(step_ms, DEFAULT_STEP_MS, "step_ms", "node:wait_for")
    local deadline = now_ms() + timeout
    while true do
        local started = now_ms()
        local windows, err = dump_tree("node.wait_for")
        if not windows then error(err, 2) end
        local hit = search_windows(windows, self._c, false)
        if hit then return hit end
        local remaining = deadline - now_ms()
        if remaining <= 0 then return nil end
        local pause = min(started + step - now_ms(), remaining)
        if pause > 0 then sleep(pause) end
    end
end
SelectorMT.waitFor = SelectorMT.wait_for

function SelectorMT:wait_gone(timeout_ms, step_ms)
    local timeout = integer_arg(timeout_ms, DEFAULT_TIMEOUT_MS, "timeout_ms", "node:wait_gone")
    local step = integer_arg(step_ms, DEFAULT_STEP_MS, "step_ms", "node:wait_gone")
    local deadline = now_ms() + timeout
    while true do
        local started = now_ms()
        local windows, err = dump_tree("node.wait_gone")
        if not windows then error(err, 2) end
        local hit = search_windows(windows, self._c, false)
        if hit == nil then return true end
        local remaining = deadline - now_ms()
        if remaining <= 0 then return false end
        local pause = min(started + step - now_ms(), remaining)
        if pause > 0 then sleep(pause) end
    end
end
SelectorMT.waitGone = SelectorMT.wait_gone

function SelectorMT:click(timeout_ms, opts)
    local target = (timeout_ms ~= nil and timeout_ms > 0)
        and self:wait_for(timeout_ms)
        or self:find_one()
    if not target then return false end
    local clickable = target.clickable and target or (target:clickable_parent() or target)
    return clickable:click(opts)
end

-- 子樹查詢（在單一節點內部繼續檢索）
function NodeMT:find_one(selector)
    local sel = (type(selector) == "table" and selector._c) and selector or new_selector(
        type(selector) == "string" and { text = selector } or selector
    )
    return walk_node(self, sel._c, false, nil)
end
NodeMT.findOne = NodeMT.find_one

function NodeMT:find_all(selector)
    local sel = (type(selector) == "table" and selector._c) and selector or new_selector(
        type(selector) == "string" and { text = selector } or selector
    )
    local out = {}
    walk_node(self, sel._c, true, out)
    return out
end
NodeMT.findAll = NodeMT.find_all

-- 頂層 `node` 模組入口
local node = {}

function node.select(seed)
    return new_selector(seed)
end

function node.dump()
    local windows, err = dump_tree("node.dump")
    if not windows then error(err, 2) end
    return windows
end

local ENTRY_METHODS = {
    "text", "text_contains", "textContains", "text_starts_with", "textStartsWith",
    "text_ends_with", "textEndsWith", "text_matches", "textMatches",
    "desc", "desc_contains", "descContains", "desc_starts_with", "descStartsWith",
    "desc_ends_with", "descEndsWith", "desc_matches", "descMatches",
    "id", "id_contains", "idContains",
    "class_name", "className", "package_name", "packageName",
    "clickable", "long_clickable", "longClickable", "checkable", "checked",
    "enabled", "focusable", "focused", "selected", "scrollable", "editable",
    "visible", "depth", "index", "bounds_inside", "boundsInside",
}

for _, name in ipairs(ENTRY_METHODS) do
    node[name] = function(...)
        local sel = new_selector()
        return sel[name](sel, ...)
    end
end

return node
)lua";

#endif // MOONCLICKER_NODE_MODULE_H
