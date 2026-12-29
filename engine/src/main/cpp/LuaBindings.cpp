#include "LuaBindings.h"
#include "HumanTouch.h"
#include "ColorUtils.h"
#include "JsonString.h"
#include "ScriptRuntime.h"
#include "UiModule.h"
#include "NodeModule.h"

#include <android/keycodes.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <chrono>
#include <sstream>
#include <string>
#include <vector>

namespace {

constexpr long kDefaultWaitTimeoutMs = 10000;
constexpr long kDefaultTapHoldMs = 50;
constexpr long kDefaultSwipeDurationMs = 300;
/** vision.wait 的輪詢上限——沒有新影格時也要定期回來檢查逾時與停止旗標。 */
constexpr long kWaitPollMs = 200;

ScriptRuntime *self(lua_State *L) {
    return static_cast<ScriptRuntime *>(lua_touserdata(L, lua_upvalueindex(1)));
}

long nowMs() {
    return static_cast<long>(std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count());
}

[[noreturn]] void raiseStopped(lua_State *L) {
    luaL_error(L, "script stopped");
    std::abort();  // luaL_error 不會回來，這行只是讓編譯器知道
}

// --- Lua 值 → C++ ---------------------------------------------------------

/** 讀出 `{x, y, w, h}` 或 `{x = .., y = .., w = .., h = ..}`。 */
bool readRect(lua_State *L, int index, cv::Rect &out) {
    if (!lua_istable(L, index)) return false;

    auto field = [&](const char *name, int arrayIndex) -> int {
        lua_getfield(L, index, name);
        if (!lua_isnumber(L, -1)) {
            lua_pop(L, 1);
            lua_rawgeti(L, index, arrayIndex);
        }
        int value = static_cast<int>(lua_tointeger(L, -1));
        lua_pop(L, 1);
        return value;
    };

    out.x = field("x", 1);
    out.y = field("y", 2);
    out.width = field("w", 3);
    out.height = field("h", 4);
    return out.width > 0 && out.height > 0;
}

/**
 * 讀出一個 vision request。接受完整的 table，或只給圖片路徑的字串簡寫。
 * 路徑相對腳本資料夾解析。`image` 與 `text` 擇一；`scale`/`gray` 只用於模板。
 */
VisionRequest readRequest(lua_State *L, int index, ScriptRuntime *runtime) {
    VisionRequest request;

    if (lua_isstring(L, index)) {
        request.imagePath = runtime->vision().resolvePath(lua_tostring(L, index));
        return request;
    }

    luaL_checktype(L, index, LUA_TTABLE);

    lua_getfield(L, index, "image");
    bool hasImage = lua_isstring(L, -1);
    if (hasImage) request.imagePath = runtime->vision().resolvePath(lua_tostring(L, -1));
    lua_pop(L, 1);

    lua_getfield(L, index, "text");
    bool hasText = lua_isstring(L, -1);
    if (hasText) request.text = lua_tostring(L, -1);
    lua_pop(L, 1);

    if (hasImage == hasText) {
        luaL_error(L, "vision request needs exactly one of `image` (a path relative to the script) or `text`");
    }
    if (hasText && request.text.empty()) {
        luaL_error(L, "vision request `text` must not be empty");
    }

    lua_getfield(L, index, "threshold");
    if (lua_isnumber(L, -1)) request.threshold = lua_tonumber(L, -1);
    lua_pop(L, 1);

    lua_getfield(L, index, "scale");
    if (!lua_isnil(L, -1) && hasText) luaL_error(L, "`scale` only applies to image requests");
    if (lua_isnumber(L, -1)) {
        double scale = lua_tonumber(L, -1);
        if (scale > 0.0 && scale <= 1.0) request.scale = scale;
    }
    lua_pop(L, 1);

    lua_getfield(L, index, "gray");
    if (!lua_isnil(L, -1) && hasText) luaL_error(L, "`gray` only applies to image requests");
    if (lua_isboolean(L, -1)) request.gray = lua_toboolean(L, -1);
    lua_pop(L, 1);

    lua_getfield(L, index, "exact");
    if (!lua_isnil(L, -1) && hasImage) luaL_error(L, "`exact` only applies to text requests");
    if (lua_isboolean(L, -1)) request.exact = lua_toboolean(L, -1);
    lua_pop(L, 1);

    lua_getfield(L, index, "roi");
    request.hasRoi = readRect(L, lua_gettop(L), request.roi);
    lua_pop(L, 1);

    return request;
}

void pushHit(lua_State *L, const VisionHit &hit) {
    lua_newtable(L);
    auto set = [&](const char *name, double value) {
        lua_pushnumber(L, value);
        lua_setfield(L, -2, name);
    };
    set("x", hit.x);
    set("y", hit.y);
    set("w", hit.w);
    set("h", hit.h);
    set("cx", hit.cx);
    set("cy", hit.cy);
    set("confidence", hit.confidence);
    if (!hit.text.empty()) {
        lua_pushstring(L, hit.text.c_str());
        lua_setfield(L, -2, "text");
    }
    if (hit.matchedScale > 0.0) {
        set("matched_scale", hit.matchedScale);
    }
}

/** `vision.read`/`read_lines` 的一項（TextLine）：confidence 是 OCR 的信心度。 */
void pushTextLine(lua_State *L, const OcrLine &line) {
    lua_newtable(L);
    lua_pushstring(L, line.text.c_str());
    lua_setfield(L, -2, "text");
    auto set = [&](const char *name, double value) {
        lua_pushnumber(L, value);
        lua_setfield(L, -2, name);
    };
    set("confidence", line.confidence);
    set("x", line.box.x);
    set("y", line.box.y);
    set("w", line.box.width);
    set("h", line.box.height);
    set("cx", line.box.x + line.box.width / 2.0);
    set("cy", line.box.y + line.box.height / 2.0);
}

/** 把這一輪的比對結果回報給 Kotlin，讓 Scripts UI 看得到最後一次比對發生了什麼。 */
void reportHits(ScriptRuntime *runtime, const std::vector<VisionRequest> &requests,
                const std::vector<VisionHit> &hits) {
    std::ostringstream out;
    out << '[';
    for (size_t i = 0; i < hits.size(); i++) {
        const VisionHit &hit = hits[i];
        if (i > 0) out << ',';
        const std::string &name = requests[i].isText() ? "text:" + requests[i].text : requests[i].imagePath;
        out << "{\"name\":" << jsonString(name)
            << ",\"found\":" << (hit.found ? "true" : "false")
            << ",\"x\":" << hit.x << ",\"y\":" << hit.y
            << ",\"width\":" << hit.w << ",\"height\":" << hit.h
            << ",\"cx\":" << hit.cx << ",\"cy\":" << hit.cy
            << ",\"confidence\":" << hit.confidence << '}';
    }
    out << ']';
    runtime->pushEvent(EngineEventType::VISION_RESULT, out.str());
}

void requireVision(lua_State *L, ScriptRuntime *runtime) {
    if (runtime->isPhysicalDisplay() && !runtime->isMirrorActive(L)) {
        luaL_error(L, "vision on physical display requires active mirror (call screen.start_mirror() first)");
    }
    if (!runtime->hasVision()) {
        luaL_error(L, "vision is unavailable: run the script on a virtual display or call screen.start_mirror() on physical display");
    }
    runtime->awaitFirstFrameIfPending();
}

void requireInput(lua_State *L, ScriptRuntime *runtime) {
    if (runtime->isPhysicalDisplay() && !runtime->isMirrorActive(L)) {
        luaL_error(L, "input on physical display requires active mirror (call screen.start_mirror() first)");
    }
}

/** 有文字請求時載入 OCR；未安裝或載入失敗直接報錯。沒有文字請求回傳 null。 */
Ocr *ocrFor(lua_State *L, ScriptRuntime *runtime, const std::vector<VisionRequest> &requests) {
    bool anyText = std::any_of(requests.begin(), requests.end(),
                               [](const VisionRequest &r) { return r.isText(); });
    if (!anyText) return nullptr;
    std::string error;
    Ocr *ocr = runtime->ocr(error);
    if (ocr == nullptr) luaL_error(L, "%s", error.c_str());
    return ocr;
}

/**
 * 把 [body] 拋出的 C++ 例外（ORT 以例外回報錯誤）轉成帶訊息的 Lua error。讓它直接穿出 binding
 * 的話，Lua 的 `catch (...)` 會把它當成一個沒有錯誤物件的錯誤，腳本看不到原因。
 */
template<typename Body>
void guarded(lua_State *L, Body body) {
    std::string error;
    try {
        body();
        return;
    } catch (const std::exception &e) {
        error = e.what();
    }
    luaL_error(L, "OCR failed: %s", error.c_str());
}

/** 比對一次，把第一個命中的結果推上堆疊。@return 命中的 request 索引，沒有就回傳 -1。 */
int matchOnce(lua_State *L, ScriptRuntime *runtime, const std::vector<VisionRequest> &requests, Ocr *ocr) {
    std::vector<VisionHit> hits;
    guarded(L, [&] { hits = runtime->vision().match(requests, ocr); });
    reportHits(runtime, requests, hits);

    for (size_t i = 0; i < hits.size(); i++) {
        if (hits[i].found) {
            pushHit(L, hits[i]);
            return static_cast<int>(i);
        }
    }
    return -1;
}

/**
 * wait 系列共用的輪詢：每張新影格呼叫一次 [attempt]，它回傳 true 就停，或撐到 [timeoutMs] 為止。
 * @param stepMs 兩次呼叫開始的最小間隔；0 表示每張新影格都呼叫。
 * @return attempt 是否回傳過 true。
 */
template<typename Attempt>
bool pollFrames(lua_State *L, ScriptRuntime *runtime, long timeoutMs, long stepMs, Attempt attempt) {
    long deadline = nowMs() + std::max(0L, timeoutMs);
    // 同一張影格看過就不再看：畫面靜止時 distributor 不送新影格，重比只會得到同樣的結果。
    bool attempted = false;
    uint64_t matched = 0;

    while (true) {
        if (!runtime->isRunning()) raiseStopped(L);

        long attemptStart = nowMs();
        uint64_t seen = runtime->vision().frameCounter();
        // 還沒收到第一張有效影格前不呼叫 attempt()，避免 wait_until 內 get_color 讀到空幀返回 nil。
        if (seen > 0 && (!attempted || seen != matched)) {
            if (attempt()) return true;
            attempted = true;
            matched = seen;
        }

        long remaining = deadline - nowMs();
        if (remaining <= 0) return false;

        if (stepMs > 0) {
            long pause = std::min(attemptStart + stepMs - nowMs(), remaining);
            if (pause > 0 && !runtime->interruptibleSleep(pause)) raiseStopped(L);
            remaining = deadline - nowMs();
            // 睡到 deadline 就直接回迴圈頂端做最後一次，與不帶 step 時逾時前的最後一次一致。
            if (remaining <= 0) continue;
        }

        // 等新影格；逾時就回到迴圈頂端重新檢查 deadline 與停止旗標。
        runtime->vision().waitForFrameAfter(seen, std::min(remaining, kWaitPollMs));
    }
}

/**
 * 比對到第一個命中就停，或撐到 [timeoutMs] 為止。
 * @return 命中的 request 索引，沒有就回傳 -1。
 */
int matchUntil(lua_State *L, ScriptRuntime *runtime, const std::vector<VisionRequest> &requests,
               long timeoutMs, long stepMs) {
    Ocr *ocr = ocrFor(L, runtime, requests);
    int index = -1;
    pollFrames(L, runtime, timeoutMs, stepMs, [&] {
        index = matchOnce(L, runtime, requests, ocr);
        return index >= 0;
    });
    return index;
}

/** wait_until 的 fn 執行期間影格是固定的，在裡面等新影格永遠等不到。 */
void rejectInsideWaitUntil(lua_State *L, ScriptRuntime *runtime, const char *function) {
    if (runtime->vision().isFramePinned()) {
        luaL_error(L, "%s cannot be called inside vision.wait_until", function);
    }
}

/** 解構時解除固定：fn 拋錯（含停止）時 Lua 的錯誤是 C++ 例外，一樣會經過這裡。 */
class FramePin {
public:
    explicit FramePin(VisionMatcher &vision) : vision(vision) { vision.pinFrame(); }
    ~FramePin() { vision.unpinFrame(); }
    FramePin(const FramePin &) = delete;
    FramePin &operator=(const FramePin &) = delete;

private:
    VisionMatcher &vision;
};

/** 讀出 `requests` 陣列；空陣列直接報錯，錯誤訊息帶上呼叫的函式名。 */
std::vector<VisionRequest> readRequestList(lua_State *L, int index, ScriptRuntime *runtime,
                                           const char *function) {
    luaL_checktype(L, index, LUA_TTABLE);

    std::vector<VisionRequest> requests;
    auto count = static_cast<int>(lua_rawlen(L, index));
    for (int i = 1; i <= count; i++) {
        lua_rawgeti(L, index, i);
        requests.push_back(readRequest(L, lua_gettop(L), runtime));
        lua_pop(L, 1);
    }
    if (requests.empty()) {
        luaL_error(L, "%s needs at least one request", function);
    }
    return requests;
}

long readTimeout(lua_State *L, int index) {
    return static_cast<long>(luaL_optinteger(L, index, kDefaultWaitTimeoutMs));
}

long readStep(lua_State *L, int index) {
    auto step = static_cast<long>(luaL_optinteger(L, index, 0));
    luaL_argcheck(L, step >= 0, index, "step_ms must not be negative");
    return step;
}

/** matchOnce/matchUntil 已把命中的 table 推上堆疊；索引放前面，回傳 index, hit。 */
int pushIndexedHit(lua_State *L, int index) {
    if (index < 0) {
        lua_pushnil(L);
        return 1;
    }
    lua_pushinteger(L, index + 1);
    lua_insert(L, -2);
    return 2;
}

// --- 全域 ------------------------------------------------------------------

int lua_log(lua_State *L) {
    int count = lua_gettop(L);
    std::string message;
    for (int i = 1; i <= count; i++) {
        if (i > 1) message += '\t';
        if (lua_isstring(L, i)) {
            message += lua_tostring(L, i);
        } else {
            luaL_tolstring(L, i, nullptr);
            message += lua_tostring(L, -1);
            lua_pop(L, 1);
        }
    }
    __android_log_print(ANDROID_LOG_DEBUG, "LuaScript", "%s", message.c_str());

    ScriptRuntime *runtime = self(L);
    LocalRef<jstring> jMessage(runtime->env(), runtime->env()->NewStringUTF(message.c_str()));
    runtime->hostVoid(L, "log", runtime->host().log, jMessage.get());
    return 0;
}

int lua_sleep(lua_State *L) {
    auto ms = static_cast<long>(luaL_checkinteger(L, 1));
    if (!self(L)->interruptibleSleep(ms)) raiseStopped(L);
    return 0;
}

// --- screen ----------------------------------------------------------------

int lua_screen_start_mirror(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    lua_pushboolean(L, runtime->startMirror(L));
    return 1;
}

int lua_screen_stop_mirror(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    lua_pushboolean(L, runtime->stopMirror(L));
    return 1;
}

/**
 * `screen` 走 __index 而不是固定值：`has_vision`/`is_mirror_active` 確實是即時算的。
 * `width`/`height`/`rotation` 這三個其實整場執行都固定（見 VisionMatcher 的建構子），
 * 用同一條路徑只是因為都是唯讀屬性，不是因為它們會變。
 */
int lua_screen_index(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *key = luaL_checkstring(L, 2);

    int width = 0, height = 0;
    runtime->vision().logicalSize(width, height);

    if (strcmp(key, "width") == 0) {
        lua_pushinteger(L, width);
    } else if (strcmp(key, "height") == 0) {
        lua_pushinteger(L, height);
    } else if (strcmp(key, "rotation") == 0) {
        lua_pushinteger(L, runtime->vision().rotation());
    } else if (strcmp(key, "has_vision") == 0) {
        lua_pushboolean(L, runtime->hasVision());
    } else if (strcmp(key, "is_mirror_active") == 0) {
        lua_pushboolean(L, runtime->isMirrorActive(L));
    } else {
        lua_pushnil(L);
    }
    return 1;
}

// --- vision ----------------------------------------------------------------

// 請求先解析再檢查影格來源：參數寫錯時不論跑在哪裡都報同一個錯。

int lua_vision_find(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    std::vector<VisionRequest> requests{readRequest(L, 1, runtime)};
    requireVision(L, runtime);
    if (matchOnce(L, runtime, requests, ocrFor(L, runtime, requests)) < 0) {
        lua_pushnil(L);
    }
    return 1;
}

MultiScaleRequest readMultiScaleRequest(lua_State *L, int index, int optsIndex, ScriptRuntime *runtime) {
    MultiScaleRequest req;
    int tableIdx = 0;

    if (lua_isstring(L, index)) {
        req.imagePath = runtime->vision().resolvePath(lua_tostring(L, index));
        if (optsIndex > 0 && lua_istable(L, optsIndex)) {
            tableIdx = optsIndex;
        }
    } else if (lua_istable(L, index)) {
        tableIdx = index;
        lua_getfield(L, index, "image");
        if (!lua_isstring(L, -1)) {
            lua_pop(L, 1);
            luaL_error(L, "vision.find_image_multi_scale requires `image` path");
        }
        req.imagePath = runtime->vision().resolvePath(lua_tostring(L, -1));
        lua_pop(L, 1);
    } else {
        luaL_argerror(L, index, "expected image path string or options table");
    }

    if (tableIdx > 0) {
        lua_getfield(L, tableIdx, "threshold");
        if (lua_isnumber(L, -1)) req.threshold = lua_tonumber(L, -1);
        lua_pop(L, 1);

        lua_getfield(L, tableIdx, "min_scale");
        if (lua_isnumber(L, -1)) req.minScale = lua_tonumber(L, -1);
        lua_pop(L, 1);

        lua_getfield(L, tableIdx, "max_scale");
        if (lua_isnumber(L, -1)) req.maxScale = lua_tonumber(L, -1);
        lua_pop(L, 1);

        lua_getfield(L, tableIdx, "steps");
        if (lua_isnumber(L, -1)) req.steps = static_cast<int>(lua_tointeger(L, -1));
        lua_pop(L, 1);

        lua_getfield(L, tableIdx, "base_width");
        if (lua_isnumber(L, -1)) req.baseWidth = static_cast<int>(lua_tointeger(L, -1));
        lua_pop(L, 1);

        lua_getfield(L, tableIdx, "base_height");
        if (lua_isnumber(L, -1)) req.baseHeight = static_cast<int>(lua_tointeger(L, -1));
        lua_pop(L, 1);

        lua_getfield(L, tableIdx, "gray");
        if (lua_isboolean(L, -1)) req.gray = lua_toboolean(L, -1) != 0;
        lua_pop(L, 1);

        lua_getfield(L, tableIdx, "early_stop");
        if (lua_isboolean(L, -1)) req.earlyStop = lua_toboolean(L, -1) != 0;
        lua_pop(L, 1);

        lua_getfield(L, tableIdx, "use_scale_cache");
        if (lua_isboolean(L, -1)) req.useScaleCache = lua_toboolean(L, -1) != 0;
        lua_pop(L, 1);

        lua_getfield(L, tableIdx, "roi");
        req.hasRoi = readRect(L, lua_gettop(L), req.roi);
        lua_pop(L, 1);

        lua_getfield(L, tableIdx, "scales");
        if (lua_istable(L, -1)) {
            lua_Integer len = static_cast<lua_Integer>(lua_rawlen(L, -1));
            req.scales.reserve(static_cast<size_t>(std::max<lua_Integer>(0, len)));
            for (lua_Integer i = 1; i <= len; ++i) {
                lua_rawgeti(L, -1, i);
                if (lua_isnumber(L, -1)) {
                    req.scales.push_back(lua_tonumber(L, -1));
                }
                lua_pop(L, 1);
            }
        }
        lua_pop(L, 1);
    }

    if (req.minScale > req.maxScale) {
        std::swap(req.minScale, req.maxScale);
    }
    return req;
}

int lua_vision_find_image_multi_scale(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    int optsIdx = (lua_isstring(L, 1) && lua_istable(L, 2)) ? 2 : 0;
    MultiScaleRequest req = readMultiScaleRequest(L, 1, optsIdx, runtime);
    requireVision(L, runtime);

    VisionHit hit = runtime->vision().findImageMultiScale(req);
    VisionRequest reportReq;
    reportReq.imagePath = req.imagePath;
    reportHits(runtime, {reportReq}, {hit});

    if (!hit.found) {
        lua_pushnil(L);
        return 1;
    }
    pushHit(L, hit);
    return 1;
}

int lua_vision_wait_image_multi_scale(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    bool strWithOpts = (lua_isstring(L, 1) && lua_istable(L, 2));
    MultiScaleRequest req = readMultiScaleRequest(L, 1, strWithOpts ? 2 : 0, runtime);
    int timeoutArg = strWithOpts ? 3 : 2;
    int stepArg = strWithOpts ? 4 : 3;
    long timeoutMs = readTimeout(L, timeoutArg);
    long stepMs = readStep(L, stepArg);
    requireVision(L, runtime);

    VisionRequest reportReq;
    reportReq.imagePath = req.imagePath;
    VisionHit matchedHit;
    bool found = pollFrames(L, runtime, timeoutMs, stepMs, [&]() {
        VisionHit hit = runtime->vision().findImageMultiScale(req);
        reportHits(runtime, {reportReq}, {hit});
        if (hit.found) {
            matchedHit = hit;
            return true;
        }
        return false;
    });

    if (!found) {
        lua_pushnil(L);
        return 1;
    }
    pushHit(L, matchedHit);
    return 1;
}

int lua_vision_find_any(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    std::vector<VisionRequest> requests = readRequestList(L, 1, runtime, "vision.find_any");
    requireVision(L, runtime);
    return pushIndexedHit(L, matchOnce(L, runtime, requests, ocrFor(L, runtime, requests)));
}

int lua_vision_find_all(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    std::vector<VisionRequest> requests{readRequest(L, 1, runtime)};
    requireVision(L, runtime);
    Ocr *ocr = ocrFor(L, runtime, requests);

    std::vector<VisionHit> hits;
    guarded(L, [&] { hits = runtime->vision().findAll(requests[0], ocr); });
    reportHits(runtime, requests, {hits.empty() ? VisionHit{} : hits[0]});

    lua_createtable(L, static_cast<int>(hits.size()), 0);
    for (size_t i = 0; i < hits.size(); i++) {
        pushHit(L, hits[i]);
        lua_rawseti(L, -2, static_cast<lua_Integer>(i + 1));
    }
    return 1;
}

int lua_vision_wait(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    std::vector<VisionRequest> requests{readRequest(L, 1, runtime)};
    rejectInsideWaitUntil(L, runtime, "vision.wait");
    requireVision(L, runtime);
    if (matchUntil(L, runtime, requests, readTimeout(L, 2), readStep(L, 3)) < 0) {
        lua_pushnil(L);
    }
    return 1;
}

int lua_vision_wait_any(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    std::vector<VisionRequest> requests = readRequestList(L, 1, runtime, "vision.wait_any");
    rejectInsideWaitUntil(L, runtime, "vision.wait_any");
    requireVision(L, runtime);
    return pushIndexedHit(L, matchUntil(L, runtime, requests, readTimeout(L, 2), readStep(L, 3)));
}

/**
 * 每張新影格呼叫一次 fn，fn 期間影格固定（同一區域的文字辨識只做一次）；fn 回傳 truthy 就把
 * 那個值回傳，逾時回傳 nil。fn 拋的錯照常往外拋。
 */
int lua_vision_wait_until(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    luaL_checktype(L, 1, LUA_TFUNCTION);
    long timeoutMs = readTimeout(L, 2);
    long stepMs = readStep(L, 3);
    rejectInsideWaitUntil(L, runtime, "vision.wait_until");
    requireVision(L, runtime);

    bool done = pollFrames(L, runtime, timeoutMs, stepMs, [&] {
        FramePin pin(runtime->vision());
        lua_pushvalue(L, 1);
        lua_call(L, 0, 1);
        if (lua_toboolean(L, -1)) return true;
        lua_pop(L, 1);
        return false;
    });
    if (!done) lua_pushnil(L);
    return 1;
}

/** read/read_lines 共用：讀最新影格的文字。[roiIndex] 沒給（nil/none）時是整張。 */
std::vector<OcrLine> readText(lua_State *L, ScriptRuntime *runtime, int roiIndex, bool roiRequired, bool detect) {
    cv::Rect roi;
    bool hasRoi = false;
    if (!lua_isnoneornil(L, roiIndex)) {
        luaL_checktype(L, roiIndex, LUA_TTABLE);
        hasRoi = readRect(L, roiIndex, roi);
        if (!hasRoi) luaL_argerror(L, roiIndex, "roi needs a positive width and height");
    } else if (roiRequired) {
        luaL_argerror(L, roiIndex, "roi {x, y, w, h} is required");
    }
    requireVision(L, runtime);

    std::string error;
    Ocr *ocr = runtime->ocr(error);
    if (ocr == nullptr) luaL_error(L, "%s", error.c_str());

    std::vector<OcrLine> lines;
    guarded(L, [&] { lines = runtime->vision().readText(*ocr, hasRoi, roi, detect); });
    return lines;
}

int lua_vision_read(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    std::vector<OcrLine> lines = readText(L, runtime, 1, true, false);
    if (lines.empty()) {
        lua_pushnil(L);
    } else {
        pushTextLine(L, lines[0]);
    }
    return 1;
}

int lua_vision_read_lines(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    std::vector<OcrLine> lines = readText(L, runtime, 1, false, true);
    lua_createtable(L, static_cast<int>(lines.size()), 0);
    for (size_t i = 0; i < lines.size(); i++) {
        pushTextLine(L, lines[i]);
        lua_rawseti(L, -2, static_cast<lua_Integer>(i + 1));
    }
    return 1;
}

constexpr int kDefaultColorTolerance = 10;

bool parseHexRgb(const std::string &raw, uint8_t &r, uint8_t &g, uint8_t &b) {
    size_t start = 0;
    if (raw.size() >= 1 && raw[0] == '#') {
        start = 1;
    } else if (raw.size() >= 2 && raw[0] == '0' && (raw[1] == 'x' || raw[1] == 'X')) {
        start = 2;
    }
    if (raw.size() - start != 6) return false;
    unsigned int val = 0;
    for (size_t i = start; i < raw.size(); i++) {
        char c = raw[i];
        unsigned int digit;
        if (c >= '0' && c <= '9') digit = static_cast<unsigned int>(c - '0');
        else if (c >= 'a' && c <= 'f') digit = static_cast<unsigned int>(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') digit = static_cast<unsigned int>(c - 'A' + 10);
        else return false;
        val = (val << 4) | digit;
    }
    r = static_cast<uint8_t>((val >> 16) & 0xFFu);
    g = static_cast<uint8_t>((val >> 8) & 0xFFu);
    b = static_cast<uint8_t>(val & 0xFFu);
    return true;
}

int similarityToTolerance(lua_State *L, double similarity) {
    if (similarity < 0.0 || similarity > 1.0) {
        luaL_error(L, "color similarity must be between 0.0 and 1.0");
    }
    return static_cast<int>(std::lround((1.0 - similarity) * 255.0));
}

int checkToleranceValue(lua_State *L, int tol) {
    if (tol < 0 || tol > 255) {
        luaL_error(L, "color tolerance must be between 0 and 255");
    }
    return tol;
}

ColorSpec readColorSpec(lua_State *L, int index) {
    int absIdx = lua_absindex(L, index);
    ColorSpec spec;
    if (lua_type(L, absIdx) == LUA_TNUMBER) {
        auto v = static_cast<uint32_t>(lua_tointeger(L, absIdx)) & 0xFFFFFFu;
        spec.r = static_cast<uint8_t>((v >> 16) & 0xFFu);
        spec.g = static_cast<uint8_t>((v >> 8) & 0xFFu);
        spec.b = static_cast<uint8_t>(v & 0xFFu);
        return spec;
    }
    if (lua_type(L, absIdx) == LUA_TSTRING) {
        std::string text = lua_tostring(L, absIdx);
        auto dash = text.find('-');
        if (dash != std::string::npos) {
            std::string mainPart = text.substr(0, dash);
            std::string biasPart = text.substr(dash + 1);
            if (!parseHexRgb(mainPart, spec.r, spec.g, spec.b) ||
                !parseHexRgb(biasPart, spec.dr, spec.dg, spec.db)) {
                luaL_error(L, "invalid color string: '%s' (expected '#RRGGBB' or '#RRGGBB-#DRDGDB')", text.c_str());
            }
            spec.hasBias = true;
            return spec;
        }
        if (!parseHexRgb(text, spec.r, spec.g, spec.b)) {
            luaL_error(L, "invalid color string: '%s' (expected '#RRGGBB')", text.c_str());
        }
        return spec;
    }
    if (lua_istable(L, absIdx)) {
        auto readChan = [&](const char *name, int arrIdx) -> uint8_t {
            lua_getfield(L, absIdx, name);
            if (!lua_isnumber(L, -1)) {
                lua_pop(L, 1);
                lua_rawgeti(L, absIdx, arrIdx);
            }
            if (!lua_isnumber(L, -1)) {
                lua_pop(L, 1);
                luaL_error(L, "color table needs numeric r, g, b values (0-255)");
            }
            int v = static_cast<int>(lua_tointeger(L, -1));
            lua_pop(L, 1);
            if (v < 0 || v > 255) {
                luaL_error(L, "color channel %s must be between 0 and 255", name);
            }
            return static_cast<uint8_t>(v);
        };
        spec.r = readChan("r", 1);
        spec.g = readChan("g", 2);
        spec.b = readChan("b", 3);
        return spec;
    }
    luaL_error(L, "color must be a hex string ('#RRGGBB'), integer (0xRRGGBB), or {r, g, b} table");
    return spec;
}

ColorPoint readColorPoint(lua_State *L, int index, bool isOffset) {
    int absIdx = lua_absindex(L, index);
    luaL_checktype(L, absIdx, LUA_TTABLE);

    auto readCoord = [&](const char *primary, const char *fallback, int arrIdx) -> int {
        lua_getfield(L, absIdx, primary);
        if (!lua_isnumber(L, -1) && fallback != nullptr) {
            lua_pop(L, 1);
            lua_getfield(L, absIdx, fallback);
        }
        if (!lua_isnumber(L, -1)) {
            lua_pop(L, 1);
            lua_rawgeti(L, absIdx, arrIdx);
        }
        if (!lua_isnumber(L, -1)) {
            lua_pop(L, 1);
            luaL_error(L, "color point needs numeric %s coordinate", primary);
        }
        int v = static_cast<int>(lua_tointeger(L, -1));
        lua_pop(L, 1);
        return v;
    };

    ColorPoint pt;
    pt.x = isOffset ? readCoord("dx", "x", 1) : readCoord("x", nullptr, 1);
    pt.y = isOffset ? readCoord("dy", "y", 2) : readCoord("y", nullptr, 2);

    lua_getfield(L, absIdx, "color");
    if (lua_isnil(L, -1)) {
        lua_pop(L, 1);
        lua_rawgeti(L, absIdx, 3);
    }
    pt.color = readColorSpec(L, -1);
    lua_pop(L, 1);

    lua_getfield(L, absIdx, "tolerance");
    if (lua_isnil(L, -1)) {
        lua_pop(L, 1);
        lua_rawgeti(L, absIdx, 4);
    }
    if (lua_isnumber(L, -1)) {
        pt.tolerance = checkToleranceValue(L, static_cast<int>(lua_tointeger(L, -1)));
    }
    lua_pop(L, 1);

    if (pt.tolerance < 0) {
        lua_getfield(L, absIdx, "similarity");
        if (lua_isnumber(L, -1)) {
            pt.tolerance = similarityToTolerance(L, lua_tonumber(L, -1));
        }
        lua_pop(L, 1);
    }

    return pt;
}

std::vector<ColorPoint> readColorPointList(lua_State *L, int index, bool isOffset, bool allowEmpty,
                                           const char *function) {
    int absIdx = lua_absindex(L, index);
    if (lua_type(L, absIdx) == LUA_TSTRING) {
        std::vector<ColorPoint> points;
        std::string err;
        if (!moonclicker::color_utils::parseColorPointListString(lua_tostring(L, absIdx), allowEmpty, points, err)) {
            luaL_error(L, "%s: %s", function, err.c_str());
        }
        return points;
    }
    luaL_checktype(L, absIdx, LUA_TTABLE);
    auto count = static_cast<int>(lua_rawlen(L, absIdx));
    std::vector<ColorPoint> points;
    points.reserve(static_cast<size_t>(count));
    for (int i = 1; i <= count; i++) {
        lua_rawgeti(L, absIdx, i);
        points.push_back(readColorPoint(L, -1, isOffset));
        lua_pop(L, 1);
    }
    if (!allowEmpty && points.empty()) {
        luaL_error(L, "%s needs at least one color point", function);
    }
    return points;
}

struct ColorSearchOptions {
    int tolerance = kDefaultColorTolerance;
    bool hasRoi = false;
    cv::Rect roi;
    int step = 1;
    int minDistance = 1;
};

ColorSearchOptions readColorOptions(lua_State *L, int index) {
    ColorSearchOptions opts;
    if (lua_isnoneornil(L, index)) return opts;
    int absIdx = lua_absindex(L, index);
    if (lua_type(L, absIdx) == LUA_TNUMBER) {
        opts.tolerance = checkToleranceValue(L, static_cast<int>(lua_tointeger(L, absIdx)));
        return opts;
    }
    luaL_checktype(L, absIdx, LUA_TTABLE);

    bool hasExplicitTol = false;
    lua_getfield(L, absIdx, "tolerance");
    if (lua_isnumber(L, -1)) {
        opts.tolerance = checkToleranceValue(L, static_cast<int>(lua_tointeger(L, -1)));
        hasExplicitTol = true;
    }
    lua_pop(L, 1);

    if (!hasExplicitTol) {
        lua_getfield(L, absIdx, "similarity");
        if (lua_isnumber(L, -1)) {
            opts.tolerance = similarityToTolerance(L, lua_tonumber(L, -1));
        }
        lua_pop(L, 1);
    }

    lua_getfield(L, absIdx, "roi");
    if (!lua_isnil(L, -1)) {
        opts.hasRoi = readRect(L, lua_gettop(L), opts.roi);
        if (!opts.hasRoi) luaL_error(L, "roi needs a positive width and height");
    }
    lua_pop(L, 1);

    lua_getfield(L, absIdx, "step");
    if (lua_isnumber(L, -1)) {
        int s = static_cast<int>(lua_tointeger(L, -1));
        if (s < 1) luaL_error(L, "step must be at least 1");
        opts.step = s;
    }
    lua_pop(L, 1);

    lua_getfield(L, absIdx, "min_distance");
    if (lua_isnumber(L, -1)) {
        int d = static_cast<int>(lua_tointeger(L, -1));
        if (d < 1) luaL_error(L, "min_distance must be at least 1");
        opts.minDistance = d;
    }
    lua_pop(L, 1);

    return opts;
}

void pushColorHit(lua_State *L, const ColorHit &hit) {
    lua_newtable(L);
    lua_pushinteger(L, hit.x);
    lua_setfield(L, -2, "x");
    lua_pushinteger(L, hit.y);
    lua_setfield(L, -2, "y");
    lua_pushinteger(L, hit.x);
    lua_setfield(L, -2, "cx");
    lua_pushinteger(L, hit.y);
    lua_setfield(L, -2, "cy");
}

int lua_vision_get_color(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    int x = static_cast<int>(luaL_checkinteger(L, 1));
    int y = static_cast<int>(luaL_checkinteger(L, 2));
    requireVision(L, runtime);

    // 腳本剛啟動直接取色時，若首幀尚未到達，最多等待 1500ms 讓首幀進來。
    if (!runtime->vision().isFramePinned() && runtime->vision().frameCounter() == 0) {
        long deadline = nowMs() + 1500L;
        while (runtime->vision().frameCounter() == 0) {
            if (!runtime->isRunning()) raiseStopped(L);
            long remaining = deadline - nowMs();
            if (remaining <= 0) break;
            runtime->vision().waitForFrameAfter(0, std::min(remaining, kWaitPollMs));
        }
    }

    ColorPixel px = runtime->vision().getColor(x, y);
    if (!px.valid) {
        lua_pushnil(L);
        return 1;
    }
    unsigned int packed = (static_cast<unsigned int>(px.r) << 16) |
                          (static_cast<unsigned int>(px.g) << 8) |
                          static_cast<unsigned int>(px.b);
    char hex[8];
    std::snprintf(hex, sizeof(hex), "#%06X", packed);

    lua_newtable(L);
    lua_pushinteger(L, px.r);
    lua_setfield(L, -2, "r");
    lua_pushinteger(L, px.g);
    lua_setfield(L, -2, "g");
    lua_pushinteger(L, px.b);
    lua_setfield(L, -2, "b");
    lua_pushinteger(L, static_cast<lua_Integer>(packed));
    lua_setfield(L, -2, "color");
    lua_pushstring(L, hex);
    lua_setfield(L, -2, "hex");
    return 1;
}

int lua_vision_match_colors(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    std::vector<ColorPoint> points = readColorPointList(L, 1, false, false, "vision.match_colors");
    ColorSearchOptions opts = readColorOptions(L, 2);
    requireVision(L, runtime);

    bool matched = runtime->vision().matchColors(points, opts.tolerance);
    lua_pushboolean(L, matched);
    return 1;
}

int lua_vision_find_multi_color(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    ColorSpec firstColor = readColorSpec(L, 1);
    std::vector<ColorPoint> offsets = lua_isnoneornil(L, 2)
            ? std::vector<ColorPoint>{}
            : readColorPointList(L, 2, true, true, "vision.find_multi_color");
    ColorSearchOptions opts = readColorOptions(L, 3);
    requireVision(L, runtime);

    auto hits = runtime->vision().findMultiColor(
            firstColor, offsets, opts.tolerance, opts.hasRoi, opts.roi, opts.step, 1, 1);
    if (hits.empty()) {
        lua_pushnil(L);
    } else {
        pushColorHit(L, hits[0]);
    }
    return 1;
}

int lua_vision_find_all_multi_color(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    ColorSpec firstColor = readColorSpec(L, 1);
    std::vector<ColorPoint> offsets = lua_isnoneornil(L, 2)
            ? std::vector<ColorPoint>{}
            : readColorPointList(L, 2, true, true, "vision.find_all_multi_color");
    ColorSearchOptions opts = readColorOptions(L, 3);
    requireVision(L, runtime);

    auto hits = runtime->vision().findMultiColor(
            firstColor, offsets, opts.tolerance, opts.hasRoi, opts.roi,
            opts.step, VisionMatcher::kMaxHits, opts.minDistance);
    lua_createtable(L, static_cast<int>(hits.size()), 0);
    for (size_t i = 0; i < hits.size(); i++) {
        pushColorHit(L, hits[i]);
        lua_rawseti(L, -2, static_cast<lua_Integer>(i + 1));
    }
    return 1;
}

int lua_vision_wait_colors(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    std::vector<ColorPoint> points = readColorPointList(L, 1, false, false, "vision.wait_colors");
    ColorSearchOptions opts = readColorOptions(L, 2);
    long timeoutMs = readTimeout(L, 3);
    long stepMs = readStep(L, 4);
    rejectInsideWaitUntil(L, runtime, "vision.wait_colors");
    requireVision(L, runtime);

    bool matched = pollFrames(L, runtime, timeoutMs, stepMs, [&] {
        return runtime->vision().matchColors(points, opts.tolerance);
    });
    lua_pushboolean(L, matched);
    return 1;
}

int lua_vision_wait_multi_color(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    ColorSpec firstColor = readColorSpec(L, 1);
    std::vector<ColorPoint> offsets = lua_isnoneornil(L, 2)
            ? std::vector<ColorPoint>{}
            : readColorPointList(L, 2, true, true, "vision.wait_multi_color");
    ColorSearchOptions opts = readColorOptions(L, 3);
    long timeoutMs = readTimeout(L, 4);
    long stepMs = readStep(L, 5);
    rejectInsideWaitUntil(L, runtime, "vision.wait_multi_color");
    requireVision(L, runtime);

    ColorHit foundHit;
    bool found = pollFrames(L, runtime, timeoutMs, stepMs, [&] {
        auto hits = runtime->vision().findMultiColor(
                firstColor, offsets, opts.tolerance, opts.hasRoi, opts.roi, opts.step, 1, 1);
        if (hits.empty()) return false;
        foundHit = hits[0];
        return true;
    });
    if (found) {
        pushColorHit(L, foundHit);
    } else {
        lua_pushnil(L);
    }
    return 1;
}

// --- input -----------------------------------------------------------------

/** 呼叫 ScriptHost.swipe。points 是攤平的 [x1,y1,x2,y2,...]。 */
void callSwipe(lua_State *L, ScriptRuntime *runtime, const char *function, int pointerId,
               const std::vector<int> &points, long durationMs, bool keep) {
    JNIEnv *env = runtime->env();
    auto size = static_cast<jsize>(points.size());
    LocalRef<jintArray> jPoints(env, env->NewIntArray(size));
    env->SetIntArrayRegion(jPoints.get(), 0, size, points.data());
    runtime->hostVoid(L, function, runtime->host().swipe,
                      pointerId, jPoints.get(), (jlong) durationMs, (jboolean) keep);
}

/** 讀出 `{x1,y1,x2,y2,...}` 或 `{{x1,y1},{x2,y2},...}`。 */
std::vector<int> readPoints(lua_State *L, int index) {
    luaL_checktype(L, index, LUA_TTABLE);
    std::vector<int> points;
    auto count = static_cast<int>(lua_rawlen(L, index));
    for (int i = 1; i <= count; i++) {
        lua_rawgeti(L, index, i);
        if (lua_istable(L, -1)) {
            auto inner = static_cast<int>(lua_rawlen(L, -1));
            for (int j = 1; j <= inner; j++) {
                lua_rawgeti(L, -1, j);
                points.push_back(static_cast<int>(luaL_checknumber(L, -1)));
                lua_pop(L, 1);
            }
        } else {
            points.push_back(static_cast<int>(luaL_checknumber(L, -1)));
        }
        lua_pop(L, 1);
    }
    if (points.size() < 2 || points.size() % 2 != 0) {
        luaL_error(L, "expected a list of x,y pairs");
    }
    return points;
}

int lua_input_tap(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireInput(L, runtime);
    auto x = static_cast<int>(luaL_checknumber(L, 1));
    auto y = static_cast<int>(luaL_checknumber(L, 2));
    auto hold = static_cast<long>(luaL_optinteger(L, 3, kDefaultTapHoldMs));

    callSwipe(L, runtime, "input.tap", -1, {x, y, x, y}, hold, false);
    // 注入是非同步的；線性腳本要的是「點完才往下走」，所以在這裡等它跑完。
    if (!runtime->interruptibleSleep(hold)) raiseStopped(L);
    return 0;
}

int lua_input_swipe(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireInput(L, runtime);
    std::vector<int> points = readPoints(L, 1);
    auto duration = static_cast<long>(luaL_optinteger(L, 2, kDefaultSwipeDurationMs));

    callSwipe(L, runtime, "input.swipe", -1, points, duration, false);
    if (!runtime->interruptibleSleep(duration)) raiseStopped(L);
    return 0;
}


static int optTableInt(lua_State *L, int idx, const char *field, int fallback) {
    if (!lua_istable(L, idx)) return fallback;
    lua_getfield(L, idx, field);
    int out = lua_isnumber(L, -1) ? static_cast<int>(lua_tonumber(L, -1)) : fallback;
    lua_pop(L, 1);
    return out;
}

static long optTableLong(lua_State *L, int idx, const char *field, long fallback) {
    if (!lua_istable(L, idx)) return fallback;
    lua_getfield(L, idx, field);
    long out = lua_isnumber(L, -1) ? static_cast<long>(lua_tonumber(L, -1)) : fallback;
    lua_pop(L, 1);
    return out;
}

static double optTableDouble(lua_State *L, int idx, const char *field, double fallback) {
    if (!lua_istable(L, idx)) return fallback;
    lua_getfield(L, idx, field);
    double out = lua_isnumber(L, -1) ? static_cast<double>(lua_tonumber(L, -1)) : fallback;
    lua_pop(L, 1);
    return out;
}

/**
 * 拟人化防检测点击：input.human_tap(x, y, radius_or_opts?)
 * - 第 3 参数支持直接传数字（偏移半径 px）或配置表 { radius, min_hold, max_hold, drift }
 * - 返回 { x = 实际按下X, y = 实际按下Y, hold = 实际按压毫秒 }
 */
int lua_input_human_tap(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireInput(L, runtime);
    int x = static_cast<int>(luaL_checknumber(L, 1));
    int y = static_cast<int>(luaL_checknumber(L, 2));

    int radius = 8;
    long minHold = 45;
    long maxHold = 110;
    int drift = 2;
    if (lua_isnumber(L, 3)) {
        radius = static_cast<int>(lua_tonumber(L, 3));
    } else if (lua_istable(L, 3)) {
        radius = optTableInt(L, 3, "radius", radius);
        minHold = optTableLong(L, 3, "min_hold", minHold);
        maxHold = optTableLong(L, 3, "max_hold", maxHold);
        drift = optTableInt(L, 3, "drift", drift);
    }

    auto tap = moonclicker::generateHumanTap(x, y, radius, minHold, maxHold, drift);
    callSwipe(L, runtime, "input.human_tap", -1,
              {tap.downX, tap.downY, tap.upX, tap.upY}, tap.holdMs, false);
    if (!runtime->interruptibleSleep(tap.holdMs)) raiseStopped(L);

    lua_createtable(L, 0, 3);
    lua_pushinteger(L, tap.downX);
    lua_setfield(L, -2, "x");
    lua_pushinteger(L, tap.downY);
    lua_setfield(L, -2, "y");
    lua_pushinteger(L, tap.holdMs);
    lua_setfield(L, -2, "hold");
    return 1;
}

/**
 * 拟人化三阶贝塞尔曲线滑动：input.human_swipe(x1, y1, x2, y2, durationMs?, opts?)
 * - opts 支持 { steps = 20, curvature = 0.15, jitter = 2, duration_jitter = 0.12 }
 * - 返回 { points = 采样点数, duration = 实际耗时ms }
 */
int lua_input_human_swipe(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireInput(L, runtime);
    int x1 = static_cast<int>(luaL_checknumber(L, 1));
    int y1 = static_cast<int>(luaL_checknumber(L, 2));
    int x2 = static_cast<int>(luaL_checknumber(L, 3));
    int y2 = static_cast<int>(luaL_checknumber(L, 4));
    long baseDuration = static_cast<long>(luaL_optinteger(L, 5, kDefaultSwipeDurationMs));

    int steps = optTableInt(L, 6, "steps", 20);
    double curvature = optTableDouble(L, 6, "curvature", 0.15);
    int jitter = optTableInt(L, 6, "jitter", 2);
    double durationJitter = optTableDouble(L, 6, "duration_jitter", 0.12);

    std::vector<int> pts = moonclicker::generateBezierSwipe(x1, y1, x2, y2, steps, curvature, jitter);
    long actualDuration = moonclicker::jitterSwipeDuration(baseDuration, durationJitter);

    callSwipe(L, runtime, "input.human_swipe", -1, pts, actualDuration, false);
    if (!runtime->interruptibleSleep(actualDuration)) raiseStopped(L);

    lua_createtable(L, 0, 2);
    lua_pushinteger(L, static_cast<lua_Integer>(pts.size() / 2));
    lua_setfield(L, -2, "points");
    lua_pushinteger(L, actualDuration);
    lua_setfield(L, -2, "duration");
    return 1;
}

/**
 * 纯轨迹生成器：input.bezier_points(x1, y1, x2, y2, opts?) -> {{x, y}, ...}
 * 方便高级脚本配合 input.multi_swipe 或自定义手势使用。
 */
int lua_input_bezier_points(lua_State *L) {
    int x1 = static_cast<int>(luaL_checknumber(L, 1));
    int y1 = static_cast<int>(luaL_checknumber(L, 2));
    int x2 = static_cast<int>(luaL_checknumber(L, 3));
    int y2 = static_cast<int>(luaL_checknumber(L, 4));

    int steps = optTableInt(L, 5, "steps", 20);
    double curvature = optTableDouble(L, 5, "curvature", 0.15);
    int jitter = optTableInt(L, 5, "jitter", 2);

    std::vector<int> pts = moonclicker::generateBezierSwipe(x1, y1, x2, y2, steps, curvature, jitter);
    int count = static_cast<int>(pts.size() / 2);
    lua_createtable(L, count, 0);
    for (int i = 0; i < count; ++i) {
        lua_createtable(L, 2, 0);
        lua_pushinteger(L, pts[static_cast<size_t>(i) * 2]);
        lua_rawseti(L, -2, 1);
        lua_pushinteger(L, pts[static_cast<size_t>(i) * 2 + 1]);
        lua_rawseti(L, -2, 2);
        lua_rawseti(L, -2, i + 1);
    }
    return 1;
}

int lua_input_multi_swipe(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireInput(L, runtime);
    luaL_checktype(L, 1, LUA_TTABLE);
    auto duration = static_cast<long>(luaL_optinteger(L, 2, kDefaultSwipeDurationMs));

    // 先全部發出去（注入是非同步的，所以它們會同時進行），最後才一次等完。
    lua_pushnil(L);
    while (lua_next(L, 1) != 0) {
        auto pointerId = static_cast<int>(luaL_checkinteger(L, -2));
        std::vector<int> points = readPoints(L, lua_gettop(L));
        callSwipe(L, runtime, "input.multi_swipe", pointerId, points, duration, false);
        lua_pop(L, 1);
    }

    if (!runtime->interruptibleSleep(duration)) raiseStopped(L);
    return 0;
}

int lua_input_down(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireInput(L, runtime);
    auto id = static_cast<int>(luaL_checkinteger(L, 1));
    auto x = static_cast<int>(luaL_checknumber(L, 2));
    auto y = static_cast<int>(luaL_checknumber(L, 3));
    callSwipe(L, runtime, "input.down", id, {x, y}, 0, true);
    return 0;
}

int lua_input_move(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireInput(L, runtime);
    auto id = static_cast<int>(luaL_checkinteger(L, 1));
    auto x = static_cast<int>(luaL_checknumber(L, 2));
    auto y = static_cast<int>(luaL_checknumber(L, 3));
    callSwipe(L, runtime, "input.move", id, {x, y}, 0, true);
    return 0;
}

int lua_input_up(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireInput(L, runtime);
    auto id = static_cast<int>(luaL_checkinteger(L, 1));
    runtime->hostVoid(L, "input.up", runtime->host().pointerUp, id);
    return 0;
}

bool callKey(lua_State *L, ScriptRuntime *runtime, const char *function, int keyCode) {
    requireInput(L, runtime);
    return runtime->hostBoolean(L, function, runtime->host().key, keyCode);
}

int lua_input_key(lua_State *L) {
    lua_pushboolean(L, callKey(L, self(L), "input.key", static_cast<int>(luaL_checkinteger(L, 1))));
    return 1;
}

/**
 * 整串先檢查完才注入：含不支援的字元時拋錯，一個字都不打。允許的集合就是 VIRTUAL_KEYBOARD
 * 的 KeyCharacterMap 對得到的部分；UTF-8 的多 byte 字元每個 byte 都 ≥ 0x80，會在第一個 byte 被擋下。
 */
int lua_input_text(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    size_t length = 0;
    const char *text = luaL_checklstring(L, 1, &length);
    requireInput(L, runtime);
    for (size_t i = 0; i < length; ++i) {
        auto c = static_cast<unsigned char>(text[i]);
        if ((c < 0x20 || c > 0x7E) && c != '\n' && c != '\t') {
            return luaL_error(L, "input.text: unsupported character at position %d (0x%02X); "
                                 "only printable ASCII, \\n and \\t are supported",
                              static_cast<int>(i + 1), c);
        }
    }
    if (length == 0) {
        lua_pushboolean(L, true);
        return 1;
    }
    LocalRef<jstring> jText(runtime->env(), runtime->env()->NewStringUTF(text));
    lua_pushboolean(L, runtime->hostBoolean(L, "input.text", runtime->host().text, jText.get()));
    return 1;
}

/**
 * 中文、Unicode 與 Emoji 全兼容文字輸入：
 * `input.type(text [, clear_or_opts])`
 * 支援第二參數為 boolean（是否先清空）或 table `{ clear = true, restore_clipboard = true, submit = false }`。
 * 透過原始 UTF-8 byte[] 經 JNI 傳遞，避免 JNI Modified UTF-8 損毀 4-byte Emoji。
 */
int lua_input_type(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    size_t length = 0;
    const char *text = luaL_checklstring(L, 1, &length);
    bool clearFirst = false;
    bool restoreClipboard = true;
    bool submit = false;

    if (lua_isboolean(L, 2)) {
        clearFirst = lua_toboolean(L, 2) != 0;
    } else if (lua_istable(L, 2)) {
        lua_getfield(L, 2, "clear");
        if (lua_isboolean(L, -1)) clearFirst = lua_toboolean(L, -1) != 0;
        lua_pop(L, 1);

        lua_getfield(L, 2, "restore_clipboard");
        if (lua_isboolean(L, -1)) restoreClipboard = lua_toboolean(L, -1) != 0;
        lua_pop(L, 1);

        lua_getfield(L, 2, "submit");
        if (lua_isboolean(L, -1)) submit = lua_toboolean(L, -1) != 0;
        lua_pop(L, 1);
    } else if (!lua_isnoneornil(L, 2)) {
        return luaL_argerror(L, 2, "expected boolean or options table");
    }

    requireInput(L, runtime);

    JNIEnv *env = runtime->env();
    jbyteArray jBytes = env->NewByteArray(static_cast<jsize>(length));
    if (jBytes != nullptr && length > 0) {
        env->SetByteArrayRegion(jBytes, 0, static_cast<jsize>(length),
                                reinterpret_cast<const jbyte *>(text));
    }
    LocalRef<jbyteArray> bytesRef(env, jBytes);
    lua_pushboolean(
        L,
        runtime->hostBoolean(
            L,
            "input.type",
            runtime->host().typeText,
            bytesRef.get(),
            static_cast<jboolean>(clearFirst ? JNI_TRUE : JNI_FALSE),
            static_cast<jboolean>(restoreClipboard ? JNI_TRUE : JNI_FALSE),
            static_cast<jboolean>(submit ? JNI_TRUE : JNI_FALSE)
        )
    );
    return 1;
}

int lua_input_back(lua_State *L) {
    lua_pushboolean(L, callKey(L, self(L), "input.back", AKEYCODE_BACK));
    return 1;
}

int lua_input_home(lua_State *L) {
    lua_pushboolean(L, callKey(L, self(L), "input.home", AKEYCODE_HOME));
    return 1;
}

int lua_input_recents(lua_State *L) {
    lua_pushboolean(L, callKey(L, self(L), "input.recents", AKEYCODE_APP_SWITCH));
    return 1;
}

// --- app / device / data ---------------------------------------------------

// 型別錯誤拋錯而非忽略：打錯的值被當成 false 時，app 照樣出現在最近使用，很難察覺。
int lua_app_launch(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *package = luaL_checkstring(L, 1);
    bool excludeFromRecents = false;
    if (!lua_isnoneornil(L, 2)) {
        luaL_checktype(L, 2, LUA_TTABLE);
        lua_getfield(L, 2, "exclude_from_recents");
        if (!lua_isnil(L, -1)) {
            if (!lua_isboolean(L, -1)) luaL_error(L, "app.launch: `exclude_from_recents` must be a boolean");
            excludeFromRecents = lua_toboolean(L, -1);
        }
        lua_pop(L, 1);
    }
    LocalRef<jstring> jPackage(runtime->env(), runtime->env()->NewStringUTF(package));
    lua_pushboolean(L, runtime->hostBoolean(L, "app.launch", runtime->host().launch, jPackage.get(),
                                            (jboolean) excludeFromRecents));
    return 1;
}

// muted 必填：變數打錯字傳進 nil 時若預設為靜音，狀態又活得比腳本久，很難察覺。
int lua_app_mute(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *package = luaL_checkstring(L, 1);
    luaL_checktype(L, 2, LUA_TBOOLEAN);
    bool muted = lua_toboolean(L, 2);
    LocalRef<jstring> jPackage(runtime->env(), runtime->env()->NewStringUTF(package));
    lua_pushboolean(L, runtime->hostBoolean(L, "app.mute", runtime->host().mute, jPackage.get(), (jboolean) muted));
    return 1;
}

int lua_app_list(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    JNIEnv *env = runtime->env();
    LocalRef<jobjectArray> tasks(
            env, (jobjectArray) runtime->hostObject(L, "app.list", runtime->host().listApps));

    const AppTaskFields &fields = runtime->appTaskFields();
    jsize count = env->GetArrayLength(tasks.get());
    lua_createtable(L, count, 0);
    for (jsize i = 0; i < count; i++) {
        LocalRef<jobject> task(env, env->GetObjectArrayElement(tasks.get(), i));
        LocalRef<jstring> jPackage(env, (jstring) env->GetObjectField(task.get(), fields.packageName));
        const char *chars = env->GetStringUTFChars(jPackage.get(), nullptr);
        std::string package(chars);
        env->ReleaseStringUTFChars(jPackage.get(), chars);

        lua_createtable(L, 0, 2);
        lua_pushstring(L, package.c_str());
        lua_setfield(L, -2, "package");
        lua_pushinteger(L, env->GetIntField(task.get(), fields.displayId));
        lua_setfield(L, -2, "display_id");
        lua_rawseti(L, -2, static_cast<lua_Integer>(i + 1));
    }
    return 1;
}

int lua_device_notify(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *title = luaL_checkstring(L, 1);
    const char *text = luaL_optstring(L, 2, "");
    JNIEnv *env = runtime->env();
    LocalRef<jstring> jTitle(env, env->NewStringUTF(title));
    LocalRef<jstring> jText(env, env->NewStringUTF(text));
    runtime->hostVoid(L, "device.notify", runtime->host().notify, jTitle.get(), jText.get());
    return 0;
}

static bool pushCjsonModule(lua_State *L);

int lua_device_open_uri(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *uri = luaL_checkstring(L, 1);
    LocalRef<jstring> jUri(runtime->env(), runtime->env()->NewStringUTF(uri));
    runtime->hostVoid(L, "device.open_uri", runtime->host().openUri, jUri.get());
    return 0;
}

static bool invokeHostDevice(lua_State *L, ScriptRuntime *rt,
                             const char *fnName,
                             const char *action,
                             const char *arg1,
                             const char *arg2) {
    JNIEnv *env = rt->env();
    LocalRef<jstring> jAction(env, env->NewStringUTF(action));
    LocalRef<jstring> jArg1(env, arg1 != nullptr ? env->NewStringUTF(arg1) : nullptr);
    LocalRef<jstring> jArg2(env, arg2 != nullptr ? env->NewStringUTF(arg2) : nullptr);
    LocalRef<jbyteArray> jResp(env, static_cast<jbyteArray>(
            rt->hostObject(L, fnName, rt->host().deviceRequest,
                           jAction.get(), jArg1.get(), jArg2.get())));
    if (jResp.get() == nullptr) return false;
    jsize len = env->GetArrayLength(jResp.get());
    std::string jsonStr(static_cast<size_t>(len), '\0');
    if (len > 0) {
        env->GetByteArrayRegion(jResp.get(), 0, len, reinterpret_cast<jbyte *>(jsonStr.data()));
    }
    if (!pushCjsonModule(L)) return false;
    lua_getfield(L, -1, "decode");
    lua_pushlstring(L, jsonStr.data(), jsonStr.size());
    if (lua_pcall(L, 1, 1, 0) != LUA_OK) {
        lua_pop(L, 2);
        return false;
    }
    lua_remove(L, -2);
    return lua_istable(L, -1);
}

int lua_device_get_clipboard(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    if (invokeHostDevice(L, runtime, "device.get_clipboard", "get_clipboard", nullptr, nullptr)) {
        lua_getfield(L, -1, "text");
        if (lua_isstring(L, -1)) {
            lua_remove(L, -2);
            return 1;
        }
        lua_pop(L, 2);
    }
    lua_pushliteral(L, "");
    return 1;
}

int lua_device_set_clipboard(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *text = luaL_checkstring(L, 1);
    bool ok = false;
    if (invokeHostDevice(L, runtime, "device.set_clipboard", "set_clipboard", text, nullptr)) {
        lua_getfield(L, -1, "ok");
        ok = lua_toboolean(L, -1) != 0;
        lua_pop(L, 2);
    }
    lua_pushboolean(L, ok ? 1 : 0);
    return 1;
}

int lua_device_battery(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    if (invokeHostDevice(L, runtime, "device.battery", "battery", nullptr, nullptr)) {
        lua_pushnil(L);
        lua_setfield(L, -2, "ok");
        return 1;
    }
    lua_newtable(L);
    return 1;
}

int lua_device_screen_size(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    if (invokeHostDevice(L, runtime, "device.screen_size", "screen_size", nullptr, nullptr)) {
        lua_pushnil(L);
        lua_setfield(L, -2, "ok");
        return 1;
    }
    lua_newtable(L);
    return 1;
}

int lua_device_vibrate(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    lua_Integer ms = luaL_optinteger(L, 1, 100);
    std::string msStr = std::to_string(ms);
    std::string ampStr;
    const char *ampPtr = nullptr;
    if (!lua_isnoneornil(L, 2)) {
        ampStr = std::to_string(luaL_checkinteger(L, 2));
        ampPtr = ampStr.c_str();
    }
    bool ok = false;
    if (invokeHostDevice(L, runtime, "device.vibrate", "vibrate", msStr.c_str(), ampPtr)) {
        lua_getfield(L, -1, "ok");
        ok = lua_toboolean(L, -1) != 0;
        lua_pop(L, 2);
    }
    lua_pushboolean(L, ok ? 1 : 0);
    return 1;
}

int lua_device_info(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    if (invokeHostDevice(L, runtime, "device.info", "info", nullptr, nullptr)) {
        lua_pushnil(L);
        lua_setfield(L, -2, "ok");
        return 1;
    }
    lua_newtable(L);
    return 1;
}

static bool encodeLuaValueToJson(lua_State *L, int idx, std::string &out) {
    int absIdx = lua_absindex(L, idx);
    if (!pushCjsonModule(L)) return false;
    lua_getfield(L, -1, "encode");
    lua_pushvalue(L, absIdx);
    bool ok = false;
    if (lua_pcall(L, 1, 1, 0) == LUA_OK && lua_isstring(L, -1)) {
        size_t len = 0;
        const char *str = lua_tolstring(L, -1, &len);
        out.assign(str, len);
        ok = true;
    }
    lua_pop(L, 2); // result/error + cjson module
    return ok;
}

static bool invokeHostKv(lua_State *L, ScriptRuntime *rt,
                         const char *fnName,
                         const char *action,
                         const char *ns,
                         const char *key,
                         const std::string *valueJson) {
    JNIEnv *env = rt->env();
    LocalRef<jstring> jAction(env, env->NewStringUTF(action));
    LocalRef<jstring> jNs(env, ns != nullptr ? env->NewStringUTF(ns) : nullptr);
    LocalRef<jstring> jKey(env, key != nullptr ? env->NewStringUTF(key) : nullptr);
    jbyteArray rawVal = nullptr;
    if (valueJson != nullptr) {
        rawVal = env->NewByteArray(static_cast<jsize>(valueJson->size()));
        if (rawVal != nullptr && !valueJson->empty()) {
            env->SetByteArrayRegion(rawVal, 0, static_cast<jsize>(valueJson->size()),
                                    reinterpret_cast<const jbyte *>(valueJson->data()));
        }
    }
    LocalRef<jbyteArray> jVal(env, rawVal);
    LocalRef<jbyteArray> jResp(env, static_cast<jbyteArray>(
            rt->hostObject(L, fnName, rt->host().kvRequest,
                           jAction.get(), jNs.get(), jKey.get(), jVal.get())));
    if (jResp.get() == nullptr) return false;
    jsize len = env->GetArrayLength(jResp.get());
    std::string jsonStr(static_cast<size_t>(len), '\0');
    if (len > 0) {
        env->GetByteArrayRegion(jResp.get(), 0, len, reinterpret_cast<jbyte *>(jsonStr.data()));
    }
    if (!pushCjsonModule(L)) return false;
    lua_getfield(L, -1, "decode");
    lua_pushlstring(L, jsonStr.data(), jsonStr.size());
    if (lua_pcall(L, 1, 1, 0) != LUA_OK) {
        lua_pop(L, 2);
        return false;
    }
    lua_remove(L, -2); // leave decoded response table on top
    return lua_istable(L, -1);
}

int lua_data_set(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *key = luaL_checkstring(L, 1);
    const char *ns = luaL_optstring(L, 3, nullptr);
    JNIEnv *env = runtime->env();

    // 保留既有语义：默认命名空间同步推送至 _sharedData，兼容 Workbench 与所有旧脚本
    if (ns == nullptr || ns[0] == '\0') {
        LocalRef<jstring> jKey(env, env->NewStringUTF(key));
        LocalRef<jobject> jValue(env, runtime->boxLuaValue(L, 2));
        runtime->hostVoid(L, "data.set", runtime->host().setData, jKey.get(), jValue.get());
    }

    if (lua_isnoneornil(L, 2)) {
        if (invokeHostKv(L, runtime, "data.set", "remove", ns, key, nullptr)) {
            lua_pop(L, 1);
        }
        return 0;
    }

    std::string encoded;
    if (encodeLuaValueToJson(L, 2, encoded)) {
        if (invokeHostKv(L, runtime, "data.set", "set", ns, key, &encoded)) {
            lua_pop(L, 1);
        }
    }
    return 0;
}

int lua_data_get(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *key = luaL_checkstring(L, 1);
    bool hasDefault = !lua_isnone(L, 2);
    const char *ns = luaL_optstring(L, 3, nullptr);

    if (invokeHostKv(L, runtime, "data.get", "get", ns, key, nullptr)) {
        lua_getfield(L, -1, "found");
        bool found = lua_toboolean(L, -1) != 0;
        lua_pop(L, 1);
        if (found) {
            lua_getfield(L, -1, "value");
            lua_remove(L, -2); // remove response table, keep value
            return 1;
        }
        lua_pop(L, 1);
    }
    if (hasDefault) {
        lua_pushvalue(L, 2);
    } else {
        lua_pushnil(L);
    }
    return 1;
}

int lua_data_remove(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *key = luaL_checkstring(L, 1);
    const char *ns = luaL_optstring(L, 2, nullptr);
    bool removed = false;
    if (invokeHostKv(L, runtime, "data.remove", "remove", ns, key, nullptr)) {
        lua_getfield(L, -1, "removed");
        removed = lua_toboolean(L, -1) != 0;
        lua_pop(L, 2);
    }
    lua_pushboolean(L, removed ? 1 : 0);
    return 1;
}

int lua_data_has(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *key = luaL_checkstring(L, 1);
    const char *ns = luaL_optstring(L, 2, nullptr);
    bool exists = false;
    if (invokeHostKv(L, runtime, "data.has", "has", ns, key, nullptr)) {
        lua_getfield(L, -1, "exists");
        exists = lua_toboolean(L, -1) != 0;
        lua_pop(L, 2);
    }
    lua_pushboolean(L, exists ? 1 : 0);
    return 1;
}

int lua_data_keys(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *ns = luaL_optstring(L, 1, nullptr);
    if (invokeHostKv(L, runtime, "data.keys", "keys", ns, nullptr, nullptr)) {
        lua_getfield(L, -1, "keys");
        if (lua_istable(L, -1)) {
            lua_remove(L, -2);
            return 1;
        }
        lua_pop(L, 2);
    }
    lua_newtable(L);
    return 1;
}

int lua_data_all(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *ns = luaL_optstring(L, 1, nullptr);
    if (invokeHostKv(L, runtime, "data.all", "all", ns, nullptr, nullptr)) {
        lua_getfield(L, -1, "data");
        if (lua_istable(L, -1)) {
            lua_remove(L, -2);
            return 1;
        }
        lua_pop(L, 2);
    }
    lua_newtable(L);
    return 1;
}

int lua_data_clear(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *ns = luaL_optstring(L, 1, nullptr);
    lua_Integer removedCount = 0;
    if (invokeHostKv(L, runtime, "data.clear", "clear", ns, nullptr, nullptr)) {
        lua_getfield(L, -1, "removed");
        removedCount = lua_tointeger(L, -1);
        lua_pop(L, 2);
    }
    lua_pushinteger(L, removedCount);
    return 1;
}

// --- ui --------------------------------------------------------------------

/** `ui` 模組取樹用，不公開給腳本。[1] 是寫進錯誤訊息的函式名，回傳 JSON 字串。 */
int lua_ui_tree_json(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *function = luaL_checkstring(L, 1);
    JNIEnv *env = runtime->env();
    LocalRef<jbyteArray> bytes(env, (jbyteArray) runtime->hostObject(L, function, runtime->host().viewTree));
    jsize length = env->GetArrayLength(bytes.get());
    std::string json(static_cast<size_t>(length), '\0');
    env->GetByteArrayRegion(bytes.get(), 0, length, reinterpret_cast<jbyte *>(json.data()));
    lua_pushlstring(L, json.data(), json.size());
    return 1;
}

int lua_ui_now_ms(lua_State *L) {
    lua_pushinteger(L, nowMs());
    return 1;
}

/** 執行 [kUiModuleSource]，把它回傳的表設成全域 `ui`。 */
void registerUi(lua_State *L, ScriptRuntime *runtime) {
    if (luaL_loadbuffer(L, kUiModuleSource, strlen(kUiModuleSource), "=ui") != LUA_OK) {
        lua_error(L);
    }
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_ui_tree_json, 1);
    lua_pushcfunction(L, lua_ui_now_ms);
    lua_getfield(L, LUA_REGISTRYINDEX, LUA_LOADED_TABLE);
    lua_getfield(L, -1, "cjson");
    lua_getfield(L, -1, "decode");
    lua_replace(L, -3);  // decode 取代 package.loaded
    lua_pop(L, 1);       // cjson 表
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_sleep, 1);
    lua_call(L, 4, 1);
    lua_setglobal(L, "ui");
}

