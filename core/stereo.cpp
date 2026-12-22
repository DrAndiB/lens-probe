#include "stereo.h"
namespace s3d {
namespace {
struct Plane8 { int w, h; std::vector<uint8_t> d; };

void straighten(const View& v, const M3& R, double f, double cx, double cy, int size, std::vector<uint8_t>& rgb, std::vector<float>& grey) {
    const Crop& c = *v.crop;
    M3 back = v.pose.R * transpose(R);
    rgb.assign((size_t)size * size * 3, 0);
    grey.assign((size_t)size * size, 0);
    // The lens bends smoothly: work it out on a coarse grid and fill in between
    const int G = 8, n = size / G + 2;
    std::vector<float> gx(n * n), gy(n * n);
    for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
        V3 p = back * V3{(i * G - cx) / f, (j * G - cy) / f, 1};
        double u, w; v.lens.toPixel(p.x / p.z, p.y / p.z, u, w);
        gx[j * n + i] = (float)((u - c.x0 + 0.5) * c.scale - 0.5);
        gy[j * n + i] = (float)((w - c.y0 + 0.5) * c.scale - 0.5);
    }
    auto cubic = [](float t, float* k) { k[0] = ((-0.5f * t + 1) * t - 0.5f) * t; k[1] = (1.5f * t - 2.5f) * t * t + 1; k[2] = ((-1.5f * t + 2) * t + 0.5f) * t; k[3] = (0.5f * t - 0.5f) * t * t; };
    for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
        int i = x / G, j = y / G; float a = (x - i * G) / (float)G, b = (y - j * G) / (float)G;
        auto mix = [&](const std::vector<float>& g) { const float *p = &g[j * n + i], *q = p + n; return (1 - b) * ((1 - a) * p[0] + a * p[1]) + b * ((1 - a) * q[0] + a * q[1]); };
        float u = mix(gx), w = mix(gy);
        int ix = (int)std::floor(u), iy = (int)std::floor(w);
        if (ix < 1 || iy < 1 || ix >= c.w - 2 || iy >= c.h - 2) continue;
        float kx[4], ky[4]; cubic(u - ix, kx); cubic(w - iy, ky);
        float s[3] = {};
        for (int q = 0; q < 4; q++) { const uint8_t* p = &c.rgb[((size_t)(iy - 1 + q) * c.w + ix - 1) * 3]; for (int r = 0; r < 4; r++) { float k = kx[r] * ky[q]; for (int e = 0; e < 3; e++) s[e] += k * p[r * 3 + e]; } }
        size_t o = (size_t)y * size + x;
        for (int e = 0; e < 3; e++) rgb[o * 3 + e] = (uint8_t)std::clamp(s[e] + 0.5f, 0.f, 255.f);
        grey[o] = 0.299f * s[0] + 0.587f * s[1] + 0.114f * s[2];
    }
}

void soften(std::vector<float>& g, int w, int h) {  // small blur against noise
    const float k[3] = {0.6f, 0.2f, 0.2f};
    std::vector<float> t(g.size());
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) t[(size_t)y * w + x] = k[0] * g[(size_t)y * w + x] + k[1] * g[(size_t)y * w + std::max(0, x - 1)] + k[2] * g[(size_t)y * w + std::min(w - 1, x + 1)];
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) g[(size_t)y * w + x] = k[0] * t[(size_t)y * w + x] + k[1] * t[(size_t)std::max(0, y - 1) * w + x] + k[2] * t[(size_t)std::min(h - 1, y + 1) * w + x];
}

/// For every pixel, which of its neighbours are brighter. Doesn't care about light or contrast.
std::vector<uint64_t> census(const std::vector<float>& g, int w, int h) {
    std::vector<uint64_t> o(g.size());
    for (int y = 3; y < h - 3; y++) for (int x = 4; x < w - 4; x++) {
        const float* p = &g[(size_t)y * w + x]; float c = *p; uint64_t b = 0;
        for (int j = -3; j <= 3; j++) for (int i = -4; i <= 4; i++) if (i || j) b = b << 1 | (p[j * w + i] > c);
        o[(size_t)y * w + x] = b;
    }
    return o;
}

