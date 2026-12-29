#include "VisionMatcher.h"
#include "Ocr.h"
#include "TextMatch.h"

#include <opencv2/imgproc.hpp>
#include <opencv2/imgcodecs.hpp>
#include <filesystem>
#include <android/log.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <sys/stat.h>
#include <cstddef>
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define MOONCLICKER_HAS_NEON 1
#else
#define MOONCLICKER_HAS_NEON 0
#endif

#define VM_LOG_TAG "VisionMatcher"
#define VMLOGE(...) __android_log_print(ANDROID_LOG_ERROR, VM_LOG_TAG, __VA_ARGS__)

VisionMatcher::VisionMatcher(int frameWidth, int frameHeight, int rotation, std::string scriptDir)
        : frameWidth(frameWidth), frameHeight(frameHeight), displayRotation(rotation & 3),
          scriptDir(std::move(scriptDir)) {}

// 解構在這裡定義：TextCache 的 OcrLine 在標頭只有前置宣告。
VisionMatcher::~VisionMatcher() = default;

void VisionMatcher::logicalSize(int &width, int &height) const {
    width = frameWidth;
    height = frameHeight;
}

void VisionMatcher::onFrame(const cv::Mat &frame) {
    // 優先從 3 槽緩衝池挑一個無人持有的 Mat（refcount == 1）複用記憶體，並在鎖外完成複製，
    // 讓 snapshot() 只需 O(1) 淺拷貝（零 memcpy）且大幅縮短 frameMutex 持鎖時間。
    cv::Mat nextFrame;
    for (size_t i = 0; i < framePool.size(); ++i) {
        size_t idx = (framePoolCursor + i) % framePool.size();
        cv::Mat &slot = framePool[idx];
        if (!slot.empty() && slot.u != nullptr && slot.u->refcount == 1) {
            nextFrame = slot;
            framePoolCursor = (idx + 1) % framePool.size();
            break;
        }
    }
    frame.copyTo(nextFrame);
    // 將新分配或複用的槽位記回緩衝池
    for (auto &slot : framePool) {
        if (slot.empty() || (slot.u != nullptr && slot.u == nextFrame.u)) {
            slot = nextFrame;
            break;
        }
    }

    {
        std::lock_guard<std::mutex> lock(frameMutex);
        if (stopped) return;
        const bool resolutionChanged = !latestFrame.empty() &&
                (latestFrame.cols != nextFrame.cols || latestFrame.rows != nextFrame.rows);
        if (resolutionChanged && activeFrameBuffer.locked) {
            activeFrameBuffer.locked = false;
            activeFrameBuffer.buffer.release();
        }
        latestFrame = std::move(nextFrame);
        latestFrameTsMs = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now().time_since_epoch()).count();
        frames++;
        if (frames == 1) {
            // 只印第一張。「vision 永遠比對不到」最常見的原因是影格根本沒進來，
            // 而那和「進來了但比不中」在 log 上長得一模一樣——這行把兩者分開。
            __android_log_print(ANDROID_LOG_DEBUG, VM_LOG_TAG,
                                "First frame received: %dx%d", frame.cols, frame.rows);
        }
    }
    frameCv.notify_all();
}

uint64_t VisionMatcher::frameCounter() const {
    std::lock_guard<std::mutex> lock(frameMutex);
    return frames;
}

bool VisionMatcher::waitForFrameAfter(uint64_t after, long timeoutMs) {
    std::unique_lock<std::mutex> lock(frameMutex);
    if (stopped) return false;
    if (frames > after) return true;
    if (timeoutMs <= 0) return false;
    bool arrived = frameCv.wait_for(lock, std::chrono::milliseconds(timeoutMs),
                                    [&] { return stopped || frames > after; });
    return arrived && !stopped;
}

void VisionMatcher::shutdown() {
    {
        std::lock_guard<std::mutex> lock(frameMutex);
        stopped = true;
        activeFrameBuffer.locked = false;
    }
    clearTemplateCache();
    frameCv.notify_all();
}

void VisionMatcher::clearTemplateCache() {
    {
        std::lock_guard<std::mutex> lock(cacheMutex);
        cacheIndex.clear();
        cacheLru.clear();
        cacheBytes = 0;
    }
    {
        std::lock_guard<std::mutex> lock(scaleHintMutex);
        scaleHintIndex.clear();
        scaleHintLru.clear();
    }
}

TemplateCacheStats VisionMatcher::templateCacheStats() const {
    std::lock_guard<std::mutex> lock(cacheMutex);
    TemplateCacheStats stats;
    stats.entries = cacheIndex.size();
    stats.bytes = cacheBytes;
    stats.maxEntries = kMaxTemplateCacheEntries;
    stats.maxBytes = kMaxTemplateCacheBytes;
    stats.hits = cacheHits;
    stats.misses = cacheMisses;
    stats.evictions = cacheEvictions;
    return stats;
}

std::string VisionMatcher::resolvePath(const std::string &relative) const {
    if (!relative.empty() && relative[0] == '/') return relative;
    return scriptDir + relative;
}

bool VisionMatcher::templateExists(const VisionRequest &request) {
    return !templateFor(request).empty();
}