/** 執行 [kNodeModuleSource]，把它回傳的鏈式選擇器模組設成全域 `node`。 */
void registerNode(lua_State *L, ScriptRuntime *runtime) {
    if (luaL_loadbuffer(L, kNodeModuleSource, strlen(kNodeModuleSource), "=node") != LUA_OK) {
        lua_error(L);
    }
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_ui_tree_json, 1);
    lua_pushcfunction(L, lua_ui_now_ms);
    lua_getfield(L, LUA_REGISTRYINDEX, LUA_LOADED_TABLE);
    lua_getfield(L, -1, "cjson");
    lua_getfield(L, -1, "decode");
    lua_replace(L, -3);  // decode 取代 package.loaded
    lua_pop(L, 1);       // cjson 表
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_sleep, 1);
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_input_tap, 1);
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_input_human_tap, 1);
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_input_swipe, 1);
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_input_type, 1);
    lua_call(L, 8, 1);
    lua_setglobal(L, "node");
}

// --- 註冊 ------------------------------------------------------------------

/** 把 [functions] 註冊成一個全域表，每個函式都帶 runtime 當 upvalue。 */
void registerModule(lua_State *L, ScriptRuntime *runtime, const char *name,
                    const luaL_Reg *functions) {
    lua_newtable(L);
    for (const luaL_Reg *entry = functions; entry->name != nullptr; entry++) {
        lua_pushlightuserdata(L, runtime);
        lua_pushcclosure(L, entry->func, 1);
        lua_setfield(L, -2, entry->name);
    }
    lua_setglobal(L, name);
}

