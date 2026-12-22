#include "sift.h"
namespace s3d {
namespace {
struct Img { int w = 0, h = 0; std::vector<float> d; const float* row(int y) const { return &d[(size_t)y * w]; } float* row(int y) { return &d[(size_t)y * w]; } };

Img blur(const Img& a, double sigma) {
    int r = std::max(1, (int)std::ceil(sigma * 3.5));
    std::vector<float> k(2 * r + 1);
    double s = 0;
    for (int i = -r; i <= r; i++) s += k[i + r] = (float)std::exp(-i * i / (2 * sigma * sigma));
    for (auto& v : k) v = (float)(v / s);
    Img t{a.w, a.h, std::vector<float>(a.d.size())}, o = t;
    std::vector<float> line(a.w + 2 * r);
    for (int y = 0; y < a.h; y++) {
        const float* p = a.row(y);
        for (int i = 0; i < r; i++) { line[i] = p[0]; line[a.w + r + i] = p[a.w - 1]; }
        std::copy(p, p + a.w, line.begin() + r);
        float* q = t.row(y);
        std::fill(q, q + a.w, 0.f);
        for (int j = 0; j <= 2 * r; j++) { const float c = k[j], *l = &line[j]; for (int x = 0; x < a.w; x++) q[x] += c * l[x]; }
    }
    for (int y = 0; y < a.h; y++) {
        float* q = o.row(y);
        std::fill(q, q + a.w, 0.f);
        for (int j = -r; j <= r; j++) { const float c = k[j + r], *l = t.row(std::clamp(y + j, 0, a.h - 1)); for (int x = 0; x < a.w; x++) q[x] += c * l[x]; }
    }
    return o;
}

struct Key { float x, y, scale, strength; int octave, layer; };  // x, y, scale inside the octave

const int S = 3;
const float SIGMA = 1.6f, CONTRAST = 1.2f, EDGE = 10.f;

bool refine(const std::vector<Img>& dog, int o, int layer, int x, int y, Key& key) {
    float dx = 0, dy = 0, ds = 0, value = 0;
    for (int i = 0;; i++) {
        const Img &a = dog[layer - 1], &b = dog[layer], &c = dog[layer + 1];
        const float *p = b.row(y), *u = b.row(y - 1), *d = b.row(y + 1);
        float gx = (p[x + 1] - p[x - 1]) / 2, gy = (d[x] - u[x]) / 2, gs = (c.row(y)[x] - a.row(y)[x]) / 2;
        float hxx = p[x + 1] + p[x - 1] - 2 * p[x], hyy = d[x] + u[x] - 2 * p[x], hss = c.row(y)[x] + a.row(y)[x] - 2 * p[x];
        float hxy = (d[x + 1] - d[x - 1] - u[x + 1] + u[x - 1]) / 4;
        float hxs = (c.row(y)[x + 1] - c.row(y)[x - 1] - a.row(y)[x + 1] + a.row(y)[x - 1]) / 4;
        float hys = (c.row(y + 1)[x] - c.row(y - 1)[x] - a.row(y + 1)[x] + a.row(y - 1)[x]) / 4;
        double H[9] = {hxx, hxy, hxs, hxy, hyy, hys, hxs, hys, hss}, I[9];
        if (!invSym(H, I)) return false;
        dx = -(float)(I[0] * gx + I[1] * gy + I[2] * gs); dy = -(float)(I[3] * gx + I[4] * gy + I[5] * gs); ds = -(float)(I[6] * gx + I[7] * gy + I[8] * gs);
        if (std::abs(dx) < 0.5f && std::abs(dy) < 0.5f && std::abs(ds) < 0.5f) {
            value = p[x] + (gx * dx + gy * dy + gs * ds) / 2;
            float tr = hxx + hyy, det = hxx * hyy - hxy * hxy;
            if (det <= 0 || tr * tr * EDGE >= (EDGE + 1) * (EDGE + 1) * det) return false;
            break;
        }
        if (i == 4 || std::abs(dx) > 1e4f || std::abs(dy) > 1e4f || std::abs(ds) > 1e4f) return false;
        x += (int)std::lround(dx); y += (int)std::lround(dy); layer += (int)std::lround(ds);
        if (layer < 1 || layer > S || x < 5 || y < 5 || x >= b.w - 5 || y >= b.h - 5) return false;
    }
    if (std::abs(value) < CONTRAST) return false;
    key = {x + dx, y + dy, SIGMA * std::pow(2.f, (layer + ds) / S), std::abs(value), o, layer};
    return true;
}

float direction(const Img& g, const Key& k) {
    int r = (int)std::lround(4.5f * k.scale), cx = (int)std::lround(k.x), cy = (int)std::lround(k.y);
    float e = -1 / (2 * 2.25f * k.scale * k.scale), h[36] = {}, t[36];
    for (int y = std::max(1, cy - r); y <= std::min(g.h - 2, cy + r); y++) {
        const float *p = g.row(y), *u = g.row(y - 1), *d = g.row(y + 1);
        for (int x = std::max(1, cx - r); x <= std::min(g.w - 2, cx + r); x++) {
            float gx = p[x + 1] - p[x - 1], gy = d[x] - u[x];
            int b = (int)std::lround(std::atan2(gy, gx) * 36 / (2 * M_PI));
            h[((b % 36) + 36) % 36] += std::exp(((x - cx) * (x - cx) + (y - cy) * (y - cy)) * e) * std::sqrt(gx * gx + gy * gy);
        }
    }
    for (int i = 0; i < 36; i++) t[i] = (h[(i + 34) % 36] + h[(i + 2) % 36]) / 16 + (h[(i + 35) % 36] + h[(i + 1) % 36]) / 4 + h[i] * 6 / 16;
    int b = (int)(std::max_element(t, t + 36) - t);
    float l = t[(b + 35) % 36], r2 = t[(b + 1) % 36], q = l - 2 * t[b] + r2;
    return (b + (q != 0 ? 0.5f * (l - r2) / q : 0)) * (float)(2 * M_PI / 36);
}

void describe(const Img& g, const Key& k, float ang, uint8_t* out) {
    const int D = 4, N = 8;
    float hw = 3 * k.scale, c = std::cos(ang) / hw, s = std::sin(ang) / hw, h[(D + 2) * (D + 2) * (N + 1)] = {};
    int r = std::min((int)std::lround(hw * 1.4142f * (D + 1) * 0.5f), (int)std::hypot(g.w, g.h)), cx = (int)std::lround(k.x), cy = (int)std::lround(k.y);
    float fx = k.x - cx, fy = k.y - cy;
    for (int i = -r; i <= r; i++) for (int j = -r; j <= r; j++) {
        float X = j - fx, Y = i - fy, cr = X * c + Y * s, rr = -X * s + Y * c, rb = rr + D / 2.f - 0.5f, cb = cr + D / 2.f - 0.5f;
        int x = cx + j, y = cy + i;
        if (rb <= -1 || rb >= D || cb <= -1 || cb >= D || x < 1 || y < 1 || x >= g.w - 1 || y >= g.h - 1) continue;
        float gx = g.row(y)[x + 1] - g.row(y)[x - 1], gy = g.row(y + 1)[x] - g.row(y - 1)[x];
        float m = std::sqrt(gx * gx + gy * gy) * std::exp(-(cr * cr + rr * rr) / (D * D * 0.5f));
        float o = (std::atan2(gy, gx) - ang) * (float)(N / (2 * M_PI));
        o -= N * std::floor(o / N);
        int r0 = (int)std::floor(rb), c0 = (int)std::floor(cb), o0 = std::min((int)o, N - 1);
        float a = rb - r0, b = cb - c0, d = o - o0;
        for (int q = 0; q < 8; q++) {
            float w = m * (q & 4 ? a : 1 - a) * (q & 2 ? b : 1 - b) * (q & 1 ? d : 1 - d);
            h[((r0 + 1 + (q >> 2)) * (D + 2) + c0 + 1 + ((q >> 1) & 1)) * (N + 1) + o0 + (q & 1)] += w;
        }
    }
    float v[128], n = 0;
    for (int i = 0; i < D; i++) for (int j = 0; j < D; j++) {
        float* b = &h[((i + 1) * (D + 2) + j + 1) * (N + 1)];
        b[0] += b[N];
        for (int o = 0; o < N; o++) v[(i * D + j) * N + o] = b[o];
    }
    for (float f : v) n += f * f;
    float lim = 0.2f * std::sqrt(n), sum = 1e-9f;
    for (float& f : v) sum += f = std::min(f, lim);
    // Square roots compare better than plain values (RootSIFT)
    for (int i = 0; i < 128; i++) out[i] = (uint8_t)std::min(255.f, std::sqrt(v[i] / sum) * 512);
}
}  // namespace

Features findFeatures(const std::vector<float>& grey, int w, int h, int keep) {
    Img base = blur({w, h, grey}, std::sqrt(SIGMA * SIGMA - 0.25f));
    std::vector<std::vector<Img>> pyramid;
    std::vector<Key> keys;
    for (int o = 0; std::min(base.w, base.h) >= 32 && o < 8; o++) {
        std::vector<Img> g{base};
        for (int i = 1; i < S + 3; i++) {
            double prev = SIGMA * std::pow(2., (i - 1.) / S), now = prev * std::pow(2., 1. / S);
            g.push_back(blur(g.back(), std::sqrt(now * now - prev * prev)));
        }
        std::vector<Img> dog(S + 2);
        for (int i = 0; i < S + 2; i++) {
            dog[i] = {base.w, base.h, std::vector<float>(base.d.size())};
            for (size_t j = 0; j < base.d.size(); j++) dog[i].d[j] = g[i + 1].d[j] - g[i].d[j];
        }
        for (int l = 1; l <= S; l++) for (int y = 5; y < base.h - 5; y++) {
            const float* p = dog[l].row(y);
            for (int x = 5; x < base.w - 5; x++) {
                float v = p[x];
                if (std::abs(v) < CONTRAST * 0.6f) continue;
                if (v > 0 ? (v < p[x - 1] || v < p[x + 1]) : (v > p[x - 1] || v > p[x + 1])) continue;
                bool top = true;
                for (int a = -1; a <= 1 && top; a++) for (int b = -1; b <= 1 && top; b++) {
                    const float* q = dog[l + a].row(y + b) + x;
                    for (int c = -1; c <= 1; c++) if (v > 0 ? q[c] > v : q[c] < v) { top = false; break; }
                }
                Key k;
                if (top && refine(dog, o, l, x, y, k)) keys.push_back(k);
            }
        }
        Img half{base.w / 2, base.h / 2, std::vector<float>((size_t)(base.w / 2) * (base.h / 2))};
        for (int y = 0; y < half.h; y++) for (int x = 0; x < half.w; x++) half.row(y)[x] = g[S].row(2 * y)[2 * x];
        pyramid.push_back(std::move(g));
        base = std::move(half);
    }
    // Take the strongest points of every part of the picture. Otherwise a busy table wins over a plain object.
    const int GX = 16, GY = 12;
    std::sort(keys.begin(), keys.end(), [](const Key& a, const Key& b) { return a.strength > b.strength; });
    std::vector<int> used(GX * GY);
    std::vector<Key> chosen, rest;
    for (auto& k : keys) {
        float f = (float)(1 << k.octave);
        int c = std::min(GY - 1, (int)(k.y * f * GY / h)) * GX + std::min(GX - 1, (int)(k.x * f * GX / w));
        (used[c]++ < keep / (GX * GY) ? chosen : rest).push_back(k);
    }
    for (auto& k : rest) { if ((int)chosen.size() >= keep) break; chosen.push_back(k); }
    Features out;
    out.desc.resize(chosen.size() * 128);
    for (size_t i = 0; i < chosen.size(); i++) {
        const Key& k = chosen[i];
        const Img& g = pyramid[k.octave][k.layer];
        describe(g, k, direction(g, k), &out.desc[i * 128]);
        out.x.push_back(k.x * (1 << k.octave));
        out.y.push_back(k.y * (1 << k.octave));
    }
    return out;
}

std::vector<std::pair<int, int>> matchFeatures(const Features& a, const Features& b) {
    int n = a.size(), m = b.size();
    std::vector<int> bestB(m, -1), scoreB(m, -1), bestA(n, -1);
    for (int i = 0; i < n; i++) {
        const uint8_t* p = &a.desc[(size_t)i * 128];
        int s1 = -1, s2 = -1, at = -1;
        for (int j = 0; j < m; j++) {
            const uint8_t* q = &b.desc[(size_t)j * 128];
            int s = 0;
            for (int k = 0; k < 128; k++) s += (int)p[k] * q[k];
            if (s > s1) { s2 = s1; s1 = s; at = j; } else if (s > s2) s2 = s;
            if (s > scoreB[j]) { scoreB[j] = s; bestB[j] = i; }
        }
        // Squared distances between vectors of length 512
        double d1 = 2 * (262144. - s1), d2 = 2 * (262144. - s2);
        if (at >= 0 && d1 < 0.64 * d2 && d1 < 0.5 * 262144) bestA[i] = at;
    }
    std::vector<std::pair<int, int>> out;
    for (int i = 0; i < n; i++) if (bestA[i] >= 0 && bestB[bestA[i]] == i) out.push_back({i, bestA[i]});
    return out;
}
}  // namespace s3d