namespace {

void matchTemplateWithOptionalMask(const cv::Mat &target, const cv::Mat &tpl,
                                   const cv::Mat &alphaMask, cv::Mat &result) {
    if (alphaMask.empty()) {
        cv::matchTemplate(target, tpl, result, cv::TM_CCOEFF_NORMED);
        return;
    }
    if (target.channels() == 4 && tpl.channels() == 4) {
        // 剝離 Alpha 通道轉為 3 通道 RGB 並搭配 3 通道二值掩碼，避免透明像素干擾相關係數
        cv::Mat targetRgb, tplRgb, mask3;
        cv::cvtColor(target, targetRgb, cv::COLOR_RGBA2RGB);
        cv::cvtColor(tpl, tplRgb, cv::COLOR_RGBA2RGB);
        cv::cvtColor(alphaMask, mask3, cv::COLOR_GRAY2RGB);
        cv::matchTemplate(targetRgb, tplRgb, result, cv::TM_CCOEFF_NORMED, mask3);
    } else if (target.channels() == 1 && tpl.channels() == 1) {
        cv::matchTemplate(target, tpl, result, cv::TM_CCOEFF_NORMED, alphaMask);
    } else {
        cv::Mat maskMulti;
        std::vector<cv::Mat> planes(static_cast<size_t>(target.channels()), alphaMask);
        cv::merge(planes, maskMulti);
        cv::matchTemplate(target, tpl, result, cv::TM_CCOEFF_NORMED, maskMulti);
    }
    // 清除零變異區塊可能產生的 NaN / Inf，防止 minMaxLoc 誤命中
    cv::patchNaNs(result, -1.0);
}

}  // namespace

VisionMatcher::CachedTemplate VisionMatcher::templateWithMaskFor(const VisionRequest &request) {
    // 快取鍵要包含前處理參數——同一張圖用不同 gray/scale 是不同的模板。
    std::string key = request.imagePath + "|" + (request.gray ? "g" : "c") + "|" +
                      std::to_string(request.scale);

    auto insertLru = [&](const CachedTemplate &tpl) {
        const size_t imgBytes = tpl.image.empty() ? 0 : (tpl.image.total() * tpl.image.elemSize());
        const size_t maskBytes = tpl.mask.empty() ? 0 : (tpl.mask.total() * tpl.mask.elemSize());
        const size_t entryBytes = imgBytes + maskBytes;
        if (entryBytes > kMaxTemplateCacheBytes) {
            return;  // 單張模板超過快取總預算時直接略過入池，避免清空既有熱快取
        }
        auto existing = cacheIndex.find(key);
        if (existing != cacheIndex.end()) {
            cacheBytes = (cacheBytes >= existing->second->bytes) ? (cacheBytes - existing->second->bytes) : 0;
            cacheLru.erase(existing->second);
            cacheIndex.erase(existing);
        }
        cacheLru.push_front(TemplateCacheNode{key, tpl, entryBytes});
        cacheIndex[key] = cacheLru.begin();
        cacheBytes += entryBytes;

        while (!cacheLru.empty() &&
               (cacheIndex.size() > kMaxTemplateCacheEntries || cacheBytes > kMaxTemplateCacheBytes)) {
            const auto &tail = cacheLru.back();
            cacheBytes = (cacheBytes >= tail.bytes) ? (cacheBytes - tail.bytes) : 0;
            cacheIndex.erase(tail.key);
            cacheLru.pop_back();
            ++cacheEvictions;
        }
    };

    std::lock_guard<std::mutex> lock(cacheMutex);
    auto cached = cacheIndex.find(key);
    if (cached != cacheIndex.end()) {
        cacheLru.splice(cacheLru.begin(), cacheLru, cached->second);
        ++cacheHits;
        return cached->second->tpl;
    }
    ++cacheMisses;

    cv::Mat image = cv::imread(request.imagePath, cv::IMREAD_UNCHANGED);
    if (image.empty()) {
        VMLOGE("Failed to load template image: %s", request.imagePath.c_str());
        insertLru(CachedTemplate{});  // 記住失敗，不要每幀都重試讀檔（受 LRU 上限約束）
        return {};
    }

    // 偵測 4 通道 PNG 透明通道並提取二值 Alpha 掩碼（僅當同時存在透明與不透明像素時啟用）
    cv::Mat alphaMask;
    if (image.channels() == 4) {
        cv::Mat alphaCh;
        cv::extractChannel(image, alphaCh, 3);
        cv::Mat binaryMask;
        cv::threshold(alphaCh, binaryMask, 127, 255, cv::THRESH_BINARY);
        const int opaquePixels = cv::countNonZero(binaryMask);
        const int totalPixels = binaryMask.rows * binaryMask.cols;
        if (opaquePixels > 0 && opaquePixels < totalPixels) {
            alphaMask = std::move(binaryMask);
        }
        cv::cvtColor(image, image, cv::COLOR_BGRA2RGBA);
    } else if (image.channels() == 3) {
        cv::cvtColor(image, image, cv::COLOR_BGR2RGBA);
    } else if (image.channels() == 1) {
        cv::cvtColor(image, image, cv::COLOR_GRAY2RGBA);
    }

    if (request.gray) {
        cv::Mat grayImage;
        cv::cvtColor(image, grayImage, cv::COLOR_RGBA2GRAY);
        image = grayImage;
    }

    if (request.scale < 1.0) {
        cv::Mat resized;
        cv::resize(image, resized, cv::Size(), request.scale, request.scale, cv::INTER_AREA);
        image = resized;
        if (!alphaMask.empty()) {
            cv::Mat resizedMask;
            cv::resize(alphaMask, resizedMask, image.size(), 0, 0, cv::INTER_NEAREST);
            alphaMask = resizedMask;
        }
    }

    CachedTemplate resultTpl{image, alphaMask, !alphaMask.empty()};
    insertLru(resultTpl);
    return resultTpl;
}