const luaL_Reg kVision[] = {
        {"find",     lua_vision_find},
        {"find_any", lua_vision_find_any},
        {"find_all", lua_vision_find_all},
        {"find_image_multi_scale", lua_vision_find_image_multi_scale},
        {"wait_image_multi_scale", lua_vision_wait_image_multi_scale},
        {"read",     lua_vision_read},
        {"read_lines", lua_vision_read_lines},
        {"wait",     lua_vision_wait},
        {"wait_any", lua_vision_wait_any},
        {"wait_until", lua_vision_wait_until},
        {"get_color", lua_vision_get_color},
        {"match_colors", lua_vision_match_colors},
        {"find_multi_color", lua_vision_find_multi_color},
        {"find_all_multi_color", lua_vision_find_all_multi_color},
        {"wait_colors", lua_vision_wait_colors},
        {"wait_multi_color", lua_vision_wait_multi_color},
        {nullptr, nullptr},
};

const luaL_Reg kInput[] = {
        {"tap",         lua_input_tap},
        {"swipe",         lua_input_swipe},
        {"human_tap",     lua_input_human_tap},
        {"human_swipe",   lua_input_human_swipe},
        {"bezier_points", lua_input_bezier_points},
        {"multi_swipe", lua_input_multi_swipe},
        {"down",        lua_input_down},
        {"move",        lua_input_move},
        {"up",          lua_input_up},
        {"key",         lua_input_key},
        {"text",        lua_input_text},
        {"type",        lua_input_type},
        {"back",        lua_input_back},
        {"home",        lua_input_home},
        {"recents",     lua_input_recents},
        {nullptr, nullptr},
};

