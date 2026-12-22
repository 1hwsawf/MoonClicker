#pragma once

#include "VisionMatcher.h"

#include <cstdint>
#include <string>
#include <vector>

namespace moonclicker {

/**
 * 顏色解析與色差計算工具：
 * 支援 `#RRGGBB`、`0xRRGGBB`、`RRGGBB` 以及偏色語法 `0xRRGGBB-0xDRDGDB`、
 * 大漠/按鍵精靈風格多點字串 `dx1|dy1|0xRRGGBB,dx2|dy2|#RRGGBB-#101010|tol`。
 */
namespace color_utils {

bool parseHexRgb(const std::string &raw, uint8_t &r, uint8_t &g, uint8_t &b);

bool parseColorSpecString(const std::string &raw, ColorSpec &outSpec, std::string &errOut);

bool parseColorPointListString(const std::string &raw,
                               bool allowEmpty,
                               std::vector<ColorPoint> &outPoints,
                               std::string &errOut);

inline uint32_t packRgb(uint8_t r, uint8_t g, uint8_t b) {
    return (static_cast<uint32_t>(r) << 16) |
           (static_cast<uint32_t>(g) << 8) |
           static_cast<uint32_t>(b);
}

std::string formatHex(uint8_t r, uint8_t g, uint8_t b);

/** 切比雪夫最大通道色差 max(|ΔR|, |ΔG|, |ΔB|)，範圍 0..255。 */
int maxChannelDiff(uint8_t r1, uint8_t g1, uint8_t b1,
                   uint8_t r2, uint8_t g2, uint8_t b2);

/** 歐式 RGB 色差 sqrt(ΔR² + ΔG² + ΔB²)，範圍 0..441.67。 */
double euclideanDiff(uint8_t r1, uint8_t g1, uint8_t b1,
                     uint8_t r2, uint8_t g2, uint8_t b2);

/** 歸一化相似度 1.0 - maxDiff / 255.0，與 VisionMatcher 容差語義一致。 */
double similarityFromRgb(uint8_t r1, uint8_t g1, uint8_t b1,
                         uint8_t r2, uint8_t g2, uint8_t b2);

/** 判斷兩色是否在 [tolerance] 或 [spec] 偏色範圍內相似。 */
bool isSimilarColor(uint8_t r, uint8_t g, uint8_t b,
                    const ColorSpec &target, int tolerance);

/** RGB (0..255) 轉 HSV：h ∈ [0, 360), s ∈ [0, 1], v ∈ [0, 1]。 */
void rgbToHsv(uint8_t r, uint8_t g, uint8_t b, double &h, double &s, double &v);

}  // namespace color_utils
}  // namespace moonclicker
