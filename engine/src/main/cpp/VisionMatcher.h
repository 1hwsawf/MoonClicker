#ifndef MOONCLICKER_VISION_MATCHER_H
#define MOONCLICKER_VISION_MATCHER_H

#include <opencv2/core.hpp>
#include <array>
#include <condition_variable>
#include <list>
#include <map>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

class Ocr;
struct OcrLine;
struct OcrRecognizeOptions;

/** 模板 LRU 缓存统计快照（供观测内存占用与淘汰计数）。 */
struct TemplateCacheStats {
    size_t entries = 0;
    size_t bytes = 0;
    size_t maxEntries = 0;
    size_t maxBytes = 0;
    uint64_t hits = 0;
    uint64_t misses = 0;
    uint64_t evictions = 0;
};

/** 单帧内存缓存视图（一帧多用，仅保留最新 1 帧复用缓冲，避免历史帧队列与 GC/OOM）。 */
struct FrameBuffer {
    int width = 0;
    int height = 0;
    int stride = 0;
    uint64_t frameId = 0;
    int64_t timestampMs = 0;
    cv::Mat buffer;
    bool locked = false;
    bool reused = false;

    bool isValid() const {
        return !buffer.empty() && width > 0 && height > 0 && stride >= width * 4;
    }
};

/**
 * 一個要找的目標：模板圖片（[imagePath]）或文字（[text]），兩者擇一。`roi` 用**邏輯空間**座標
 * （腳本看到的那個），影格本身就是邏輯空間。
 */
struct VisionRequest {
    std::string imagePath;      // 絕對路徑；文字請求為空
    std::string text;           // 要找的文字；模板請求為空
    bool exact = false;         // 文字與整行比對，而不是找子字串（見 TextMatch.h）
    /** 模板是比對分數的下限，文字是 Levenshtein 相似度的下限。 */
    double threshold = 0.8;
    double scale = 1.0;         // 比對前把影格與模板一起縮小，純粹是效能旋鈕；只用於模板
    bool gray = false;          // 只用於模板
    bool hasRoi = false;
    cv::Rect roi;               // 邏輯空間

    bool isText() const { return !text.empty(); }
};

/** 命中的位置。**全部都是邏輯空間座標**——可以直接餵給 input.tap。 */
struct VisionHit {
    bool found = false;
    double x = 0, y = 0;        // 左上角
    double w = 0, h = 0;
    double cx = 0, cy = 0;      // 中心點
    /** 模板是比對分數，文字是相似度——都是 `threshold` 比較的那個值。 */
    double confidence = 0;
    /** 文字請求命中的那一整行的辨識結果。 */
    std::string text;
    /** 多尺度找圖命中的實際縮放倍數（一般找圖為 0）。 */
    double matchedScale = 0.0;
};

/**
 * 多尺度模板找圖請求：針對不同解析度/DPI 裝置自動縮放模板並搜尋最佳命中。
 * 可指定顯式 `scales` 列表、基準解析度 `baseWidth`/`baseHeight`，或範圍 `[minScale, maxScale]` + `steps`。
 */
struct MultiScaleRequest {
    std::string imagePath;
    double threshold = 0.8;
    double minScale = 0.5;
    double maxScale = 1.5;
    int steps = 9;
    std::vector<double> scales;   // 若非空，優先使用顯式縮放倍數列表
    int baseWidth = 0;            // 模板截圖時的基準寬度（可選，會推算目標縮放比例並優先嘗試）
    int baseHeight = 0;           // 模板截圖時的基準高度（可選）
    bool gray = false;
    bool hasRoi = false;
    cv::Rect roi;
    bool earlyStop = true;        // 高信心度（>= max(threshold, 0.94)）時提前中止其餘尺度掃描
    bool useScaleCache = true;    // 優先嘗試該模板上次命中的最佳縮放比例
};

/** 單一顏色規格（RGB 及可選的各通道容差偏移，例如 `#FF0000-#101010`）。 */
struct ColorSpec {
    uint8_t r = 0;
    uint8_t g = 0;
    uint8_t b = 0;
    uint8_t dr = 0;
    uint8_t dg = 0;
    uint8_t db = 0;
    bool hasBias = false;
};

/** 一個顏色採樣點：在 matchColors 為絕對座標，在 findMultiColor 為相對第一個點的偏移。 */
struct ColorPoint {
    int x = 0;
    int y = 0;
    ColorSpec color;
    int tolerance = -1;  // < 0 表示沿用點本身的 bias 或全域 tolerance
};

/** 單點取色結果。 */
struct ColorPixel {
    bool valid = false;
    uint8_t r = 0;
    uint8_t g = 0;
    uint8_t b = 0;
};

/** 多點找色命中位置（邏輯空間座標）。 */
struct ColorHit {
    bool found = false;
    int x = 0;
    int y = 0;
};