const luaL_Reg kApp[] = {
        {"launch", lua_app_launch},
        {"list",   lua_app_list},
        {"mute",   lua_app_mute},
        {nullptr, nullptr},
};

const luaL_Reg kDevice[] = {
        {"notify",        lua_device_notify},
        {"open_uri",      lua_device_open_uri},
        {"get_clipboard", lua_device_get_clipboard},
        {"set_clipboard", lua_device_set_clipboard},
        {"battery",       lua_device_battery},
        {"screen_size",   lua_device_screen_size},
        {"vibrate",       lua_device_vibrate},
        {"info",          lua_device_info},
        {nullptr,         nullptr},
};

const luaL_Reg kData[] = {
        {"set",    lua_data_set},
        {"get",    lua_data_get},
        {"remove", lua_data_remove},
        {"has",    lua_data_has},
        {"keys",   lua_data_keys},
        {"all",    lua_data_all},
        {"clear",  lua_data_clear},
        {nullptr,  nullptr},
};

static bool pushCjsonModule(lua_State *L) {
    // cjson 是通过 luaL_requiref(..., glb = 0) 加载到 package.loaded 的，_G.cjson 默认为 nil
    luaL_getsubtable(L, LUA_REGISTRYINDEX, LUA_LOADED_TABLE);
    lua_getfield(L, -1, "cjson");
    lua_remove(L, -2);
    if (lua_istable(L, -1)) return true;
    lua_pop(L, 1);
    lua_getglobal(L, "cjson");
    if (lua_istable(L, -1)) return true;
    lua_pop(L, 1);
    return false;
}