cv::Mat VisionMatcher::templateFor(const VisionRequest &request) {
    return templateWithMaskFor(request).image;
}

FrameBuffer VisionMatcher::getActiveFrame(bool forceRefresh) {
    std::lock_guard<std::mutex> lock(frameMutex);
    if (!forceRefresh && activeFrameBuffer.locked && activeFrameBuffer.isValid()) {
        FrameBuffer view = activeFrameBuffer;
        view.reused = true;
        return view;
    }
    if (latestFrame.empty()) {
        return {};
    }
    const bool geometryChanged = !activeFrameBuffer.buffer.empty() &&
            (activeFrameBuffer.width != latestFrame.cols ||
             activeFrameBuffer.height != latestFrame.rows);
    if (geometryChanged) {
        activeFrameBuffer.locked = false;
        activeFrameBuffer.buffer.release();
    }
    if (activeFrameBuffer.buffer.empty() ||
        activeFrameBuffer.buffer.cols != latestFrame.cols ||
        activeFrameBuffer.buffer.rows != latestFrame.rows ||
        activeFrameBuffer.buffer.type() != latestFrame.type()) {
        activeFrameBuffer.buffer.create(latestFrame.rows, latestFrame.cols, latestFrame.type());
    }
    latestFrame.copyTo(activeFrameBuffer.buffer);
    activeFrameBuffer.width = activeFrameBuffer.buffer.cols;
    activeFrameBuffer.height = activeFrameBuffer.buffer.rows;
    activeFrameBuffer.stride = static_cast<int>(activeFrameBuffer.buffer.step);
    activeFrameBuffer.timestampMs = latestFrameTsMs;
    activeFrameBuffer.frameId = ++activeFrameSeq;
    activeFrameBuffer.reused = false;
    return activeFrameBuffer;
}

bool VisionMatcher::keepFrame(bool enable) {
    if (!enable) {
        std::lock_guard<std::mutex> lock(frameMutex);
        activeFrameBuffer.locked = false;
        pinnedText.clear();
        return true;
    }
    FrameBuffer captured = getActiveFrame(true);
    if (!captured.isValid()) return false;
    std::lock_guard<std::mutex> lock(frameMutex);
    activeFrameBuffer.locked = true;
    pinnedText.clear();
    return true;
}

bool VisionMatcher::captureFrame(int &width, int &height, uint64_t &frameId) {
    FrameBuffer captured = getActiveFrame(true);
    if (!captured.isValid()) return false;
    width = captured.width;
    height = captured.height;
    frameId = captured.frameId;
    return true;
}

cv::Mat VisionMatcher::snapshot() {
    if (framePinned) return pinnedFrame;
    FrameBuffer active = getActiveFrame(false);
    return active.buffer;
}

void VisionMatcher::pinFrame() {
    pinnedFrame = snapshot();
    framePinned = true;
}

void VisionMatcher::unpinFrame() {
    framePinned = false;
    pinnedFrame.release();
    pinnedText.clear();
}

cv::Rect VisionMatcher::clampRoi(const cv::Mat &frame, bool hasRoi, const cv::Rect &roi) const {
    cv::Rect bounds(0, 0, frame.cols, frame.rows);
    return hasRoi ? (roi & bounds) : bounds;
}

namespace {

/** 辨識是對裁切出的 ROI 做的，把框與字元位置移回影格座標。 */
void offsetLine(OcrLine &line, cv::Point offset) {
    line.box += offset;
    for (auto &span: line.spans) {
        span.first += static_cast<float>(offset.x);
        span.second += static_cast<float>(offset.x);
    }
}

/** 影格是 RGBA（NativeImageReader），PP-OCR 以 BGR 訓練。 */
cv::Mat toBgr(const cv::Mat &rgba) {
    cv::Mat bgr;
    cv::cvtColor(rgba, bgr, cv::COLOR_RGBA2BGR);
    return bgr;
}

}  // namespace

