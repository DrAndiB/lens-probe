#include "surface.h"
#include <cstdio>
#include <unordered_map>
namespace s3d {
Volume::Volume(V3 centre, double radius, int across, const V3* normal, double offset)
    : n(across), h(2 * radius / across), r(radius), c(centre), table(normal != nullptr), td(offset),
      dist((size_t)n * n * n, 0), weight((size_t)n * n * n, 0), col((size_t)n * n * n * 3, 0) {
    o = centre - V3{radius, radius, radius} + V3{h / 2, h / 2, h / 2};
    if (normal) tn = *normal;
}

void Volume::add(const Depth& d, int workers) {
    const float cut = (float)(h * 5);
    const double floor = std::max(h * 1.5, r * 0.012) - h * 2;
    V3 sx = d.R * V3{h, 0, 0};
    parallel(n, workers, [&](int z, int) {
        for (int y = 0; y < n; y++) {
            V3 w = o + V3{0, y * h, z * h}, q = w - c;
            double left = r * r - q.y * q.y - q.z * q.z;
            if (left <= 0) continue;
            int x0 = std::max(0, (int)std::ceil((r - std::sqrt(left)) / h - 0.5)), x1 = std::min(n - 1, (int)std::floor((r + std::sqrt(left)) / h - 0.5));
            V3 p = d.R * (w - d.C);
            for (int x = x0; x <= x1; x++) {
                if (table && dot(w, tn) + x * h * tn.x + td < floor) continue;
                double pz = p.z + x * sx.z, iz = d.f / pz;
                int u = (int)std::lround((p.x + x * sx.x) * iz + d.cx), v = (int)std::lround((p.y + x * sx.y) * iz + d.cy);
                if (u < 0 || v < 0 || u >= d.size || v >= d.size) continue;
                size_t k = (size_t)v * d.size + u;
                float m = d.z[k];
                if (m == 0) continue;
                float s = (float)(m - pz);
                if (s < -cut) continue;
                s = std::min(s, cut);
                size_t i = at(x, y, z);
                float g = weight[i];
                dist[i] = (dist[i] * g + s) / (g + 1);
                if (s < cut) for (int e = 0; e < 3; e++) col[i * 3 + e] = (uint16_t)((col[i * 3 + e] * g + d.rgb[k * 3 + e] * 256.f) / (g + 1));
                if (weight[i] < 250) weight[i]++;
            }
        }
    });
}

Mesh Volume::extract(int agree) const {
    Mesh m;
    std::unordered_map<size_t, uint32_t> ids;
    std::vector<int> id((size_t)n * n * 2, -1);
    auto cell = [&](int x, int y, int z) -> int& { return id[((size_t)(z & 1) * n + y) * n + x]; };
    const float cut = (float)(h * 5);
    for (int z = 0; z < n - 1; z++) {
        std::fill(id.begin() + (size_t)(z & 1) * n * n, id.begin() + (size_t)((z & 1) + 1) * n * n, -1);
        for (int y = 0; y < n - 1; y++) for (int x = 0; x < n - 1; x++) {
            float v[8]; bool ok = true; int sign = 0;
            for (int k = 0; k < 8 && ok; k++) { size_t i = at(x + (k & 1), y + (k >> 1 & 1), z + (k >> 2)); ok = weight[i] >= agree && std::abs(dist[i]) < cut; v[k] = dist[i]; sign |= (v[k] < 0) << k; }
            if (!ok || sign == 0 || sign == 255) continue;
            // One point per cube, in the middle of where its edges cross the surface
            float p[3] = {}; int c = 0;
            for (int a = 0; a < 8; a++) for (int e = 0; e < 3; e++) { int b = a | 1 << e; if (b == a || ((v[a] < 0) == (v[b] < 0))) continue; float t = v[a] / (v[a] - v[b]); for (int q = 0; q < 3; q++) p[q] += (float)(a >> q & 1) + (q == e ? t : 0); c++; }
            for (float& q : p) q /= c;
            // That point sits slightly inside on bends. Move it onto the surface.
            for (int it = 0; it < 2; it++) {
                float X = p[0], Y = p[1], Z = p[2];
                float a00 = v[0] + X * (v[1] - v[0]), a10 = v[2] + X * (v[3] - v[2]), a01 = v[4] + X * (v[5] - v[4]), a11 = v[6] + X * (v[7] - v[6]);
                float f = (a00 * (1 - Y) + a10 * Y) * (1 - Z) + (a01 * (1 - Y) + a11 * Y) * Z;
                float gx = ((v[1] - v[0]) * (1 - Y) + (v[3] - v[2]) * Y) * (1 - Z) + ((v[5] - v[4]) * (1 - Y) + (v[7] - v[6]) * Y) * Z, gy = (a10 - a00) * (1 - Z) + (a11 - a01) * Z, gz = (a01 * (1 - Y) + a11 * Y) - (a00 * (1 - Y) + a10 * Y);
                float g = gx * gx + gy * gy + gz * gz;
                if (g < 1e-12f) break;
                p[0] = std::clamp(X - f * gx / g, 0.f, 1.f); p[1] = std::clamp(Y - f * gy / g, 0.f, 1.f); p[2] = std::clamp(Z - f * gz / g, 0.f, 1.f);
            }
            cell(x, y, z) = m.points();
            V3 w = o + V3{(x + p[0]) * h, (y + p[1]) * h, (z + p[2]) * h};
            for (int q = 0; q < 3; q++) m.pos.push_back((float)w[q]);
            float s[3] = {}, sw = 0;
            for (int k = 0; k < 8; k++) { size_t i = at(x + (k & 1), y + (k >> 1 & 1), z + (k >> 2)); float g = (k & 1 ? p[0] : 1 - p[0]) * (k & 2 ? p[1] : 1 - p[1]) * (k & 4 ? p[2] : 1 - p[2]); sw += g; for (int e = 0; e < 3; e++) s[e] += g * col[i * 3 + e]; }
            for (float e : s) m.rgb.push_back((uint8_t)std::clamp(e / sw / 256, 0.f, 255.f));
            // Join the points of the four cubes around every edge that crosses the surface
            auto quad = [&](int a, int b, int c2, int d, bool flip) {
                if (a < 0 || b < 0 || c2 < 0 || d < 0) return;
                uint32_t q[4] = {(uint32_t)a, (uint32_t)b, (uint32_t)c2, (uint32_t)d};
                if (flip) std::swap(q[1], q[3]);
                auto len = [&](int i, int j) { float s2 = 0; for (int e = 0; e < 3; e++) { float t = m.pos[q[i] * 3 + e] - m.pos[q[j] * 3 + e]; s2 += t * t; } return s2; };
                if (len(0, 2) <= len(1, 3)) m.tri.insert(m.tri.end(), {q[0], q[1], q[2], q[0], q[2], q[3]});
                else m.tri.insert(m.tri.end(), {q[0], q[1], q[3], q[1], q[2], q[3]});
            };
            bool in = v[0] < 0;
            if (y > 0 && z > 0 && in != (v[1] < 0)) quad(cell(x, y - 1, z - 1), cell(x, y, z - 1), cell(x, y, z), cell(x, y - 1, z), !in);
            if (x > 0 && z > 0 && in != (v[2] < 0)) quad(cell(x - 1, y, z - 1), cell(x - 1, y, z), cell(x, y, z), cell(x, y, z - 1), !in);
            if (x > 0 && y > 0 && in != (v[4] < 0)) quad(cell(x - 1, y - 1, z), cell(x, y - 1, z), cell(x, y, z), cell(x - 1, y, z), !in);
        }
    }
    return m;
}

static void compact(Mesh& m) {
    std::vector<int> id(m.points(), -1); Mesh o;
    for (uint32_t& t : m.tri) {
        if (id[t] < 0) { id[t] = o.points(); for (int e = 0; e < 3; e++) { o.pos.push_back(m.pos[t * 3 + e]); o.rgb.push_back(m.rgb[t * 3 + e]); } }
        t = id[t];
    }
    o.tri = std::move(m.tri); m = std::move(o);
}

void keepLargest(Mesh& m, double share) {
    std::vector<int> p(m.points()); for (size_t i = 0; i < p.size(); i++) p[i] = (int)i;
    auto find = [&](int i) { while (p[i] != i) i = p[i] = p[p[i]]; return i; };
    for (size_t t = 0; t < m.tri.size(); t += 3) for (int e = 1; e < 3; e++) p[find(m.tri[t])] = find(m.tri[t + e]);
    std::vector<int> c(p.size()); int most = 0;
    for (size_t t = 0; t < m.tri.size(); t += 3) most = std::max(most, ++c[find(m.tri[t])]);
    std::vector<uint32_t> keep;
    for (size_t t = 0; t < m.tri.size(); t += 3) if (c[find(m.tri[t])] >= most * share) keep.insert(keep.end(), &m.tri[t], &m.tri[t] + 3);
    m.tri.swap(keep);
    compact(m);
}

void smooth(Mesh& m, int rounds) {  // Taubin: smooths without shrinking
    int n = m.points();
    std::vector<float> s(n * 3); std::vector<int> c(n);
    for (int r = 0; r < rounds * 2; r++) {
        float f = r % 2 ? -0.53f : 0.5f;
        std::fill(s.begin(), s.end(), 0.f); std::fill(c.begin(), c.end(), 0);
        for (size_t t = 0; t < m.tri.size(); t += 3) for (int e = 0; e < 3; e++) { uint32_t a = m.tri[t + e], b = m.tri[t + (e + 1) % 3]; for (int q = 0; q < 3; q++) { s[a * 3 + q] += m.pos[b * 3 + q]; s[b * 3 + q] += m.pos[a * 3 + q]; } c[a]++; c[b]++; }
        for (int i = 0; i < n; i++) if (c[i]) for (int q = 0; q < 3; q++) m.pos[i * 3 + q] += f * (s[i * 3 + q] / c[i] - m.pos[i * 3 + q]);
    }
}

void normals(Mesh& m) {
    m.nrm.assign(m.pos.size(), 0.f);
    for (size_t t = 0; t < m.tri.size(); t += 3) {
        const float *a = &m.pos[m.tri[t] * 3], *b = &m.pos[m.tri[t + 1] * 3], *c = &m.pos[m.tri[t + 2] * 3];
        V3 n = cross(V3{(double)b[0] - a[0], (double)b[1] - a[1], (double)b[2] - a[2]}, V3{(double)c[0] - a[0], (double)c[1] - a[1], (double)c[2] - a[2]});
        for (int e = 0; e < 3; e++) for (int q = 0; q < 3; q++) m.nrm[m.tri[t + e] * 3 + q] += (float)n[q];
    }
    for (int i = 0; i < m.points(); i++) { float* p = &m.nrm[i * 3]; float l = std::sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]); if (l > 0) for (int q = 0; q < 3; q++) p[q] /= l; }
}