static std::string encodeHeadersTableToJson(lua_State *L, int idx) {
    if (!lua_istable(L, idx)) return "";
    if (!pushCjsonModule(L)) return "";
    lua_getfield(L, -1, "encode");
    lua_pushvalue(L, idx);
    std::string out;
    if (lua_pcall(L, 1, 1, 0) == LUA_OK && lua_isstring(L, -1)) {
        size_t len = 0;
        const char *s = lua_tolstring(L, -1, &len);
        out.assign(s, len);
    }
    lua_pop(L, 2);
    return out;
}

static bool invokeHostHttp(lua_State *L, ScriptRuntime *rt,
                           const std::string &method,
                           const std::string &url,
                           const std::string *body,
                           const std::string &headersJson,
                           int timeoutMs) {
    JNIEnv *env = rt->env();
    LocalRef<jstring> jMethod(env, env->NewStringUTF(method.c_str()));
    LocalRef<jstring> jUrl(env, env->NewStringUTF(url.c_str()));
    jbyteArray rawBody = nullptr;
    if (body != nullptr) {
        rawBody = env->NewByteArray(static_cast<jsize>(body->size()));
        if (rawBody != nullptr && !body->empty()) {
            env->SetByteArrayRegion(rawBody, 0, static_cast<jsize>(body->size()),
                                    reinterpret_cast<const jbyte *>(body->data()));
        }
    }
    LocalRef<jbyteArray> jBody(env, rawBody);
    LocalRef<jstring> jHeaders(env, headersJson.empty() ? nullptr : env->NewStringUTF(headersJson.c_str()));
    if (!rt->isRunning()) raiseStopped(L);
    LocalRef<jbyteArray> jResp(env, static_cast<jbyteArray>(
            rt->hostObject(L, "http.request", rt->host().httpRequest,
                           jMethod.get(), jUrl.get(), jBody.get(), jHeaders.get(),
                           static_cast<jint>(timeoutMs))));
    if (!rt->isRunning()) raiseStopped(L);
    if (jResp.get() == nullptr) {
        return false;
    }
    jsize len = env->GetArrayLength(jResp.get());
    std::string jsonStr(static_cast<size_t>(len), '\0');
    if (len > 0) {
        env->GetByteArrayRegion(jResp.get(), 0, len, reinterpret_cast<jbyte *>(jsonStr.data()));
    }
    if (!pushCjsonModule(L)) return false;
    lua_getfield(L, -1, "decode");
    lua_pushlstring(L, jsonStr.data(), jsonStr.size());
    if (lua_pcall(L, 1, 1, 0) != LUA_OK) {
        lua_pop(L, 2);
        return false;
    }
    lua_remove(L, -2);  // remove cjson table, leave decoded result table on top
    return lua_istable(L, -1);
}