const std::vector<OcrLine> &VisionMatcher::linesIn(Ocr &ocr, const cv::Mat &frame, const cv::Rect &area,
                                                   bool detect, TextCache &textCache) {
    std::array<int, 5> key{area.x, area.y, area.width, area.height, detect ? 1 : 0};
    auto it = textCache.find(key);
    if (it != textCache.end()) return it->second;

    std::vector<OcrLine> lines;
    if (!area.empty()) {
        cv::Mat bgr = toBgr(frame(area));
        cv::Rect whole(0, 0, bgr.cols, bgr.rows);
        if (detect) {
            lines = ocr.detectAndRecognize(bgr, whole);
        } else {
            OcrLine line = ocr.recognize(bgr, whole);
            if (!line.text.empty()) lines.push_back(std::move(line));
        }
        for (auto &line: lines) offsetLine(line, area.tl());
    }
    return textCache.emplace(key, std::move(lines)).first->second;
}

std::vector<OcrLine> VisionMatcher::readText(Ocr &ocr, bool hasRoi, const cv::Rect &roi, bool detect) {
    cv::Mat frame = snapshot();
    if (frame.empty()) return {};
    TextCache local;
    return linesIn(ocr, frame, clampRoi(frame, hasRoi, roi), detect, framePinned ? pinnedText : local);
}

std::vector<OcrLine> VisionMatcher::ocrRecognize(Ocr &ocr, const cv::Rect &roi, const OcrRecognizeOptions &opts) {
    FrameBuffer active = getActiveFrame(false);
    if (!active.isValid()) return {};
    cv::Rect area = clampRoi(active.buffer, true, roi);
    if (area.empty()) return {};
    cv::Mat bgr = toBgr(active.buffer(area));
    // 将裁剪后的局部 ROI 坐标传给 Ocr，并在结果中加回偏移还原屏幕绝对坐标
    cv::Rect localWhole(0, 0, bgr.cols, bgr.rows);
    auto lines = ocr.recognizeWithOptions(bgr, localWhole, opts, active.frameId, active.reused);
    for (auto &line : lines) {
        offsetLine(line, area.tl());
    }
    return lines;
}

std::vector<VisionHit> VisionMatcher::match(const std::vector<VisionRequest> &requests, Ocr *ocr) {
    std::vector<std::vector<VisionHit>> all = matchEach(requests, ocr, 1);
    std::vector<VisionHit> hits(requests.size());
    for (size_t i = 0; i < all.size(); i++) {
        if (!all[i].empty()) hits[i] = all[i][0];
    }
    return hits;
}

std::vector<VisionHit> VisionMatcher::findAll(const VisionRequest &request, Ocr *ocr) {
    return matchEach({request}, ocr, kMaxHits)[0];
}