/**
 * Finds for every pixel of `a` how far it has moved in `b`, by weighing likeness against smoothness
 * along eight directions (semi-global matching, Hirschmueller 2008). NAN where unsure. Tries D steps
 * from `lo`, or from a different start for every pixel, which needs far less memory.
 */
std::vector<float> match(const std::vector<float>& ga, const std::vector<float>& gb, int w, int h, int lo, int D, const std::vector<int>* starts = nullptr) {
    const int P1 = 7, P2 = 90;
    auto ca = census(ga, w, h), cb = census(gb, w, h);
    const size_t row = (size_t)w * D;
    auto from = [&](int x, int y) { return starts ? (*starts)[(size_t)y * w + x] : lo; };
    std::vector<uint8_t> C(row * h);
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
        uint8_t* c = &C[y * row + (size_t)x * D];
        const uint64_t v = ca[(size_t)y * w + x];
        const uint64_t* q = &cb[(size_t)y * w];
        const int first = x - from(x, y);
        for (int d = 0; d < D; d++) { int t = first - d; c[d] = t >= 4 && t < w - 4 && v ? (uint8_t)__builtin_popcountll(v ^ q[t]) : 40; }
    }
    std::vector<uint16_t> S(row * h, 0);
    const int E = 3 * D;  // room on both sides, because neighbours can start at different steps
    std::vector<uint16_t> blank(E, 10000);
    std::fill(blank.begin() + D, blank.begin() + 2 * D, 0);
    for (int pass = 0; pass < 2; pass++) {
        // Along the row, and from the three neighbours in the row before
        std::vector<uint16_t> prev[3], cur[3], line(E * 2);
        std::vector<uint16_t> pm[3], cm[3];
        for (int k = 0; k < 3; k++) {
            prev[k].resize((size_t)(w + 2) * E);
            for (int x = 0; x < w + 2; x++) std::copy(blank.begin(), blank.end(), prev[k].begin() + (size_t)x * E);
            cur[k] = prev[k];
            pm[k].assign(w + 2, 0); cm[k] = pm[k];
        }
        for (int yy = 0; yy < h; yy++) {
            const int y = pass ? h - 1 - yy : yy, before = pass ? y + 1 : y - 1;
            uint16_t lm = 0;
            std::copy(blank.begin(), blank.end(), line.begin()); std::copy(blank.begin(), blank.end(), line.begin() + E);
            int side = 0;
            for (int xx = 0; xx < w; xx++) {
                const int x = pass ? w - 1 - xx : xx, mine = from(x, y);
                const uint8_t* c = &C[y * row + (size_t)x * D];
                uint16_t* s = &S[y * row + (size_t)x * D];
                auto step = [&](const uint16_t* L, uint16_t m, uint16_t* o, int shift) {
                    uint16_t best = 65535;
                    const uint16_t far = m + P2;
                    o += D;
                    if (shift <= -D || shift >= D) {  // nothing in common
                        for (int d = 0; d < D; d++) { uint16_t a = (uint16_t)(P2 + c[d]); o[d] = a; s[d] += a; best = best < a ? best : a; }
                        return best;
                    }
                    L += D + shift;
                    for (int d = 0; d < D; d++) {
                        uint16_t a = L[d], b = L[d - 1] + P1, e = L[d + 1] + P1;
                        a = a < b ? a : b; a = a < e ? a : e; a = a < far ? a : far;
                        a = (uint16_t)(a - m + c[d]);
                        o[d] = a; s[d] += a;
                        best = best < a ? best : a;
                    }
                    return best;
                };
                const int bx = pass ? x + 1 : x - 1;
                lm = step(&line[side * E], lm, &line[(1 - side) * E], bx >= 0 && bx < w ? mine - from(bx, y) : 0);
                side = 1 - side;
                for (int k = 0; k < 3; k++) {
                    const int px = x + k - 1;
                    const int shift = px >= 0 && px < w && before >= 0 && before < h ? mine - from(px, before) : 0;
                    cm[k][x + 1] = step(&prev[k][(size_t)(px + 1) * E], pm[k][px + 1], &cur[k][(size_t)(x + 1) * E], shift);
                }
            }
            for (int k = 0; k < 3; k++) { std::swap(prev[k], cur[k]); std::swap(pm[k], cm[k]); }
        }
    }
    std::vector<float> out((size_t)w * h, NAN);
    std::vector<int> back(w), backCost(w), best(w);
    for (int y = 0; y < h; y++) {
        std::fill(backCost.begin(), backCost.end(), 1 << 30);
        std::fill(back.begin(), back.end(), -100000);
        for (int x = 0; x < w; x++) {
            const uint16_t* s = &S[y * row + (size_t)x * D];
            int m = 0;
            for (int d = 1; d < D; d++) if (s[d] < s[m]) m = d;
            best[x] = m;
            const int f = from(x, y);
            for (int d = 0; d < D; d++) { int t = x - f - d; if (t >= 0 && t < w && s[d] < backCost[t]) { backCost[t] = s[d]; back[t] = f + d; } }
        }
        for (int x = 4; x < w - 4; x++) {
            int m = best[x], f = from(x, y), t = x - f - m;
            if (m < 1 || m >= D - 1 || t < 4 || t >= w - 4 || std::abs(back[t] - f - m) > 1 || !ca[(size_t)y * w + x]) continue;
            const uint16_t* s = &S[y * row + (size_t)x * D];
            int second = 65535;
            for (int d = 0; d < D; d++) if (std::abs(d - m) > 2) second = std::min(second, (int)s[d]);
            if (second < s[m] * 1.03f) continue;
            float l = s[m - 1], r = s[m + 1], q = l + r - 2.f * s[m];
            out[(size_t)y * w + x] = f + m + (q > 0 ? 0.5f * (l - r) / q : 0);
        }
    }
    return out;
}