static int lua_http_request(lua_State *L) {
    auto *rt = self(L);
    luaL_checktype(L, 1, LUA_TTABLE);

    lua_getfield(L, 1, "url");
    const char *url = luaL_checkstring(L, -1);
    std::string urlStr(url);
    lua_pop(L, 1);

    std::string method = "GET";
    lua_getfield(L, 1, "method");
    if (lua_isstring(L, -1)) method = lua_tostring(L, -1);
    lua_pop(L, 1);

    std::string bodyStr;
    bool hasBody = false;
    lua_getfield(L, 1, "body");
    if (lua_isstring(L, -1)) {
        size_t blen = 0;
        const char *b = lua_tolstring(L, -1, &blen);
        bodyStr.assign(b, blen);
        hasBody = true;
    }
    lua_pop(L, 1);

    lua_getfield(L, 1, "headers");
    std::string headersJson = encodeHeadersTableToJson(L, lua_gettop(L));
    lua_pop(L, 1);

    int timeoutMs = 10000;
    lua_getfield(L, 1, "timeout_ms");
    if (lua_isinteger(L, -1) || lua_isnumber(L, -1)) timeoutMs = static_cast<int>(lua_tointeger(L, -1));
    lua_pop(L, 1);

    if (!invokeHostHttp(L, rt, method, urlStr, hasBody ? &bodyStr : nullptr, headersJson, timeoutMs)) {
        lua_newtable(L);
        lua_pushboolean(L, 0);
        lua_setfield(L, -2, "ok");
        lua_pushinteger(L, 0);
        lua_setfield(L, -2, "status");
        lua_pushstring(L, "http bridge error");
        lua_setfield(L, -2, "error");
    }
    return 1;
}

