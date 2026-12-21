#include "VisionMatcher.h"
#include "Ocr.h"
#include "TextMatch.h"

#include <opencv2/imgproc.hpp>
#include <opencv2/imgcodecs.hpp>
#include <filesystem>
#include <android/log.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <sys/stat.h>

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
    {
        std::lock_guard<std::mutex> lock(frameMutex);
        if (stopped) return;
        frame.copyTo(latestFrame);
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
    }
    frameCv.notify_all();
}

std::string VisionMatcher::resolvePath(const std::string &relative) const {
    if (!relative.empty() && relative[0] == '/') return relative;
    return scriptDir + relative;
}

bool VisionMatcher::templateExists(const VisionRequest &request) {
    return !templateFor(request).empty();
}

cv::Mat VisionMatcher::templateFor(const VisionRequest &request) {
    // 快取鍵要包含前處理參數——同一張圖用不同 gray/scale 是不同的模板。
    std::string key = request.imagePath + "|" + (request.gray ? "g" : "c") + "|" +
                      std::to_string(request.scale);

    std::lock_guard<std::mutex> lock(cacheMutex);
    auto cached = cache.find(key);
    if (cached != cache.end()) return cached->second;

    cv::Mat image = cv::imread(request.imagePath, cv::IMREAD_UNCHANGED);
    if (image.empty()) {
        VMLOGE("Failed to load template image: %s", request.imagePath.c_str());
        cache[key] = cv::Mat();  // 記住失敗，不要每幀都重試讀檔
        return {};
    }

    // 模板是邏輯空間的產物，影格現在也是（distributor 已經把 v 轉正，見 ADR-0017），
    // 兩者同一個方向，不需要再轉模板去對齊。見 ADR-0013。

    if (image.channels() == 3) {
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
    }

    cache[key] = image;
    return image;
}

cv::Mat VisionMatcher::snapshot() {
    if (framePinned) return pinnedFrame;
    std::lock_guard<std::mutex> lock(frameMutex);
    cv::Mat frame;
    latestFrame.copyTo(frame);
    return frame;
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
        cv::Mat templateImage = templateFor(request);
        if (templateImage.empty()) continue;

        const cv::Mat &base = baseFrameFor(request.scale, request.gray);
        cv::Mat target;
        int offsetX = 0;
        int offsetY = 0;

        if (request.hasRoi && request.roi.width > 0 && request.roi.height > 0) {
            // ROI 是邏輯座標，影格現在也是邏輯空間，直接套用縮放即可，不需要座標轉換。
            int x = std::max(0, static_cast<int>(request.roi.x * request.scale));
            int y = std::max(0, static_cast<int>(request.roi.y * request.scale));
            int w = std::min(static_cast<int>(request.roi.width * request.scale), base.cols - x);
            int h = std::min(static_cast<int>(request.roi.height * request.scale), base.rows - y);

            if (w < templateImage.cols || h < templateImage.rows) continue;

            target = base(cv::Rect(x, y, w, h));
            offsetX = x;
            offsetY = y;
        } else {
            target = base;
        }

        if (target.cols < templateImage.cols || target.rows < templateImage.rows) continue;

        cv::Mat result;
        cv::matchTemplate(target, templateImage, result, cv::TM_CCOEFF_NORMED);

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
            hit.x = (maxLoc.x + offsetX) / request.scale;
            hit.y = (maxLoc.y + offsetY) / request.scale;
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

namespace {

inline bool channelMatches(uint8_t actual, uint8_t target, int tol) {
    return std::abs(static_cast<int>(actual) - static_cast<int>(target)) <= tol;
}

inline bool specMatches(const uint8_t *px, const ColorSpec &spec, int pointTol, int defaultTol) {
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
    return channelMatches(px[0], spec.r, tr) &&
           channelMatches(px[1], spec.g, tg) &&
           channelMatches(px[2], spec.b, tb);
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
    const int stride = std::max(1, step);
    const long long minDistSq = minDistance > 1
            ? static_cast<long long>(minDistance) * static_cast<long long>(minDistance)
            : 0;

    for (int y = startY; y <= endY; y += stride) {
        const uint8_t *row = frame.ptr<uint8_t>(y);
        for (int x = startX; x <= endX; x += stride) {
            const uint8_t *px = row + static_cast<size_t>(x) * channels;
            if (!specMatches(px, firstColor, -1, defaultTolerance)) continue;

            bool allMatch = true;
            for (const auto &off : offsets) {
                const uint8_t *opx = frame.ptr<uint8_t>(y + off.y) +
                                     static_cast<size_t>(x + off.x) * channels;
                if (!specMatches(opx, off.color, off.tolerance, defaultTolerance)) {
                    allMatch = false;
                    break;
                }
            }
            if (!allMatch) continue;

            if (minDistSq > 0) {
                bool tooClose = false;
                for (const auto &existing : hits) {
                    long long dx = static_cast<long long>(x) - existing.x;
                    long long dy = static_cast<long long>(y) - existing.y;
                    if (dx * dx + dy * dy < minDistSq) {
                        tooClose = true;
                        break;
                    }
                }
                if (tooClose) continue;
            }

            hits.push_back(ColorHit{true, x, y});
            if (hits.size() >= limit) return hits;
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
    return cv::imwrite(absPath, out);
}