double openEdges(const Mesh& m, double height) {
    std::unordered_map<uint64_t, int> c; c.reserve(m.tri.size());
    auto key = [](uint32_t a, uint32_t b) { return (uint64_t)std::min(a, b) << 32 | std::max(a, b); };
    for (size_t t = 0; t < m.tri.size(); t += 3) for (int e = 0; e < 3; e++) c[key(m.tri[t + e], m.tri[t + (e + 1) % 3])]++;
    double s = 0;
    for (auto& [k, v] : c) if (v == 1) {
        const float *a = &m.pos[(k >> 32) * 3], *b = &m.pos[(k & 0xffffffff) * 3];
        if (std::min(a[2], b[2]) > height) s += std::sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]));
    }
    return s;
}

Mesh closeUp(const Mesh& in, double height) {
    Mesh m = in;
    auto key = [](uint32_t a, uint32_t b) { return (uint64_t)a << 32 | b; };
    std::unordered_map<uint64_t, int> c; c.reserve(m.tri.size());
    for (size_t t = 0; t < m.tri.size(); t += 3) for (int e = 0; e < 3; e++) c[key(m.tri[t + e], m.tri[t + (e + 1) % 3])]++;
    // Open edges, in the direction in which their triangle runs, and which of them hang together
    std::vector<std::pair<uint32_t, uint32_t>> open;
    std::unordered_map<uint32_t, uint32_t> group;
    auto find = [&](uint32_t i) { while (group[i] != i) i = group[i] = group[group[i]]; return i; };
    for (auto& [k, n] : c) {
        uint32_t a = (uint32_t)(k >> 32), b = (uint32_t)k;
        auto back = c.find(key(b, a));
        for (int i = back == c.end() ? 0 : back->second; i < n; i++) { open.push_back({a, b}); group.emplace(a, a); group.emplace(b, b); group[find(a)] = find(b); }
    }
    if (open.empty()) return m;
    struct Hole { double x = 0, y = 0, z = 0, low = 1e9; int n = 0; uint32_t centre = 0; };
    std::unordered_map<uint32_t, Hole> holes;
    for (auto& [v, g] : group) { Hole& h = holes[find(v)]; const float* p = &m.pos[v * 3]; h.x += p[0]; h.y += p[1]; h.z += p[2]; h.low = std::min(h.low, (double)p[2]); h.n++; }
    auto add = [&](double x, double y, double z) { m.pos.insert(m.pos.end(), {(float)x, (float)y, (float)z}); m.rgb.insert(m.rgb.end(), {128, 128, 128}); return (uint32_t)m.points() - 1; };
    for (auto& [g, h] : holes) h.centre = add(h.x / h.n, h.y / h.n, h.low < height ? 0 : h.z / h.n);
    std::unordered_map<uint32_t, uint32_t> foot;
    auto down = [&](uint32_t v) { auto f = foot.find(v); if (f != foot.end()) return f->second; double x = m.pos[v * 3], y = m.pos[v * 3 + 1]; return foot[v] = add(x, y, 0); };
    for (auto& [a, b] : open) {
        const Hole h = holes[find(a)];
        // Gaps that reach the table get a wall down to it and a floor, all others are filled towards their middle
        if (h.low < height) { uint32_t A = down(a), B = down(b); m.tri.insert(m.tri.end(), {b, a, A, b, A, B, B, A, h.centre}); }
        else m.tri.insert(m.tri.end(), {b, a, h.centre});
    }
    normals(m);
    return m;
}