std::vector<std::vector<VisionHit>> VisionMatcher::matchEach(const std::vector<VisionRequest> &requests,
                                                             Ocr *ocr, size_t limit) {
    std::vector<std::vector<VisionHit>> hits(requests.size());

    cv::Mat frame = snapshot();
    if (frame.empty()) return hits;

    // 同一個 ROI 的文字辨識在這批 request 之間共用：wait_any 等多段文字時不重複推論。
    // 固定影格時跨呼叫共用。
    TextCache local;
    TextCache &textCache = framePinned ? pinnedText : local;

    auto matchTextRequest = [&](const VisionRequest &request, std::vector<VisionHit> &out) {
        cv::Rect area = clampRoi(frame, request.hasRoi, request.roi);
        std::vector<std::pair<const OcrLine *, TextMatch>> found;
        for (const auto &line: linesIn(*ocr, frame, area, true, textCache)) {
            TextMatch candidate = matchText(request.text, line.text, request.exact);
            if (candidate.similarity >= request.threshold) found.emplace_back(&line, candidate);
        }
        // stable：同分時留閱讀順序在前的那一行。
        std::stable_sort(found.begin(), found.end(), [](const auto &a, const auto &b) {
            return a.second.similarity > b.second.similarity;
        });
        if (found.size() > limit) found.resize(limit);

        for (const auto &[line, textMatch]: found) {
            cv::Rect box = line->spanBox(textMatch.start, textMatch.end);
            VisionHit hit;
            hit.found = true;
            hit.x = box.x;
            hit.y = box.y;
            hit.w = box.width;
            hit.h = box.height;
            hit.cx = box.x + box.width / 2.0;
            hit.cy = box.y + box.height / 2.0;
            hit.confidence = textMatch.similarity;
            hit.text = line->text;
            out.push_back(hit);
        }
    };

    // 同一個 scale 的縮放結果在這批 request 之間共用，灰階轉換同理。
    std::unordered_map<double, cv::Mat> scaledColor;
    std::unordered_map<double, cv::Mat> scaledGray;

    auto baseFrameFor = [&](double scale, bool gray) -> const cv::Mat & {
        auto &bucket = gray ? scaledGray : scaledColor;
        auto it = bucket.find(scale);
        if (it != bucket.end()) return it->second;

        cv::Mat scaled;
        if (scale < 1.0) {
            cv::resize(frame, scaled, cv::Size(), scale, scale, cv::INTER_LINEAR);
        } else {
            scaled = frame;
        }
        if (gray) {
            cv::Mat grayFrame;
            if (scaled.channels() == 4) {
                cv::cvtColor(scaled, grayFrame, cv::COLOR_RGBA2GRAY);
            } else if (scaled.channels() == 3) {
                cv::cvtColor(scaled, grayFrame, cv::COLOR_RGB2GRAY);
            } else {
                grayFrame = scaled;
            }
            scaled = grayFrame;
        }
        return bucket.emplace(scale, scaled).first->second;
    };

    for (size_t i = 0; i < requests.size(); i++) {
        const VisionRequest &request = requests[i];
        if (request.isText()) {
            matchTextRequest(request, hits[i]);
            continue;
        }
        CachedTemplate cachedTpl = templateWithMaskFor(request);
        const cv::Mat &templateImage = cachedTpl.image;
        if (templateImage.empty()) continue;

        cv::Mat target;
        double logicalOffsetX = 0.0;
        double logicalOffsetY = 0.0;

        if (request.hasRoi && request.roi.width > 0 && request.roi.height > 0) {
            // ROI 預裁剪加速：先在原始邏輯影格裁出 ROI 再做 resize / cvtColor，避免對整張全屏做無用運算。
            cv::Rect roiRect = clampRoi(frame, true, request.roi);
            if (roiRect.empty()) continue;

            cv::Mat cropped = frame(roiRect);
            if (request.scale < 1.0) {
                cv::Mat resized;
                cv::resize(cropped, resized, cv::Size(), request.scale, request.scale, cv::INTER_LINEAR);
                cropped = resized;
            }
            if (request.gray) {
                cv::Mat grayCrop;
                if (cropped.channels() == 4) {
                    cv::cvtColor(cropped, grayCrop, cv::COLOR_RGBA2GRAY);
                } else if (cropped.channels() == 3) {
                    cv::cvtColor(cropped, grayCrop, cv::COLOR_RGB2GRAY);
                } else {
                    grayCrop = cropped;
                }
                cropped = grayCrop;
            }
            target = cropped;
            logicalOffsetX = roiRect.x;
            logicalOffsetY = roiRect.y;
        } else {
            target = baseFrameFor(request.scale, request.gray);
        }

        if (target.cols < templateImage.cols || target.rows < templateImage.rows) continue;

        cv::Mat result;
        matchTemplateWithOptionalMask(target, templateImage, cachedTpl.mask, result);

        // 每次取最高分，再把以它為中心、模板大小的範圍壓掉，下一輪就不會在同一個目標旁邊再中。
        const cv::Rect resultBounds(0, 0, result.cols, result.rows);
        while (hits[i].size() < limit) {
            double minVal, maxVal;
            cv::Point minLoc, maxLoc;
            cv::minMaxLoc(result, &minVal, &maxVal, &minLoc, &maxLoc);
            if (maxVal < request.threshold) break;

            // 回到未縮放的影格空間——影格本身已經是邏輯空間，不需要再轉一次。
            VisionHit hit;
            hit.found = true;
            hit.x = logicalOffsetX + maxLoc.x / request.scale;
            hit.y = logicalOffsetY + maxLoc.y / request.scale;
            hit.w = templateImage.cols / request.scale;
            hit.h = templateImage.rows / request.scale;
            hit.cx = hit.x + hit.w / 2.0;
            hit.cy = hit.y + hit.h / 2.0;
            hit.confidence = maxVal;
            hits[i].push_back(hit);

            cv::Rect suppress(maxLoc.x - templateImage.cols / 2, maxLoc.y - templateImage.rows / 2,
                              templateImage.cols, templateImage.rows);
            result(suppress & resultBounds).setTo(-1);
        }
    }

    return hits;
}