static int lua_http_get(lua_State *L) {
    auto *rt = self(L);
    const char *url = luaL_checkstring(L, 1);
    std::string headersJson = lua_istable(L, 2) ? encodeHeadersTableToJson(L, 2) : "";
    int timeoutMs = lua_isnumber(L, 3) ? static_cast<int>(lua_tointeger(L, 3)) : 10000;
    if (!invokeHostHttp(L, rt, "GET", url, nullptr, headersJson, timeoutMs)) {
        lua_pushnil(L);
        lua_pushstring(L, "http bridge error");
        lua_pushinteger(L, 0);
        return 3;
    }
    lua_getfield(L, -1, "ok");
    bool ok = lua_toboolean(L, -1) != 0;
    lua_pop(L, 1);
    if (ok) {
        lua_getfield(L, -1, "body");
        lua_getfield(L, -2, "status");
        lua_remove(L, -3);
        return 2;
    }
    lua_pushnil(L);
    lua_getfield(L, -2, "error");
    if (lua_isnil(L, -1)) {
        lua_pop(L, 1);
        lua_getfield(L, -2, "body");
    }
    lua_getfield(L, -3, "status");
    lua_remove(L, -4);
    return 3;
}

static int lua_http_post(lua_State *L) {
    auto *rt = self(L);
    const char *url = luaL_checkstring(L, 1);
    std::string bodyStr;
    if (lua_isstring(L, 2)) {
        size_t blen = 0;
        const char *b = lua_tolstring(L, 2, &blen);
        bodyStr.assign(b, blen);
    }
    std::string headersJson = lua_istable(L, 3) ? encodeHeadersTableToJson(L, 3) : "";
    int timeoutMs = lua_isnumber(L, 4) ? static_cast<int>(lua_tointeger(L, 4)) : 10000;
    if (!invokeHostHttp(L, rt, "POST", url, &bodyStr, headersJson, timeoutMs)) {
        lua_pushnil(L);
        lua_pushstring(L, "http bridge error");
        lua_pushinteger(L, 0);
        return 3;
    }
    lua_getfield(L, -1, "ok");
    bool ok = lua_toboolean(L, -1) != 0;
    lua_pop(L, 1);
    if (ok) {
        lua_getfield(L, -1, "body");
        lua_getfield(L, -2, "status");
        lua_remove(L, -3);
        return 2;
    }
    lua_pushnil(L);
    lua_getfield(L, -2, "error");
    if (lua_isnil(L, -1)) {
        lua_pop(L, 1);
        lua_getfield(L, -2, "body");
    }
    lua_getfield(L, -3, "status");
    lua_remove(L, -4);
    return 3;
}

const luaL_Reg kHttp[] = {
        {"get",     lua_http_get},
        {"post",    lua_http_post},
        {"request", lua_http_request},
        {nullptr,   nullptr},
};

static int lua_screen_save(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireVision(L, runtime);
    std::string targetPath;
    if (lua_isstring(L, 1)) {
        std::string raw = lua_tostring(L, 1);
        if (!raw.empty() && raw[0] == '/') {
            targetPath = raw;
        } else {
            targetPath = runtime->vision().resolvePath(raw);
        }
    } else {
        auto epochMs = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::system_clock::now().time_since_epoch()).count();
        targetPath = runtime->vision().resolvePath("screenshots/shot_" + std::to_string(epochMs) + ".png");
    }
    cv::Rect roi;
    bool hasRoi = false;
    if (lua_istable(L, 2)) {
        hasRoi = readRect(L, 2, roi);
    }
    bool ok = runtime->vision().saveSnapshot(targetPath, hasRoi, roi);
    if (ok) {
        lua_pushstring(L, targetPath.c_str());
        return 1;
    }
    lua_pushnil(L);
    lua_pushstring(L, "failed to save screenshot (no frame or invalid path)");
    return 2;
}

static bool invokeHostUci(lua_State *L, ScriptRuntime *rt,
                          const std::string &action,
                          const std::string *arg1,
                          const std::string *arg2,
                          const std::string *arg3) {
    JNIEnv *env = rt->env();
    LocalRef<jstring> jAction(env, env->NewStringUTF(action.c_str()));
    LocalRef<jstring> jArg1(env, arg1 ? env->NewStringUTF(arg1->c_str()) : nullptr);
    LocalRef<jstring> jArg2(env, arg2 ? env->NewStringUTF(arg2->c_str()) : nullptr);
    LocalRef<jstring> jArg3(env, arg3 ? env->NewStringUTF(arg3->c_str()) : nullptr);
    if (!rt->isRunning()) raiseStopped(L);
    LocalRef<jbyteArray> jResp(env, static_cast<jbyteArray>(
            rt->hostObject(L, "uci", rt->host().uciRequest,
                           jAction.get(), jArg1.get(), jArg2.get(), jArg3.get())));
    if (!rt->isRunning()) raiseStopped(L);
    if (jResp.get() == nullptr) return false;
    jsize len = env->GetArrayLength(jResp.get());
    std::string jsonStr(static_cast<size_t>(len), '\0');
    if (len > 0) {
        env->GetByteArrayRegion(jResp.get(), 0, len, reinterpret_cast<jbyte *>(jsonStr.data()));
    }
    if (!pushCjsonModule(L)) return false;
    lua_getfield(L, -1, "decode");
    lua_pushlstring(L, jsonStr.data(), jsonStr.size());
    if (lua_pcall(L, 1, 1, 0) != LUA_OK) {
        lua_pop(L, 2);
        return false;
    }
    lua_remove(L, -2);
    return lua_istable(L, -1);
}

static int lua_uci_info(lua_State *L) {
    auto *rt = self(L);
    if (!invokeHostUci(L, rt, "info", nullptr, nullptr, nullptr)) {
        lua_pushnil(L);
        lua_pushstring(L, "uci bridge error");
        return 2;
    }
    return 1;
}

static int lua_uci_start(lua_State *L) {
    auto *rt = self(L);
    std::string optsJson = lua_istable(L, 1) ? encodeHeadersTableToJson(L, 1) : "";
    if (!invokeHostUci(L, rt, "start", optsJson.empty() ? nullptr : &optsJson, nullptr, nullptr)) {
        lua_pushnil(L);
        lua_pushstring(L, "uci bridge error");
        return 2;
    }
    lua_getfield(L, -1, "ok");
    bool ok = lua_toboolean(L, -1) != 0;
    lua_pop(L, 1);
    if (ok) {
        lua_getfield(L, -1, "handle");
        lua_remove(L, -2);
        return 1;
    }
    lua_pushnil(L);
    lua_getfield(L, -2, "error");
    lua_remove(L, -3);
    return 2;
}

static int lua_uci_bestmove(lua_State *L) {
    auto *rt = self(L);
    std::string handle = luaL_checkstring(L, 1);
    std::string fen = luaL_checkstring(L, 2);
    std::string optsJson = lua_istable(L, 3) ? encodeHeadersTableToJson(L, 3) : "";
    if (!invokeHostUci(L, rt, "bestmove", &handle, &fen, optsJson.empty() ? nullptr : &optsJson)) {
        lua_pushnil(L);
        lua_pushstring(L, "uci bridge error");
        return 2;
    }
    lua_getfield(L, -1, "ok");
    bool ok = lua_toboolean(L, -1) != 0;
    lua_pop(L, 1);
    if (ok) {
        return 1;
    }
    lua_pushnil(L);
    lua_getfield(L, -2, "error");
    lua_remove(L, -3);
    return 2;
}

static int lua_uci_command(lua_State *L) {
    auto *rt = self(L);
    std::string handle = luaL_checkstring(L, 1);
    std::string cmd = luaL_checkstring(L, 2);
    std::string optsJson;
    if (lua_istable(L, 3)) {
        optsJson = encodeHeadersTableToJson(L, 3);
    } else if (lua_isstring(L, 3)) {
        lua_newtable(L);
        lua_pushvalue(L, 3);
        lua_setfield(L, -2, "wait_for");
        if (lua_isnumber(L, 4)) {
            lua_pushvalue(L, 4);
            lua_setfield(L, -2, "timeout_ms");
        }
        optsJson = encodeHeadersTableToJson(L, lua_gettop(L));
        lua_pop(L, 1);
    }
    if (!invokeHostUci(L, rt, "command", &handle, &cmd, optsJson.empty() ? nullptr : &optsJson)) {
        lua_pushnil(L);
        lua_pushstring(L, "uci bridge error");
        return 2;
    }
    lua_getfield(L, -1, "ok");
    bool ok = lua_toboolean(L, -1) != 0;
    lua_pop(L, 1);
    if (ok) {
        lua_getfield(L, -1, "lines");
        lua_remove(L, -2);
        return 1;
    }
    lua_pushnil(L);
    lua_getfield(L, -2, "error");
    lua_remove(L, -3);
    return 2;
}

static int lua_uci_stop(lua_State *L) {
    auto *rt = self(L);
    std::string handle;
    bool hasHandle = false;
    if (lua_isstring(L, 1)) {
        handle = lua_tostring(L, 1);
        hasHandle = true;
    }
    if (!invokeHostUci(L, rt, "stop", hasHandle ? &handle : nullptr, nullptr, nullptr)) {
        lua_pushboolean(L, 0);
        return 1;
    }
    lua_getfield(L, -1, "ok");
    bool ok = lua_toboolean(L, -1) != 0;
    lua_pop(L, 2);
    lua_pushboolean(L, ok ? 1 : 0);
    return 1;
}

const luaL_Reg kUci[] = {
        {"info",     lua_uci_info},
        {"start",    lua_uci_start},
        {"bestmove", lua_uci_bestmove},
        {"command",  lua_uci_command},
        {"stop",     lua_uci_stop},
        {nullptr,    nullptr},
};




// --- color -----------------------------------------------------------------

uint8_t readByteArg(lua_State *L, int idx, const char *name) {
    int v = static_cast<int>(luaL_checkinteger(L, idx));
    if (v < 0 || v > 255) {
        luaL_error(L, "color channel %s must be between 0 and 255", name);
    }
    return static_cast<uint8_t>(v);
}

int lua_color_rgb(lua_State *L) {
    ColorSpec spec = readColorSpec(L, 1);
    lua_pushinteger(L, spec.r);
    lua_pushinteger(L, spec.g);
    lua_pushinteger(L, spec.b);
    return 3;
}