/**
 * 持有虛擬顯示最新的一張影格，並在被要求時對它跑 `cv::matchTemplate`。
 *
 * 比對不是每幀無條件執行：影格回呼只存下影格並喚醒等待者，OpenCV 只在腳本真的呼叫
 * `vision.find` / `vision.wait` 時才跑。
 *
 * 影格已經是邏輯空間（distributor 在源頭把 v 消掉，見 ADR-0017），這裡不再做任何座標轉換。
 */
class VisionMatcher {
public:
    /**
     * @param rotation 啟動當下的 VD rotation（Surface.ROTATION_*，純粹是給 Lua `screen.rotation`
     *   讀的中繼資料）。frameWidth/frameHeight 是 distributor 轉正後的影格尺寸，兩者在整場執行
     *   期間都固定不變——AImageReader 不會在 VD 中途旋轉時重開，見 ADR-0017 的 Consequences。
     */
    VisionMatcher(int frameWidth, int frameHeight, int rotation, std::string scriptDir);
    ~VisionMatcher();

    int rotation() const { return displayRotation; }

    /** 目標顯示器的邏輯尺寸——就是建立時固定的 frameWidth/frameHeight，不再隨旋轉互換。 */
    void logicalSize(int &width, int &height) const;

    /** 影格送達（由 AImageReader 的執行緒呼叫）。只複製並喚醒等待者，不做比對。 */
    void onFrame(const cv::Mat &frame);

    /** 目前的影格序號；0 表示還沒收到任何影格。 */
    uint64_t frameCounter() const;

    /**
     * 等到序號大於 [after] 的影格出現。
     * @return true 表示有新影格；false 表示逾時或已 shutdown。
     */
    bool waitForFrameAfter(uint64_t after, long timeoutMs);

    /**
     * 對最新影格比對 [requests]，回傳與其等長的結果。沒有影格時全部 found = false。
     * 有文字請求時 [ocr] 不可為 null；同一次呼叫內 `roi` 相同的文字請求共用一次辨識。
     * OCR 推論失敗會拋 std::exception，由呼叫端轉成 Lua error。
     */
    std::vector<VisionHit> match(const std::vector<VisionRequest> &requests, Ocr *ocr = nullptr);

    /**
     * 對最新影格找出 [request] 的所有命中，依 confidence 由高到低，至多 [kMaxHits] 個；第一個與
     * [match] 的結果相同。文字請求每一行至多一個；模板請求彼此重疊超過模板一半的只留最像的。
     */
    std::vector<VisionHit> findAll(const VisionRequest &request, Ocr *ocr = nullptr);

    /**
     * 多尺度自適應模板比對：依優先序（快取比例 -> 基準解析度錨點 -> 居中由內向外掃描）
     * 縮放模板並比對最新影格，回傳全域最高信心的命中結果（附帶 matchedScale）。
     */
    VisionHit findImageMultiScale(const MultiScaleRequest &request);

    static constexpr size_t kMaxHits = 100;

    /**
     * 對最新影格的 [roi] 讀文字（邏輯空間；hasRoi 為 false 時是整張）。[detect] 為 false 時把 ROI
     * 當成單一文字行直接辨識，回傳至多一項；true 時偵測所有行後逐行辨識。沒有影格或沒有字時回傳空。
     */
    std::vector<OcrLine> readText(Ocr &ocr, bool hasRoi, const cv::Rect &roi, bool detect);

    /** 讀取最新影格上 `(x, y)` 的 RGB 顏色（邏輯空間）；無影格或越界時 `valid = false`。 */
    ColorPixel getColor(int x, int y);

    /** 判定最新影格上所有指定座標的顏色是否皆在容差內符合（多點比色）。 */
    bool matchColors(const std::vector<ColorPoint> &points, int defaultTolerance);

    /** 在最新影格的 ROI 內搜尋符合 `firstColor` 與所有相對偏移點 `offsets` 的位置（多點找色）。 */
    std::vector<ColorHit> findMultiColor(const ColorSpec &firstColor,
                                         const std::vector<ColorPoint> &offsets,
                                         int defaultTolerance,
                                         bool hasRoi,
                                         const cv::Rect &roi,
                                         int step,
                                         size_t limit,
                                         int minDistance);

    /**
     * 固定目前最新的影格：之後的 [match]、[findAll]、[readText]、顏色比對都看這一張，同一區域的文字辨識
     * 也只做一次，直到 [unpinFrame]。只在腳本執行緒呼叫（vision.wait_until）。
     */
    void pinFrame();
    void unpinFrame();
    bool isFramePinned() const { return framePinned; }

    /**
     * 核心取帧逻辑：
     * 1. !forceRefresh && locked && 缓冲有效 -> 返回现有缓存（reused = true）；
     * 2. 否则抓取最新帧拷贝至复用缓存，frameId++，reused = false；
     * 3. 分辨率变化时自动重分配缓存并重置 locked = false。
     */
    FrameBuffer getActiveFrame(bool forceRefresh = false);

    /** screen.keep_frame(true/false)：true 时强制抓一帧并锁定；false 时解除锁定。 */
    bool keepFrame(bool enable);