VisionHit VisionMatcher::findImageMultiScale(const MultiScaleRequest &request) {
    cv::Mat frame = snapshot();
    if (frame.empty() || request.imagePath.empty()) return {};

    VisionRequest baseReq;
    baseReq.imagePath = request.imagePath;
    baseReq.gray = request.gray;
    baseReq.scale = 1.0;
    CachedTemplate baseCached = templateWithMaskFor(baseReq);
    const cv::Mat &baseTemplate = baseCached.image;
    const cv::Mat &baseMask = baseCached.mask;
    if (baseTemplate.empty()) return {};

    cv::Mat target;
    double logicalOffsetX = 0.0;
    double logicalOffsetY = 0.0;
    if (request.hasRoi && request.roi.width > 0 && request.roi.height > 0) {
        cv::Rect roiRect = clampRoi(frame, true, request.roi);
        if (roiRect.empty()) return {};
        target = frame(roiRect);
        logicalOffsetX = roiRect.x;
        logicalOffsetY = roiRect.y;
    } else {
        target = frame;
    }

    if (request.gray) {
        cv::Mat grayTarget;
        if (target.channels() == 4) {
            cv::cvtColor(target, grayTarget, cv::COLOR_RGBA2GRAY);
        } else if (target.channels() == 3) {
            cv::cvtColor(target, grayTarget, cv::COLOR_RGB2GRAY);
        } else {
            grayTarget = target;
        }
        target = grayTarget;
    }

    constexpr double kMinValidScale = 0.1;
    constexpr double kMaxValidScale = 4.0;
    constexpr double kDedupEps = 0.005;
    std::vector<double> candidates;
    candidates.reserve(32);

    auto pushScale = [&](double s) {
        if (!std::isfinite(s) || s < kMinValidScale || s > kMaxValidScale) return;
        for (double existing : candidates) {
            if (std::abs(existing - s) < kDedupEps) return;
        }
        candidates.push_back(s);
    };

    // 1. 快取比例優先：同一張圖在固定裝置上大多只需 1 次比對即命中
    if (request.useScaleCache) {
        std::lock_guard<std::mutex> lock(scaleHintMutex);
        auto it = scaleHintIndex.find(request.imagePath);
        if (it != scaleHintIndex.end()) {
            scaleHintLru.splice(scaleHintLru.begin(), scaleHintLru, it->second);
            pushScale(it->second->second);
        }
    }

    // 2. 基準解析度錨點（若腳本提供了截圖時的 base_width / base_height）
    if (request.baseWidth > 0 || request.baseHeight > 0) {
        double sx = request.baseWidth > 0 ? static_cast<double>(frame.cols) / request.baseWidth : 0.0;
        double sy = request.baseHeight > 0 ? static_cast<double>(frame.rows) / request.baseHeight : 0.0;
        if (sx > 0.0 && sy > 0.0) {
            double avg = (sx + sy) * 0.5;
            pushScale(avg);
            pushScale(sx);
            pushScale(sy);
            pushScale(avg * 0.95);
            pushScale(avg * 1.05);
        } else {
            double anchor = sx > 0.0 ? sx : sy;
            pushScale(anchor);
            pushScale(anchor * 0.95);
            pushScale(anchor * 1.05);
        }
    }

    // 3. 顯式尺度列表，或區間內居中由內向外展開
    if (!request.scales.empty()) {
        for (double s : request.scales) {
            pushScale(s);
        }
    } else {
        double minS = std::clamp(request.minScale, kMinValidScale, kMaxValidScale);
        double maxS = std::clamp(request.maxScale, minS, kMaxValidScale);
        int count = std::clamp(request.steps, 1, 25);
        std::vector<double> sweep;
        sweep.reserve(static_cast<size_t>(count));
        if (count == 1 || std::abs(maxS - minS) < kDedupEps) {
            sweep.push_back((minS + maxS) * 0.5);
        } else {
            double step = (maxS - minS) / static_cast<double>(count - 1);
            for (int i = 0; i < count; ++i) {
                sweep.push_back(minS + step * i);
            }
        }
        double pivot = (1.0 >= minS && 1.0 <= maxS) ? 1.0 : (minS + maxS) * 0.5;
        std::stable_sort(sweep.begin(), sweep.end(), [pivot](double a, double b) {
            return std::abs(a - pivot) < std::abs(b - pivot);
        });
        for (double s : sweep) {
            pushScale(s);
        }
    }

    VisionHit bestHit;
    const double earlyStopThreshold = std::max(request.threshold, 0.94);

    for (double s : candidates) {
        int scaledW = static_cast<int>(std::lround(baseTemplate.cols * s));
        int scaledH = static_cast<int>(std::lround(baseTemplate.rows * s));
        if (scaledW < 4 || scaledH < 4 || scaledW > target.cols || scaledH > target.rows) {
            continue;
        }

        cv::Mat scaledTpl;
        if (std::abs(s - 1.0) < 0.002) {
            scaledTpl = baseTemplate;
        } else {
            int interp = (s < 1.0) ? cv::INTER_AREA : cv::INTER_LINEAR;
            cv::resize(baseTemplate, scaledTpl, cv::Size(scaledW, scaledH), 0, 0, interp);
        }

        cv::Mat scaledMask;
        if (!baseMask.empty()) {
            if (std::abs(s - 1.0) < 0.002) {
                scaledMask = baseMask;
            } else {
                cv::resize(baseMask, scaledMask, cv::Size(scaledW, scaledH), 0, 0, cv::INTER_NEAREST);
            }
        }
        cv::Mat result;
        matchTemplateWithOptionalMask(target, scaledTpl, scaledMask, result);
        double minVal = 0.0, maxVal = 0.0;
        cv::Point minLoc, maxLoc;
        cv::minMaxLoc(result, &minVal, &maxVal, &minLoc, &maxLoc);

        if (maxVal >= request.threshold && maxVal > bestHit.confidence) {
            bestHit.found = true;
            bestHit.x = logicalOffsetX + maxLoc.x;
            bestHit.y = logicalOffsetY + maxLoc.y;
            bestHit.w = scaledTpl.cols;
            bestHit.h = scaledTpl.rows;
            bestHit.cx = bestHit.x + bestHit.w / 2.0;
            bestHit.cy = bestHit.y + bestHit.h / 2.0;
            bestHit.confidence = maxVal;
            bestHit.matchedScale = s;
            if (request.earlyStop && maxVal >= earlyStopThreshold) {
                break;
            }
        }
    }

    if (bestHit.found && request.useScaleCache) {
        std::lock_guard<std::mutex> lock(scaleHintMutex);
        auto it = scaleHintIndex.find(request.imagePath);
        if (it != scaleHintIndex.end()) {
            it->second->second = bestHit.matchedScale;
            scaleHintLru.splice(scaleHintLru.begin(), scaleHintLru, it->second);
        } else {
            scaleHintLru.emplace_front(request.imagePath, bestHit.matchedScale);
            scaleHintIndex[request.imagePath] = scaleHintLru.begin();
            while (scaleHintIndex.size() > kMaxScaleHintEntries && !scaleHintLru.empty()) {
                scaleHintIndex.erase(scaleHintLru.back().first);
                scaleHintLru.pop_back();
            }
        }
    }

    return bestHit;
}