/// Fills gaps with the average of what surrounds them, from coarser and coarser copies.
void fillGaps(std::vector<float>& d, int w, int h, float otherwise) {
    if (w <= 1 && h <= 1) { if (std::isnan(d[0])) d[0] = otherwise; return; }
    int W = (w + 1) / 2, H = (h + 1) / 2;
    std::vector<float> c((size_t)W * H);
    for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
        float s = 0; int n = 0;
        for (int j = 2 * y; j < std::min(h, 2 * y + 2); j++) for (int i = 2 * x; i < std::min(w, 2 * x + 2); i++) if (float v = d[(size_t)j * w + i]; !std::isnan(v)) { s += v; n++; }
        c[(size_t)y * W + x] = n ? s / n : NAN;
    }
    fillGaps(c, W, H, otherwise);
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) if (float& v = d[(size_t)y * w + x]; std::isnan(v)) v = c[(size_t)(y / 2) * W + x / 2];
}

/// Slides a small window by fractions of a pixel until both pictures agree best. The step above only
/// counts brighter and darker neighbours, which is robust but coarse.
void sharpen(std::vector<float>& d, const std::vector<float>& a, const std::vector<float>& b, int w, int h) {
    std::vector<float> o = d;
    const int R = 4;
    std::vector<float> grad(b.size(), 0.f);
    for (int y = 0; y < h; y++) for (int x = 1; x < w - 1; x++) grad[(size_t)y * w + x] = (b[(size_t)y * w + x + 1] - b[(size_t)y * w + x - 1]) / 2;
    for (int y = R; y < h - R; y++) for (int x = R + 1; x < w - R - 1; x++) {
        float v = d[(size_t)y * w + x];
        if (std::isnan(v)) continue;
        // Follow the slope of the surface inside the window
        auto slope = [&](int s) { float p = d[(size_t)y * w + x + 3 * s] , q = d[(size_t)y * w + x - 3 * s]; return std::isnan(p) || std::isnan(q) || std::abs(p - q) > 4 ? 0.f : (p - q) / 6; };
        float sx = slope(1), sy = slope(w), start = v;
        bool ok = false;
        for (int it = 0; it < 4; it++) {
            float ma = 0, mb = 0, IA[(2 * R + 1) * (2 * R + 1)], IB[(2 * R + 1) * (2 * R + 1)], G[(2 * R + 1) * (2 * R + 1)];
            int n = 0; bool in = true;
            for (int j = -R; j <= R && in; j++) for (int i = -R; i <= R; i++) {
                float u = x + i - (v + sx * i + sy * j);
                if (u < 1 || u >= w - 3) { in = false; break; }
                const int k = (int)u; const float f = u - k; const float *p = &b[(size_t)(y + j) * w + k], *g = &grad[(size_t)(y + j) * w + k];
                IA[n] = a[(size_t)(y + j) * w + x + i]; IB[n] = p[0] * (1 - f) + p[1] * f; G[n] = g[0] * (1 - f) + g[1] * f;
                ma += IA[n]; mb += IB[n]; n++;
            }
            if (!in) break;
            ma /= n; mb /= n;
            float saa = 0, sbb = 0;
            for (int i = 0; i < n; i++) { saa += (IA[i] - ma) * (IA[i] - ma); sbb += (IB[i] - mb) * (IB[i] - mb); }
            float gain = std::sqrt((sbb + 1) / (saa + 1)), gg = 0, gr = 0;
            for (int i = 0; i < n; i++) { float r = IB[i] - mb - gain * (IA[i] - ma); gg += G[i] * G[i]; gr += G[i] * r; }
            if (gg < 20) break;
            float step = gr / gg;  // moving v up samples further left
            v += std::clamp(step, -0.5f, 0.5f);
            ok = true;
            if (std::abs(step) < 0.01f || std::abs(v - start) > 1) break;
        }
        if (ok && std::abs(v - start) <= 1) o[(size_t)y * w + x] = v;
    }
    d.swap(o);
}