    /** screen.capture()：强制刷新一帧并返回 {width, height, frame_id}。 */
    bool captureFrame(int &width, int &height, uint64_t &frameId);

    /** 带选项的纯内存裁剪 OCR 识别（直接从 getActiveFrame(false) 裁剪，不落盘不编解码 PNG）。 */
    std::vector<OcrLine> ocrRecognize(Ocr &ocr, const cv::Rect &roi, const OcrRecognizeOptions &opts);

    /** 喚醒所有等待者並讓後續等待立刻返回（停止腳本時呼叫）。 */
    void shutdown();

    /** 解析腳本相對路徑成絕對路徑。 */
    std::string resolvePath(const std::string &relative) const;

    /** 將最新影格（或指定 ROI）存成 PNG 檔，成功回傳 true。 */
    bool saveSnapshot(const std::string &absPath, bool hasRoi = false, const cv::Rect &roi = cv::Rect());

    /** 模板檔案是否讀得到——讓 Lua 端可以報出有意義的錯誤而不是靜默找不到。 */
    bool templateExists(const VisionRequest &request);

    /** 清空模板 LRU 快取與多尺度比例提示快取（對稱生命週期清理，防止長時間切腳本記憶體膨脹）。 */
    void clearTemplateCache();

    /** 取得目前模板 LRU 快取統計快照。 */
    TemplateCacheStats templateCacheStats() const;

    static constexpr size_t kMaxTemplateCacheEntries = 128;
    static constexpr size_t kMaxTemplateCacheBytes = 64ULL * 1024ULL * 1024ULL;
    static constexpr size_t kMaxScaleHintEntries = 256;

private:
    /** 文字辨識結果，鍵是 {x, y, w, h, detect}。 */
    using TextCache = std::map<std::array<int, 5>, std::vector<OcrLine>>;

    /** 最新影格的複本（固定影格時是那一張）；沒有影格時為空。 */
    cv::Mat snapshot();

    /** 每個 request 的所有命中，各自依 confidence 由高到低，至多 [limit] 個。 */
    std::vector<std::vector<VisionHit>> matchEach(const std::vector<VisionRequest> &requests, Ocr *ocr,
                                                  size_t limit);

    /** [frame] 的 [area] 內的文字行（影格座標），先查 [cache]。 */
    const std::vector<OcrLine> &linesIn(Ocr &ocr, const cv::Mat &frame, const cv::Rect &area, bool detect,
                                        TextCache &cache);

    /** 影格中 [roi]（hasRoi 為 false 時整張）與影格邊界的交集。 */
    cv::Rect clampRoi(const cv::Mat &frame, bool hasRoi, const cv::Rect &roi) const;

    struct CachedTemplate {
        cv::Mat image;
        cv::Mat mask;   // 單通道 8-bit Alpha 掩碼（非透明像素=255，透明=0）；無透明背景時為空
        bool hasMask = false;
    };

    /** 取得（必要時載入並快取）已套用 gray/scale 前處理與可選 Alpha 掩碼的模板。 */
    CachedTemplate templateWithMaskFor(const VisionRequest &request);

    /** 取得（必要時載入並快取）已套用 gray/scale 前處理的模板。失敗回傳空 Mat。 */
    cv::Mat templateFor(const VisionRequest &request);

    const int frameWidth;
    const int frameHeight;
    const int displayRotation;
    const std::string scriptDir;

    mutable std::mutex frameMutex;
    std::condition_variable frameCv;
    cv::Mat latestFrame;
    // 雙槽複用影格池（僅在 onFrame 執行緒使用），搭配 refcount==1 判定實現 snapshot() 零拷貝。
    std::array<cv::Mat, 3> framePool;
    size_t framePoolCursor = 0;
    uint64_t frames = 0;
    bool stopped = false;

    struct TemplateCacheNode {
        std::string key;
        CachedTemplate tpl;
        size_t bytes = 0;
    };

    mutable std::mutex cacheMutex;
    std::list<TemplateCacheNode> cacheLru;
    std::unordered_map<std::string, std::list<TemplateCacheNode>::iterator> cacheIndex;
    size_t cacheBytes = 0;
    uint64_t cacheHits = 0;
    uint64_t cacheMisses = 0;
    uint64_t cacheEvictions = 0;

    mutable std::mutex scaleHintMutex;
    std::list<std::pair<std::string, double>> scaleHintLru;
    std::unordered_map<std::string, std::list<std::pair<std::string, double>>::iterator> scaleHintIndex;

    // 单帧内存缓存与锁定状态（由 frameMutex 保护，跨线程安全；分辨率变化或停止时自动解锁）。
    FrameBuffer activeFrameBuffer;
    uint64_t activeFrameSeq = 0;
    int64_t latestFrameTsMs = 0;

    // 固定影格只在腳本執行緒讀寫，不需要鎖。
    bool framePinned = false;
    cv::Mat pinnedFrame;
    TextCache pinnedText;
};

#endif // MOONCLICKER_VISION_MATCHER_H