namespace {

struct PreparedColor {
    uint8_t rMin, rSpan;
    uint8_t gMin, gSpan;
    uint8_t bMin, bSpan;

    static PreparedColor from(const ColorSpec &spec, int pointTol, int defaultTol) {
        int tr, tg, tb;
        if (pointTol >= 0) {
            tr = tg = tb = pointTol;
        } else if (spec.hasBias) {
            tr = spec.dr;
            tg = spec.dg;
            tb = spec.db;
        } else {
            tr = tg = tb = defaultTol;
        }
        auto makeRange = [](uint8_t target, int tol) -> std::pair<uint8_t, uint8_t> {
            int lo = std::max(0, static_cast<int>(target) - tol);
            int hi = std::min(255, static_cast<int>(target) + tol);
            return {static_cast<uint8_t>(lo), static_cast<uint8_t>(hi - lo)};
        };
        auto [rLo, rSp] = makeRange(spec.r, tr);
        auto [gLo, gSp] = makeRange(spec.g, tg);
        auto [bLo, bSp] = makeRange(spec.b, tb);
        return PreparedColor{rLo, rSp, gLo, gSp, bLo, bSp};
    }

    inline bool matches(const uint8_t *px) const {
        return static_cast<uint8_t>(px[0] - rMin) <= rSpan &&
               static_cast<uint8_t>(px[1] - gMin) <= gSpan &&
               static_cast<uint8_t>(px[2] - bMin) <= bSpan;
    }
};

struct PreparedOffset {
    ptrdiff_t byteOffset;
    PreparedColor color;
};

inline bool specMatches(const uint8_t *px, const ColorSpec &spec, int pointTol, int defaultTol) {
    return PreparedColor::from(spec, pointTol, defaultTol).matches(px);
}

}  // namespace

ColorPixel VisionMatcher::getColor(int x, int y) {
    cv::Mat frame = snapshot();
    if (frame.empty() || frame.depth() != CV_8U || frame.channels() < 3) return {};
    if (x < 0 || y < 0 || x >= frame.cols || y >= frame.rows) {
        VMLOGE("getColor(%d, %d) out of bounds for frame %dx%d (clamping to edge)", x, y, frame.cols, frame.rows);
        x = std::clamp(x, 0, frame.cols - 1);
        y = std::clamp(y, 0, frame.rows - 1);
    }

    const uint8_t *px = frame.ptr<uint8_t>(y) + static_cast<size_t>(x) * frame.channels();
    return ColorPixel{true, px[0], px[1], px[2]};
}

bool VisionMatcher::matchColors(const std::vector<ColorPoint> &points, int defaultTolerance) {
    if (points.empty()) return false;
    cv::Mat frame = snapshot();
    if (frame.empty() || frame.depth() != CV_8U || frame.channels() < 3) return false;

    const int channels = frame.channels();
    for (const auto &pt : points) {
        if (pt.x < 0 || pt.y < 0 || pt.x >= frame.cols || pt.y >= frame.rows) return false;
        const uint8_t *px = frame.ptr<uint8_t>(pt.y) + static_cast<size_t>(pt.x) * channels;
        if (!specMatches(px, pt.color, pt.tolerance, defaultTolerance)) return false;
    }
    return true;
}

