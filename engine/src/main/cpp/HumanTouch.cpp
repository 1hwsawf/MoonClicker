#include "HumanTouch.h"

#include <algorithm>
#include <cmath>
#include <random>

namespace moonclicker {
namespace {

std::mt19937_64 &threadRng() {
    thread_local std::mt19937_64 rng([] {
        std::random_device rd;
        std::seed_seq seq{rd(), rd(), rd(), rd()};
        return std::mt19937_64(seq);
    }());
    return rng;
}

int clampNonNeg(double v) {
    return std::max(0, static_cast<int>(std::lround(v)));
}

double sampleTruncatedGaussian(double sigma, double limit) {
    if (limit <= 0.0 || sigma <= 0.0) return 0.0;
    std::normal_distribution<double> dist(0.0, sigma);
    double v = dist(threadRng());
    return std::clamp(v, -limit, limit);
}

}  // namespace

HumanTapResult generateHumanTap(
        int x,
        int y,
        int radius,
        long minHoldMs,
        long maxHoldMs,
        int driftPx) {
    int safeRadius = std::clamp(radius, 0, 200);
    int safeDrift = std::clamp(driftPx, 0, 30);
    long loHold = std::max(10L, minHoldMs);
    long hiHold = std::max(loHold, maxHoldMs);

    // 2.2 sigma 覆盖 ~97% 落点，超出半径则截断，保证始终命中目标热区
    double sigma = safeRadius > 0 ? (static_cast<double>(safeRadius) / 2.2) : 0.0;
    double dx = sampleTruncatedGaussian(sigma, static_cast<double>(safeRadius));
    double dy = sampleTruncatedGaussian(sigma, static_cast<double>(safeRadius));

    // 确保二维欧氏距离也不超过 safeRadius
    if (safeRadius > 0) {
        double distSq = dx * dx + dy * dy;
        double maxSq = static_cast<double>(safeRadius) * static_cast<double>(safeRadius);
        if (distSq > maxSq) {
            double scale = static_cast<double>(safeRadius) / std::sqrt(distSq);
            dx *= scale;
            dy *= scale;
        }
    }

    int downX = clampNonNeg(static_cast<double>(x) + dx);
    int downY = clampNonNeg(static_cast<double>(y) + dy);

    int upX = downX;
    int upY = downY;
    if (safeDrift > 0) {
        std::uniform_int_distribution<int> driftDist(-safeDrift, safeDrift);
        upX = std::max(0, downX + driftDist(threadRng()));
        upY = std::max(0, downY + driftDist(threadRng()));
    }

    std::uniform_int_distribution<long> holdDist(loHold, hiHold);
    long hold = holdDist(threadRng());

    return HumanTapResult{downX, downY, upX, upY, hold};
}

std::vector<int> generateBezierSwipe(
        int x1,
        int y1,
        int x2,
        int y2,
        int steps,
        double curvature,
        int jitterPx) {
    int n = std::clamp(steps, 6, 60);
    double safeCurvature = std::clamp(curvature, 0.0, 0.6);
    int safeJitter = std::clamp(jitterPx, 0, 20);

    double sx = static_cast<double>(std::max(0, x1));
    double sy = static_cast<double>(std::max(0, y1));
    double ex = static_cast<double>(std::max(0, x2));
    double ey = static_cast<double>(std::max(0, y2));

    double dx = ex - sx;
    double dy = ey - sy;
    double len = std::hypot(dx, dy);

    // 垂直单位向量（法线方向）
    double nx = (len > 1e-3) ? (-dy / len) : 0.0;
    double ny = (len > 1e-3) ? (dx / len) : 0.0;

    auto &rng = threadRng();
    double sign = (std::uniform_int_distribution<int>(0, 1)(rng) == 0) ? 1.0 : -1.0;
    std::uniform_real_distribution<double> curveDist(0.45, 1.0);
    std::uniform_real_distribution<double> t1Dist(0.22, 0.40);
    std::uniform_real_distribution<double> t2Dist(0.60, 0.80);

    double offset1 = sign * len * safeCurvature * curveDist(rng);
    double offset2 = sign * len * safeCurvature * curveDist(rng) * 0.85;

    double t1 = t1Dist(rng);
    double t2 = t2Dist(rng);
    double c1x = sx + dx * t1 + nx * offset1;
    double c1y = sy + dy * t1 + ny * offset1;
    double c2x = sx + dx * t2 + nx * offset2;
    double c2y = sy + dy * t2 + ny * offset2;

    std::vector<int> pts;
    pts.reserve(static_cast<size_t>(n) * 2);

    std::uniform_real_distribution<double> jitterDist(-static_cast<double>(safeJitter),
                                                      static_cast<double>(safeJitter));

    for (int i = 0; i < n; ++i) {
        double u = static_cast<double>(i) / static_cast<double>(n - 1);
        // Smoothstep S 型加减速：首尾慢、中段快，贴近真实手指滑动速度曲线
        double t = u * u * (3.0 - 2.0 * u);
        double inv = 1.0 - t;
        double b0 = inv * inv * inv;
        double b1 = 3.0 * inv * inv * t;
        double b2 = 3.0 * inv * t * t;
        double b3 = t * t * t;

        double px = b0 * sx + b1 * c1x + b2 * c2x + b3 * ex;
        double py = b0 * sy + b1 * c1y + b2 * c2y + b3 * ey;

        // 仅在中间点叠加手部微抖，首尾两点精确对齐起终点
        if (safeJitter > 0 && i > 0 && i < n - 1) {
            double envelope = std::sin(u * 3.14159265358979323846);
            px += jitterDist(rng) * envelope;
            py += jitterDist(rng) * envelope;
        }

        pts.push_back(clampNonNeg(px));
        pts.push_back(clampNonNeg(py));
    }

    return pts;
}

long jitterSwipeDuration(long baseDurationMs, double jitterRatio) {
    long safeBase = std::max(80L, baseDurationMs);
    double ratio = std::clamp(jitterRatio, 0.0, 0.5);
    if (ratio <= 0.0) return safeBase;
    std::uniform_real_distribution<double> dist(1.0 - ratio, 1.0 + ratio);
    return std::max(80L, static_cast<long>(std::lround(static_cast<double>(safeBase) * dist(threadRng()))));
}

}  // namespace moonclicker