int lua_color_hex(lua_State *L) {
    uint8_t r = 0, g = 0, b = 0;
    if (lua_gettop(L) >= 3 && lua_isnumber(L, 1) && lua_isnumber(L, 2) && lua_isnumber(L, 3)) {
        r = readByteArg(L, 1, "r");
        g = readByteArg(L, 2, "g");
        b = readByteArg(L, 3, "b");
    } else {
        ColorSpec spec = readColorSpec(L, 1);
        r = spec.r;
        g = spec.g;
        b = spec.b;
    }
    std::string hex = moonclicker::color_utils::formatHex(r, g, b);
    lua_pushlstring(L, hex.data(), hex.size());
    return 1;
}

int lua_color_hsv(lua_State *L) {
    uint8_t r = 0, g = 0, b = 0;
    if (lua_gettop(L) >= 3 && lua_isnumber(L, 1) && lua_isnumber(L, 2) && lua_isnumber(L, 3)) {
        r = readByteArg(L, 1, "r");
        g = readByteArg(L, 2, "g");
        b = readByteArg(L, 3, "b");
    } else {
        ColorSpec spec = readColorSpec(L, 1);
        r = spec.r;
        g = spec.g;
        b = spec.b;
    }
    double h = 0.0, s = 0.0, v = 0.0;
    moonclicker::color_utils::rgbToHsv(r, g, b, h, s, v);
    lua_pushnumber(L, h);
    lua_pushnumber(L, s);
    lua_pushnumber(L, v);
    return 3;
}

int lua_color_diff(lua_State *L) {
    ColorSpec a = readColorSpec(L, 1);
    ColorSpec b = readColorSpec(L, 2);
    int maxDiff = moonclicker::color_utils::maxChannelDiff(a.r, a.g, a.b, b.r, b.g, b.b);
    double euc = moonclicker::color_utils::euclideanDiff(a.r, a.g, a.b, b.r, b.g, b.b);
    double sim = moonclicker::color_utils::similarityFromRgb(a.r, a.g, a.b, b.r, b.g, b.b);
    lua_pushinteger(L, maxDiff);
    lua_pushnumber(L, euc);
    lua_pushnumber(L, sim);
    return 3;
}

int lua_color_similar(lua_State *L) {
    ColorSpec a = readColorSpec(L, 1);
    ColorSpec b = readColorSpec(L, 2);
    ColorSearchOptions opts = readColorOptions(L, 3);
    bool matched = b.hasBias
            ? moonclicker::color_utils::isSimilarColor(a.r, a.g, a.b, b, opts.tolerance)
            : moonclicker::color_utils::isSimilarColor(b.r, b.g, b.b, a, opts.tolerance);
    lua_pushboolean(L, matched);
    return 1;
}

int lua_color_parse_points(lua_State *L) {
    const char *raw = luaL_checkstring(L, 1);
    std::vector<ColorPoint> points;
    std::string err;
    if (!moonclicker::color_utils::parseColorPointListString(raw, true, points, err)) {
        luaL_error(L, "color.parse_points: %s", err.c_str());
    }
    lua_createtable(L, static_cast<int>(points.size()), 0);
    for (size_t i = 0; i < points.size(); i++) {
        const auto &pt = points[i];
        std::string hex = moonclicker::color_utils::formatHex(pt.color.r, pt.color.g, pt.color.b);
        lua_newtable(L);
        lua_pushinteger(L, pt.x);
        lua_setfield(L, -2, "x");
        lua_pushinteger(L, pt.y);
        lua_setfield(L, -2, "y");
        lua_pushinteger(L, pt.x);
        lua_setfield(L, -2, "dx");
        lua_pushinteger(L, pt.y);
        lua_setfield(L, -2, "dy");
        lua_pushinteger(L, pt.color.r);
        lua_setfield(L, -2, "r");
        lua_pushinteger(L, pt.color.g);
        lua_setfield(L, -2, "g");
        lua_pushinteger(L, pt.color.b);
        lua_setfield(L, -2, "b");
        lua_pushinteger(L, static_cast<lua_Integer>(moonclicker::color_utils::packRgb(pt.color.r, pt.color.g, pt.color.b)));
        lua_setfield(L, -2, "color");
        lua_pushlstring(L, hex.data(), hex.size());
        lua_setfield(L, -2, "hex");
        if (pt.tolerance >= 0) {
            lua_pushinteger(L, pt.tolerance);
            lua_setfield(L, -2, "tolerance");
        }
        lua_rawseti(L, -2, static_cast<lua_Integer>(i + 1));
    }
    return 1;
}

int lua_screen_keep_frame(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireVision(L, runtime);
    bool enable = lua_toboolean(L, 1) != 0;
    bool ok = false;
    guarded(L, [&] { ok = runtime->vision().keepFrame(enable); });
    lua_pushboolean(L, ok ? 1 : 0);
    return 1;
}

int lua_screen_capture(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireVision(L, runtime);
    int w = 0, h = 0;
    uint64_t frameId = 0;
    bool ok = false;
    guarded(L, [&] { ok = runtime->vision().captureFrame(w, h, frameId); });
    if (!ok) {
        lua_pushnil(L);
        return 1;
    }
    lua_createtable(L, 0, 3);
    lua_pushinteger(L, w);
    lua_setfield(L, -2, "width");
    lua_pushinteger(L, h);
    lua_setfield(L, -2, "height");
    lua_pushinteger(L, static_cast<lua_Integer>(frameId));
    lua_setfield(L, -2, "frame_id");
    return 1;
}

OcrPreset parseOcrPresetArg(lua_State *L, const char *raw) {
    std::string s = raw ? raw : "";
    std::transform(s.begin(), s.end(), s.begin(), [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    if (s == "accurate" || s == "server" || s == "high") return OcrPreset::ACCURATE;
    if (s == "fast" || s == "mobile" || s.empty()) return OcrPreset::FAST;
    luaL_error(L, "invalid ocr preset '%s' (expected 'fast' or 'accurate')", raw ? raw : "");
    return OcrPreset::FAST;
}

int lua_ocr_recognize(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    requireVision(L, runtime);
    int x = static_cast<int>(luaL_checkinteger(L, 1));
    int y = static_cast<int>(luaL_checkinteger(L, 2));
    int w = static_cast<int>(luaL_checkinteger(L, 3));
    int h = static_cast<int>(luaL_checkinteger(L, 4));
    if (w <= 0 || h <= 0) luaL_error(L, "ocr.recognize requires positive w and h");

    OcrRecognizeOptions opts;
    if (!lua_isnoneornil(L, 5)) {
        luaL_checktype(L, 5, LUA_TTABLE);
        lua_getfield(L, 5, "preset");
        if (lua_isstring(L, -1)) {
            opts.hasPreset = true;
            opts.preset = parseOcrPresetArg(L, lua_tostring(L, -1));
        }
        lua_pop(L, 1);

        lua_getfield(L, 5, "scale");
        if (lua_isnumber(L, -1)) {
            opts.scale = lua_tonumber(L, -1);
        }
        lua_pop(L, 1);

        lua_getfield(L, 5, "tolerance");
        if (lua_isnumber(L, -1)) {
            opts.tolerance = static_cast<int>(lua_tointeger(L, -1));
        }
        lua_pop(L, 1);

        lua_getfield(L, 5, "binarize");
        if (lua_isboolean(L, -1)) {
            opts.binarize = lua_toboolean(L, -1) != 0;
        }
        lua_pop(L, 1);

        lua_getfield(L, 5, "whitelist");
        if (lua_isstring(L, -1)) {
            opts.whitelist = lua_tostring(L, -1);
        }
        lua_pop(L, 1);

        lua_getfield(L, 5, "digits_only");
        if (lua_isboolean(L, -1) && lua_toboolean(L, -1) != 0 && opts.whitelist.empty()) {
            opts.whitelist = "digits";
        }
        lua_pop(L, 1);

        lua_getfield(L, 5, "min_confidence");
        if (lua_isnumber(L, -1)) {
            opts.minConfidence = static_cast<float>(lua_tonumber(L, -1));
        }
        lua_pop(L, 1);

        lua_getfield(L, 5, "rotate");
        if (lua_isnumber(L, -1)) {
            opts.rotateDegrees = static_cast<int>(lua_tointeger(L, -1));
        }
        lua_pop(L, 1);

        lua_getfield(L, 5, "outline_color");
        if (lua_isstring(L, -1)) {
            uint8_t r = 0, g = 0, b = 0;
            if (!parseHexRgb(lua_tostring(L, -1), r, g, b)) {
                lua_pop(L, 1);
                luaL_error(L, "invalid outline_color (expected '#RRGGBB')");
            }
            opts.hasOutlineColor = true;
            opts.outlineColor = OcrColorRgb{r, g, b};
        }
        lua_pop(L, 1);

        lua_getfield(L, 5, "colors");
        if (lua_istable(L, -1)) {
            lua_Integer n = luaL_len(L, -1);
            for (lua_Integer i = 1; i <= n; ++i) {
                lua_rawgeti(L, -1, i);
                if (lua_isstring(L, -1)) {
                    uint8_t r = 0, g = 0, b = 0;
                    if (!parseHexRgb(lua_tostring(L, -1), r, g, b)) {
                        lua_pop(L, 2);
                        luaL_error(L, "invalid hex color in opts.colors[%lld]", static_cast<long long>(i));
                    }
                    opts.colors.push_back(OcrColorRgb{r, g, b});
                }
                lua_pop(L, 1);
            }
        }
        lua_pop(L, 1);
    }

    OcrPreset targetPreset = opts.hasPreset ? opts.preset : runtime->currentOcrPreset();
    std::string error;
    Ocr *ocr = runtime->ocrForPreset(targetPreset, error);
    if (ocr == nullptr) luaL_error(L, "%s", error.c_str());

    std::vector<OcrLine> lines;
    guarded(L, [&] { lines = runtime->vision().ocrRecognize(*ocr, cv::Rect(x, y, w, h), opts); });

    lua_createtable(L, static_cast<int>(lines.size()), 0);
    for (size_t i = 0; i < lines.size(); ++i) {
        pushTextLine(L, lines[i]);
        lua_rawseti(L, -2, static_cast<lua_Integer>(i + 1));
    }
    return 1;
}

int lua_ocr_set_preset(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    const char *raw = luaL_checkstring(L, 1);
    OcrPreset preset = parseOcrPresetArg(L, raw);
    std::string error;
    if (!runtime->setOcrPreset(preset, error)) {
        luaL_error(L, "%s", error.c_str());
    }
    lua_pushboolean(L, 1);
    return 1;
}

int lua_ocr_get_preset(lua_State *L) {
    ScriptRuntime *runtime = self(L);
    lua_pushstring(L, runtime->currentOcrPreset() == OcrPreset::ACCURATE ? "accurate" : "fast");
    return 1;
}

const luaL_Reg kOcr[] = {
        {"recognize",  lua_ocr_recognize},
        {"set_preset", lua_ocr_set_preset},
        {"get_preset", lua_ocr_get_preset},
        {nullptr,      nullptr},
};

const luaL_Reg kColor[] = {
        {"get",          lua_vision_get_color},
        {"rgb",          lua_color_rgb},
        {"hex",          lua_color_hex},
        {"hsv",          lua_color_hsv},
        {"diff",         lua_color_diff},
        {"similar",      lua_color_similar},
        {"parse_points", lua_color_parse_points},
        {"match",        lua_vision_match_colors},
        {"find",         lua_vision_find_multi_color},
        {"find_all",     lua_vision_find_all_multi_color},
        {"wait",         lua_vision_wait_multi_color},
        {"wait_match",   lua_vision_wait_colors},
        {nullptr,        nullptr},
};

}  // namespace

namespace moonclicker {

void registerApi(lua_State *L, ScriptRuntime *runtime) {
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_log, 1);
    lua_setglobal(L, "log");

    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_sleep, 1);
    lua_setglobal(L, "sleep");

    // screen 是表 + __index，start_mirror / stop_mirror 放在表上，屬性走 __index。
    lua_newtable(L);
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_screen_start_mirror, 1);
    lua_setfield(L, -2, "start_mirror");

    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_screen_stop_mirror, 1);
    lua_setfield(L, -2, "stop_mirror");

    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_screen_save, 1);
    lua_setfield(L, -2, "save");

    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_screen_keep_frame, 1);
    lua_setfield(L, -2, "keep_frame");

    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_screen_capture, 1);
    lua_setfield(L, -2, "capture");

    lua_newtable(L);
    lua_pushlightuserdata(L, runtime);
    lua_pushcclosure(L, lua_screen_index, 1);
    lua_setfield(L, -2, "__index");
    lua_setmetatable(L, -2);
    lua_setglobal(L, "screen");

    registerModule(L, runtime, "vision", kVision);
    registerModule(L, runtime, "ocr", kOcr);
    registerModule(L, runtime, "color", kColor);
    registerModule(L, runtime, "input", kInput);
    registerModule(L, runtime, "app", kApp);
    registerModule(L, runtime, "device", kDevice);
    registerModule(L, runtime, "data", kData);
    registerModule(L, runtime, "http", kHttp);
    registerModule(L, runtime, "uci", kUci);
    registerUi(L, runtime);
    registerNode(L, runtime);
}

}  // namespace moonclicker