std::vector<ColorHit> VisionMatcher::findMultiColor(const ColorSpec &firstColor,
                                                    const std::vector<ColorPoint> &offsets,
                                                    int defaultTolerance,
                                                    bool hasRoi,
                                                    const cv::Rect &roi,
                                                    int step,
                                                    size_t limit,
                                                    int minDistance) {
    std::vector<ColorHit> hits;
    if (limit == 0) return hits;

    cv::Mat frame = snapshot();
    if (frame.empty() || frame.depth() != CV_8U || frame.channels() < 3) return hits;

    cv::Rect area = clampRoi(frame, hasRoi, roi);
    if (area.empty()) return hits;

    int minDx = 0, maxDx = 0, minDy = 0, maxDy = 0;
    for (const auto &off : offsets) {
        minDx = std::min(minDx, off.x);
        maxDx = std::max(maxDx, off.x);
        minDy = std::min(minDy, off.y);
        maxDy = std::max(maxDy, off.y);
    }

    int startX = std::max(area.x, -minDx);
    int endX = std::min(area.x + area.width - 1, frame.cols - 1 - maxDx);
    int startY = std::max(area.y, -minDy);
    int endY = std::min(area.y + area.height - 1, frame.rows - 1 - maxDy);
    if (startX > endX || startY > endY) return hits;

    const int channels = frame.channels();
    const ptrdiff_t rowStep = static_cast<ptrdiff_t>(frame.step[0]);
    const int stride = std::max(1, step);
    const long long minDistSq = minDistance > 1
            ? static_cast<long long>(minDistance) * static_cast<long long>(minDistance)
            : 0;

    // 預先編譯首點與所有相對偏移點的位元組位移及無分支區間，消除內層迴圈重複計算。
    const PreparedColor firstPrep = PreparedColor::from(firstColor, -1, defaultTolerance);
    std::vector<PreparedOffset> prepOffsets;
    prepOffsets.reserve(offsets.size());
    for (const auto &off : offsets) {
        ptrdiff_t byteOff = static_cast<ptrdiff_t>(off.y) * rowStep +
                            static_cast<ptrdiff_t>(off.x) * channels;
        prepOffsets.push_back(PreparedOffset{
                byteOff,
                PreparedColor::from(off.color, off.tolerance, defaultTolerance),
        });
    }

    auto verifyAndRecord = [&](const uint8_t *px, int x, int y) -> bool {
        for (const auto &off : prepOffsets) {
            if (!off.color.matches(px + off.byteOffset)) return false;
        }
        if (minDistSq > 0) {
            for (const auto &existing : hits) {
                long long dx = static_cast<long long>(x) - existing.x;
                long long dy = static_cast<long long>(y) - existing.y;
                if (dx * dx + dy * dy < minDistSq) return false;
            }
        }
        hits.push_back(ColorHit{true, x, y});
        return hits.size() >= limit;
    };

#if MOONCLICKER_HAS_NEON
    const bool useNeon = (stride == 1 && channels == 4);
    const uint8x16_t vRMin = vdupq_n_u8(firstPrep.rMin);
    const uint8x16_t vRSpan = vdupq_n_u8(firstPrep.rSpan);
    const uint8x16_t vGMin = vdupq_n_u8(firstPrep.gMin);
    const uint8x16_t vGSpan = vdupq_n_u8(firstPrep.gSpan);
    const uint8x16_t vBMin = vdupq_n_u8(firstPrep.bMin);
    const uint8x16_t vBSpan = vdupq_n_u8(firstPrep.bSpan);
#endif

    for (int y = startY; y <= endY; y += stride) {
        const uint8_t *row = frame.ptr<uint8_t>(y);
        int x = startX;

#if MOONCLICKER_HAS_NEON
        if (useNeon) {
            // ARM64 NEON 一次向量化比對 16 個 RGBA 像素，未命中整批直接跳過。
            for (; x + 15 <= endX; x += 16) {
                const uint8_t *px = row + static_cast<size_t>(x) * 4;
                uint8x16x4_t rgba = vld4q_u8(px);
                uint8x16_t rOk = vcleq_u8(vsubq_u8(rgba.val[0], vRMin), vRSpan);
                uint8x16_t gOk = vcleq_u8(vsubq_u8(rgba.val[1], vGMin), vGSpan);
                uint8x16_t bOk = vcleq_u8(vsubq_u8(rgba.val[2], vBMin), vBSpan);
                uint8x16_t mask = vandq_u8(vandq_u8(rOk, gOk), bOk);
                if (vmaxvq_u8(mask) == 0) continue;

                alignas(16) uint8_t lanes[16];
                vst1q_u8(lanes, mask);
                for (int lane = 0; lane < 16; ++lane) {
                    if (lanes[lane] != 0) {
                        int cx = x + lane;
                        if (verifyAndRecord(px + static_cast<size_t>(lane) * 4, cx, y)) {
                            return hits;
                        }
                    }
                }
            }
        }
#endif

        for (; x <= endX; x += stride) {
            const uint8_t *px = row + static_cast<size_t>(x) * channels;
            if (!firstPrep.matches(px)) continue;
            if (verifyAndRecord(px, x, y)) return hits;
        }
    }

    return hits;
}



bool VisionMatcher::saveSnapshot(const std::string &absPath, bool hasRoi, const cv::Rect &roi) {
    cv::Mat frame = snapshot();
    if (frame.empty()) return false;
    cv::Mat out = frame;
    if (hasRoi) {
        cv::Rect area = clampRoi(frame, true, roi);
        if (area.width <= 0 || area.height <= 0) return false;
        out = frame(area);
    }
    std::error_code ec;
    std::filesystem::path p(absPath);
    if (p.has_parent_path()) {
        std::filesystem::create_directories(p.parent_path(), ec);
    }
    // VisionMatcher 內部影格為 RGBA（NativeImageReader AIMAGE_FORMAT_RGBA_8888），
    // OpenCV cv::imwrite 預設輸入為 BGR/BGRA，必須先轉換通道，否則截圖紅藍通道會互調。
    // 同時對 4 通道轉為 3 通道 BGR 可避免部分虛擬螢幕 alpha 非 255 造成透明異常並相容 JPEG。
    cv::Mat encoded;
    if (out.channels() == 4) {
        cv::cvtColor(out, encoded, cv::COLOR_RGBA2BGR);
    } else if (out.channels() == 3) {
        cv::cvtColor(out, encoded, cv::COLOR_RGB2BGR);
    } else {
        encoded = out;
    }
    return cv::imwrite(absPath, encoded);
}
