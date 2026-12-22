#include "ColorUtils.h"

#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdio>
#include <cstdlib>

namespace moonclicker {
namespace color_utils {

namespace {

std::string trim(const std::string &s) {
    size_t start = 0;
    while (start < s.size() && std::isspace(static_cast<unsigned char>(s[start]))) {
        start++;
    }
    size_t end = s.size();
    while (end > start && std::isspace(static_cast<unsigned char>(s[end - 1]))) {
        end--;
    }
    return s.substr(start, end - start);
}

bool parseIntStrict(const std::string &raw, int &out) {
    std::string s = trim(raw);
    if (s.empty()) return false;
    char *endPtr = nullptr;
    long val = std::strtol(s.c_str(), &endPtr, 10);
    if (endPtr == s.c_str() || *endPtr != '\0') return false;
    if (val < -100000 || val > 100000) return false;
    out = static_cast<int>(val);
    return true;
}

}  // namespace

bool parseHexRgb(const std::string &raw, uint8_t &r, uint8_t &g, uint8_t &b) {
    std::string s = trim(raw);
    size_t start = 0;
    if (s.size() >= 1 && s[0] == '#') {
        start = 1;
    } else if (s.size() >= 2 && s[0] == '0' && (s[1] == 'x' || s[1] == 'X')) {
        start = 2;
    }
    if (s.size() - start != 6) return false;
    unsigned int val = 0;
    for (size_t i = start; i < s.size(); i++) {
        char c = s[i];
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

bool parseColorSpecString(const std::string &raw, ColorSpec &outSpec, std::string &errOut) {
    std::string text = trim(raw);
    if (text.empty()) {
        errOut = "empty color string";
        return false;
    }
    ColorSpec spec;
    auto dash = text.find('-');
    if (dash != std::string::npos) {
        std::string mainPart = text.substr(0, dash);
        std::string biasPart = text.substr(dash + 1);
        if (!parseHexRgb(mainPart, spec.r, spec.g, spec.b) ||
            !parseHexRgb(biasPart, spec.dr, spec.dg, spec.db)) {
            errOut = "invalid color string: '" + text +
                     "' (expected '#RRGGBB', '0xRRGGBB', or '#RRGGBB-#DRDGDB')";
            return false;
        }
        spec.hasBias = true;
        outSpec = spec;
        return true;
    }
    if (!parseHexRgb(text, spec.r, spec.g, spec.b)) {
        errOut = "invalid color string: '" + text + "' (expected '#RRGGBB' or '0xRRGGBB')";
        return false;
    }
    outSpec = spec;
    return true;
}

bool parseColorPointListString(const std::string &raw,
                               bool allowEmpty,
                               std::vector<ColorPoint> &outPoints,
                               std::string &errOut) {
    outPoints.clear();
    std::string text = trim(raw);
    if (text.empty()) {
        if (allowEmpty) return true;
        errOut = "color point string is empty";
        return false;
    }

    size_t pos = 0;
    int itemIndex = 0;
    while (pos <= text.size()) {
        size_t comma = text.find(',', pos);
        std::string token = (comma == std::string::npos)
                ? text.substr(pos)
                : text.substr(pos, comma - pos);
        token = trim(token);
        if (!token.empty()) {
            itemIndex++;
            std::vector<std::string> parts;
            size_t p = 0;
            while (p <= token.size()) {
                size_t bar = token.find('|', p);
                if (bar == std::string::npos) {
                    parts.push_back(trim(token.substr(p)));
                    break;
                }
                parts.push_back(trim(token.substr(p, bar - p)));
                p = bar + 1;
            }
            if (parts.size() < 3 || parts.size() > 4) {
                errOut = "invalid color point #" + std::to_string(itemIndex) + ": '" + token +
                         "' (expected 'dx|dy|0xRRGGBB' or 'dx|dy|0xRRGGBB|tol')";
                return false;
            }
            ColorPoint pt;
            if (!parseIntStrict(parts[0], pt.x) || !parseIntStrict(parts[1], pt.y)) {
                errOut = "invalid coordinates in color point #" + std::to_string(itemIndex) +
                         ": '" + token + "'";
                return false;
            }
            std::string specErr;
            if (!parseColorSpecString(parts[2], pt.color, specErr)) {
                errOut = "color point #" + std::to_string(itemIndex) + ": " + specErr;
                return false;
            }
            if (parts.size() == 4 && !parts[3].empty()) {
                int tol = -1;
                if (!parseIntStrict(parts[3], tol) || tol < 0 || tol > 255) {
                    errOut = "invalid tolerance in color point #" + std::to_string(itemIndex) +
                             ": '" + parts[3] + "' (expected 0..255)";
                    return false;
                }
                pt.tolerance = tol;
            }
            outPoints.push_back(pt);
        }
        if (comma == std::string::npos) break;
        pos = comma + 1;
    }

    if (!allowEmpty && outPoints.empty()) {
        errOut = "color point string needs at least one point";
        return false;
    }
    return true;
}

std::string formatHex(uint8_t r, uint8_t g, uint8_t b) {
    char buf[8];
    std::snprintf(buf, sizeof(buf), "#%06X", packRgb(r, g, b));
    return std::string(buf);
}

int maxChannelDiff(uint8_t r1, uint8_t g1, uint8_t b1,
                   uint8_t r2, uint8_t g2, uint8_t b2) {
    int dr = std::abs(static_cast<int>(r1) - static_cast<int>(r2));
    int dg = std::abs(static_cast<int>(g1) - static_cast<int>(g2));
    int db = std::abs(static_cast<int>(b1) - static_cast<int>(b2));
    return std::max(dr, std::max(dg, db));
}

double euclideanDiff(uint8_t r1, uint8_t g1, uint8_t b1,
                     uint8_t r2, uint8_t g2, uint8_t b2) {
    double dr = static_cast<double>(r1) - static_cast<double>(r2);
    double dg = static_cast<double>(g1) - static_cast<double>(g2);
    double db = static_cast<double>(b1) - static_cast<double>(b2);
    return std::sqrt(dr * dr + dg * dg + db * db);
}

double similarityFromRgb(uint8_t r1, uint8_t g1, uint8_t b1,
                         uint8_t r2, uint8_t g2, uint8_t b2) {
    int maxDiff = maxChannelDiff(r1, g1, b1, r2, g2, b2);
    return std::max(0.0, 1.0 - static_cast<double>(maxDiff) / 255.0);
}

bool isSimilarColor(uint8_t r, uint8_t g, uint8_t b,
                    const ColorSpec &target, int tolerance) {
    int dr = target.hasBias ? static_cast<int>(target.dr) : tolerance;
    int dg = target.hasBias ? static_cast<int>(target.dg) : tolerance;
    int db = target.hasBias ? static_cast<int>(target.db) : tolerance;
    return std::abs(static_cast<int>(r) - static_cast<int>(target.r)) <= dr &&
           std::abs(static_cast<int>(g) - static_cast<int>(target.g)) <= dg &&
           std::abs(static_cast<int>(b) - static_cast<int>(target.b)) <= db;
}

void rgbToHsv(uint8_t r, uint8_t g, uint8_t b, double &h, double &s, double &v) {
    double rf = static_cast<double>(r) / 255.0;
    double gf = static_cast<double>(g) / 255.0;
    double bf = static_cast<double>(b) / 255.0;
    double maxC = std::max(rf, std::max(gf, bf));
    double minC = std::min(rf, std::min(gf, bf));
    double delta = maxC - minC;

    v = maxC;
    s = (maxC > 1e-9) ? (delta / maxC) : 0.0;
    if (delta <= 1e-9) {
        h = 0.0;
    } else if (maxC == rf) {
        h = 60.0 * std::fmod(((gf - bf) / delta), 6.0);
    } else if (maxC == gf) {
        h = 60.0 * (((bf - rf) / delta) + 2.0);
    } else {
        h = 60.0 * (((rf - gf) / delta) + 4.0);
    }
    if (h < 0.0) h += 360.0;
}

}  // namespace color_utils
}  // namespace moonclicker
