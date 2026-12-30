#ifndef MOONCLICKER_OCR_H
#define MOONCLICKER_OCR_H

#include <onnxruntime_cxx_api.h>
#include <opencv2/core.hpp>

#include <cstdint>
#include <string>
#include <vector>

enum class OcrPreset {
    FAST,
    ACCURATE,
};

enum class OcrExecutionProvider {
    AUTO,
    NNAPI,
    XNNPACK,
    CPU,
};

struct OcrColorRgb {
    uint8_t r = 0;
    uint8_t g = 0;
    uint8_t b = 0;
};

struct OcrRecognizeOptions {
    bool hasPreset = false;
    OcrPreset preset = OcrPreset::FAST;
    double scale = 0.0;              // <= 0 表示自动（单行小图自动 2x~3x）
    std::vector<OcrColorRgb> colors; // 非空时仅保留容差内颜色像素
    int tolerance = 24;
    bool hasOutlineColor = false;
    OcrColorRgb outlineColor{};
    bool binarize = false;
    std::string whitelist;           // 非空时按 UTF-8 字符集过滤（支持 digits/number/alnum/hex 预设）
    float minConfidence = 0.0f;      // 置信度阈值 [0.0, 1.0]，低于该值的行将被过滤
    int rotateDegrees = 0;           // ROI 方向矫正（仅 0 / 90 / 180 / 270 顺时针生效）
};

/** 一行辨識結果。`box` 是輸入影像的座標（已加回 ROI 偏移）。 */
struct OcrLine {
    std::string text;
    float confidence = 0;  // CTC 解碼時每個輸出字元機率的平均
    cv::Rect box;
    /**
     * `text` 每個 codepoint 的水平範圍 [x0, x1)，輸入影像座標。字的中心取自 CTC 輸出該字元的
     * 時間步，邊界是相鄰兩字中心的中點（見 Ocr.cpp 的 widenSpans）。直書（辨識前旋轉過）的行
     * 沒有這項資料，為空。
     */
    std::vector<std::pair<float, float>> spans;

    /** codepoint 範圍 [start, end) 在影像中的框；沒有 spans 時回傳整行的框。 */
    cv::Rect spanBox(int start, int end) const;
};

/** 一次呼叫各階段的耗時，給延遲量測用。 */
struct OcrTiming {
    double detMs = 0;  // 偵測：前處理＋推論＋後處理
    double recMs = 0;  // 辨識：裁切＋前處理＋推論＋解碼（所有行加總）
};

/**
 * PP-OCRv6 small 的偵測與辨識（ADR-0018）。推論走 ONNX Runtime 的 CPU EP，
 * 前後處理沿用選型研究（`docs/research/ocr-engine-selection.md`）量測時的設定。
 *
 * 輸入一律是 BGR（`CV_8UC3`）——PP-OCR 以 BGR 訓練。不是執行緒安全的：一個實例同一時間
 * 只給一條執行緒用。ORT 沒有 OpenMP 那種執行緒限制，建立與推論可以在不同執行緒。
 */
class Ocr {
public:
    /**
     * 載入 [packDir] 內的 `libonnxruntime.so`、`det.onnx`、`rec.onnx`、`dict.txt`。
     * @param threads ORT 的 intra-op 執行緒數；最佳值因機型而異，由校準決定。
     * @throws std::runtime_error 任何一個檔案載入失敗。
     */
    Ocr(const std::string &packDir, int threads, OcrPreset preset = OcrPreset::FAST,
        OcrExecutionProvider provider = OcrExecutionProvider::AUTO);

    OcrPreset preset() const { return activePreset; }
    const char *presetName() const { return activePreset == OcrPreset::ACCURATE ? "accurate" : "fast"; }
    OcrExecutionProvider executionProvider() const { return activeProvider; }
    const char *executionProviderName() const;

    /**
     * 带可选预处理参数、小图单行跳过 det 加速与结构化日志的离线 OCR 识别入口。
     * 所有坐标均还原为屏幕绝对坐标。
     */
    std::vector<OcrLine> recognizeWithOptions(const cv::Mat &bgr, const cv::Rect &roi,
                                              const OcrRecognizeOptions &opts,
                                              uint64_t frameId, bool reused,
                                              OcrTiming *timing = nullptr);

    /**
     * 把 [roi] 內的影像當成單一文字行直接辨識，不經偵測——讀數值用。
     * 七段式數字與小字 `/` 在偵測＋辨識下會被切碎，直接辨識才讀得對。
     */
    OcrLine recognize(const cv::Mat &bgr, const cv::Rect &roi, OcrTiming *timing = nullptr);

    /** 在 [roi] 內偵測所有文字行後逐行辨識，依 y、x 排序。 */
    std::vector<OcrLine> detectAndRecognize(const cv::Mat &bgr, const cv::Rect &roi,
                                            OcrTiming *timing = nullptr);

    /**
     * 以固定形狀的假輸入跑一次偵測＋辨識，回傳毫秒數。推論耗時只取決於張量形狀，
     * 所以校準執行緒數不需要真的影像。
     */
    double timeDummyInference();

private:
    /** 單輸入單輸出的 ONNX 模型。 */
    struct Model {
        Ort::Session session{nullptr};
        std::string input;
        std::string output;
    };

    static Model load(const std::string &path, int threads,
                      OcrExecutionProvider requested,
                      OcrExecutionProvider *resolvedOut = nullptr);

    /** 推論一次：輸入 NCHW float blob（N=1），輸出複製成 N 維 float Mat。 */
    static cv::Mat run(Model &model, const cv::Mat &blob);

    /** 辨識一行；spans 是 [crop] 的座標。 */
    OcrLine recognizeCrop(const cv::Mat &crop);

    OcrPreset activePreset = OcrPreset::FAST;
    OcrExecutionProvider activeProvider = OcrExecutionProvider::CPU;
    std::string recModelName;
    Model det;
    Model rec;
    std::vector<std::string> dict;
};

#endif // MOONCLICKER_OCR_H