bool writeStl(const Mesh& m, const std::string& path) {
    FILE* f = fopen(path.c_str(), "wb"); if (!f) return false;
    std::vector<char> b(84 + (size_t)m.triangles() * 50, 0);
    const char title[] = "Object Scan, millimetres"; std::memcpy(b.data(), title, sizeof title);
    uint32_t n = m.triangles(); std::memcpy(&b[80], &n, 4);
    for (uint32_t t = 0; t < n; t++) {
        float v[12] = {}; for (int e = 0; e < 3; e++) for (int q = 0; q < 3; q++) v[3 + e * 3 + q] = m.pos[m.tri[t * 3 + e] * 3 + q];
        V3 g = unit(cross(V3{(double)v[6] - v[3], (double)v[7] - v[4], (double)v[8] - v[5]}, V3{(double)v[9] - v[3], (double)v[10] - v[4], (double)v[11] - v[5]}));
        for (int q = 0; q < 3; q++) v[q] = (float)g[q];
        std::memcpy(&b[84 + (size_t)t * 50], v, 48);
    }
    bool ok = fwrite(b.data(), 1, b.size(), f) == b.size();
    return fclose(f) == 0 && ok;
}

bool writePly(const Mesh& m, const std::string& path) {
    FILE* f = fopen(path.c_str(), "wb"); if (!f) return false;
    fprintf(f, "ply\nformat binary_little_endian 1.0\ncomment Object Scan, millimetres\nelement vertex %d\nproperty float x\nproperty float y\nproperty float z\nproperty float nx\nproperty float ny\nproperty float nz\nproperty uchar red\nproperty uchar green\nproperty uchar blue\nelement face %d\nproperty list uchar int vertex_indices\nend_header\n", m.points(), m.triangles());
    std::vector<char> b((size_t)m.points() * 27 + (size_t)m.triangles() * 13);
    char* p = b.data();
    for (int i = 0; i < m.points(); i++) { std::memcpy(p, &m.pos[i * 3], 12); std::memcpy(p + 12, &m.nrm[i * 3], 12); std::memcpy(p + 24, &m.rgb[i * 3], 3); p += 27; }
    for (int i = 0; i < m.triangles(); i++) { *p = 3; std::memcpy(p + 1, &m.tri[i * 3], 12); p += 13; }
    bool ok = fwrite(b.data(), 1, b.size(), f) == b.size();
    return fclose(f) == 0 && ok;
}
}  // namespace s3d