/// Removes small islands, which are almost always wrong.
void islands(std::vector<float>& d, int w, int h, int smallest) {
    std::vector<int> seen(d.size(), 0), queue;
    for (size_t s = 0; s < d.size(); s++) {
        if (seen[s] || std::isnan(d[s])) continue;
        queue.assign(1, (int)s); seen[s] = 1;
        for (size_t q = 0; q < queue.size(); q++) {
            int i = queue[q], x = i % w, y = i / w, n[4] = {x > 0 ? i - 1 : -1, x < w - 1 ? i + 1 : -1, y > 0 ? i - w : -1, y < h - 1 ? i + w : -1};
            for (int k : n) if (k >= 0 && !seen[k] && !std::isnan(d[k]) && std::abs(d[k] - d[i]) < 1.5f) { seen[k] = 1; queue.push_back(k); }
        }
        if ((int)queue.size() < smallest) for (int i : queue) d[i] = NAN;
    }
}
}  // namespace

Depth stereo(const View& a, const View& b, V3 centre, double radius, int size) {
    Depth o; o.size = size; o.C = a.pose.C;
    V3 base = b.pose.C - a.pose.C;
    double B = norm(base);
    V3 x = base * (1 / B), look = centre - (a.pose.C + b.pose.C) * 0.5, z = look - x * dot(look, x);
    double Z = norm(z);
    z = z * (1 / Z);
    o.R = rows(x, cross(z, x), z);
    o.f = size / 2.0 / (radius / Z) * 0.94;
    auto middle = [&](const View& v, double& cx, double& cy) { V3 p = o.R * (centre - v.pose.C); cx = size / 2.0 - o.f * p.x / p.z; cy = size / 2.0 - o.f * p.y / p.z; };
    double bx, by; middle(a, o.cx, o.cy); middle(b, bx, by);
    std::vector<float> ga, gb; std::vector<uint8_t> other;
    straighten(a, o.R, o.f, o.cx, o.cy, size, o.rgb, ga);
    straighten(b, o.R, o.f, bx, by, size, other, gb);
    soften(ga, size, size); soften(gb, size, size);
    // Nothing closer than a third of the way to the camera: that keeps the number of steps in bounds
    const double shift = o.cx - bx, far = o.f * B / (Z + radius) + shift, near = o.f * B / std::max(Z - radius, Z * 0.33) + shift;
    // At half size, try all distances. Noise is lower there and a window covers more, so this also
    // finds plain areas.
    const int half = size / 2;
    auto shrink = [&](const std::vector<float>& g) { std::vector<float> s((size_t)half * half); for (int y = 0; y < half; y++) for (int i = 0; i < half; i++) { const float* p = &g[(size_t)2 * y * size + 2 * i]; s[(size_t)y * half + i] = (p[0] + p[1] + p[size] + p[size + 1]) / 4; } return s; };
    const int l = (int)std::floor(far / 2) - 2;
    o.steps = std::min(400, ((int)std::ceil(near / 2) + 3 - l + 7) / 8 * 8);
    auto e = match(shrink(ga), shrink(gb), half, half, l, o.steps);
    islands(e, half, half, 100);
    // At full size, only try distances close to that result
    std::vector<int> starts((size_t)size * size);
    const int NEAR = 24;
    {
        auto guess = e;
        fillGaps(guess, half, half, (float)(shift / 2 + o.f * B / Z / 2));
        for (int y = 0; y < size; y++) for (int i = 0; i < size; i++) starts[(size_t)y * size + i] = (int)std::lround(2 * guess[(size_t)std::min(half - 1, y / 2) * half + std::min(half - 1, i / 2)]) - NEAR / 2;
    }
    auto d = match(ga, gb, size, size, 0, NEAR, &starts);
    islands(d, size, size, 100);
    starts = {};
    for (int y = 0; y < size; y++) for (int i = 0; i < size; i++) {
        float& v = d[(size_t)y * size + i];
        if (!std::isnan(v)) continue;
        float u = (i + 0.5f) / 2 - 0.5f, t = (y + 0.5f) / 2 - 0.5f;
        int p = (int)std::floor(u), q = (int)std::floor(t);
        if (p < 0 || q < 0 || p >= half - 1 || q >= half - 1) continue;
        const float* c = &e[(size_t)q * half + p]; float fu = u - p, ft = t - q;
        v = 2 * ((1 - ft) * ((1 - fu) * c[0] + fu * c[1]) + ft * ((1 - fu) * c[half] + fu * c[half + 1]));
    }
    sharpen(d, ga, gb, size, size);
    o.z.assign(d.size(), 0.f);
    for (size_t i = 0; i < d.size(); i++) if (d[i] - shift > 0.01) { double v = o.f * B / (d[i] - shift); if (v > Z - radius && v < Z + radius) o.z[i] = (float)v; }
    // Stereo smears over outlines. Drop everything right next to a jump.
    std::vector<float> clean = o.z;
    const float jump = (float)(radius * 0.06);
    size_t n = 0;
    for (int y = 0; y < size; y++) for (int i = 0; i < size; i++) {
        float v = o.z[(size_t)y * size + i];
        if (v == 0) continue;
        for (int q = std::max(0, y - 3); q <= std::min(size - 1, y + 3); q++) for (int p = std::max(0, i - 3); p <= std::min(size - 1, i + 3); p++) { float t = o.z[(size_t)q * size + p]; if (t != 0 && std::abs(t - v) > jump) { clean[(size_t)y * size + i] = 0; q = size; break; } }
        n += clean[(size_t)y * size + i] != 0;
    }
    o.z.swap(clean);
    o.filled = (double)n / d.size();
    return o;
}
}  // namespace s3d
