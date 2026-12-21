#pragma once

#include <vector>

namespace moonclicker {

struct HumanTapResult {
    int downX;
    int downY;
    int upX;
    int upY;
    long holdMs;
};

/**
 * 生成拟人化点击参数：
 * - 落点服从以 (x, y) 为中心的二维截断高斯分布（半径 radius，95% 集中在中心附近，绝不越界）
 * - 按压时长在 [minHoldMs, maxHoldMs] 间随机抖动
 * - 抬起坐标允许 ±driftPx 范围内的微幅手指漂移
 */
HumanTapResult generateHumanTap(
        int x,
        int y,
        int radius = 8,
        long minHoldMs = 45,
        long maxHoldMs = 110,
        int driftPx = 2);

/**
 * 生成拟人化三阶贝塞尔曲线滑动轨迹，返回扁平坐标数组 [x0, y0, x1, y1, ...]：
 * - 两个控制点沿起终点法线方向随机偏移，模拟手指自然弧度（curvature 为弧度系数）
 * - 使用 Smoothstep (3t^2 - 2t^3) S 型时间重映射，模拟起步加速与落点减速
 * - 中间点附带微小手部抖动（首尾两点保持精准，避免误触）
 */
std::vector<int> generateBezierSwipe(
        int x1,
        int y1,
        int x2,
        int y2,
        int steps = 20,
        double curvature = 0.15,
        int jitterPx = 2);

/** 为滑动总时长附加 ±jitterRatio 的随机抖动，最低保证 80ms。 */
long jitterSwipeDuration(long baseDurationMs, double jitterRatio = 0.12);

}  // namespace moonclicker
