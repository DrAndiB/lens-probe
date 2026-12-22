// Small vectors, matrices, a dense solver and a parallel loop. No outside libraries.
#pragma once
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <exception>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace s3d {

struct V3 {
    double x = 0, y = 0, z = 0;
    double& operator[](int i) { return (&x)[i]; }
    double operator[](int i) const { return (&x)[i]; }
};
inline V3 operator+(V3 a, V3 b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
inline V3 operator-(V3 a, V3 b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
inline V3 operator*(V3 a, double s) { return {a.x * s, a.y * s, a.z * s}; }
inline double dot(V3 a, V3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
inline V3 cross(V3 a, V3 b) { return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }
inline double norm(V3 a) { return std::sqrt(dot(a, a)); }
inline V3 unit(V3 a) { double n = norm(a); return n > 0 ? a * (1 / n) : a; }

struct M3 {
    double m[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    double* operator[](int r) { return m + 3 * r; }
    const double* operator[](int r) const { return m + 3 * r; }
    V3 row(int r) const { return {m[3 * r], m[3 * r + 1], m[3 * r + 2]}; }
};
inline V3 operator*(const M3& a, V3 v) { return {dot(a.row(0), v), dot(a.row(1), v), dot(a.row(2), v)}; }
inline M3 operator*(const M3& a, const M3& b) {
    M3 r;
    for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) r[i][j] = a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j];
    return r;
}
inline M3 transpose(const M3& a) {
    M3 r;
    for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) r[i][j] = a[j][i];
    return r;
}
inline M3 rows(V3 a, V3 b, V3 c) { M3 r; for (int i = 0; i < 3; i++) { r[0][i] = a[i]; r[1][i] = b[i]; r[2][i] = c[i]; } return r; }

/// Rotation by a vector: its direction is the axis, its length the angle.
inline M3 expm(V3 w) {
    double t = norm(w), a = t < 1e-9 ? 1 : std::sin(t) / t, b = t < 1e-9 ? 0.5 : (1 - std::cos(t)) / (t * t);
    M3 K; K.m[0] = K.m[4] = K.m[8] = 0; K[0][1] = -w.z; K[0][2] = w.y; K[1][0] = w.z; K[1][2] = -w.x; K[2][0] = -w.y; K[2][1] = w.x;
    M3 K2 = K * K, r;
    for (int i = 0; i < 9; i++) r.m[i] += a * K.m[i] + b * K2.m[i];
    return r;
}
inline V3 logm(const M3& r) {
    double c = std::clamp((r.m[0] + r.m[4] + r.m[8] - 1) / 2, -1.0, 1.0), t = std::acos(c);
    V3 v{r[2][1] - r[1][2], r[0][2] - r[2][0], r[1][0] - r[0][1]};
    double s = std::sin(t);
    return v * (std::abs(s) < 1e-9 ? 0.5 : t / (2 * s));
}
inline double angle(const M3& a, const M3& b) { return norm(logm(a * transpose(b))); }
/// x y z w
inline M3 fromQuat(const double* q) {
    double n = std::sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]), x = q[0] / n, y = q[1] / n, z = q[2] / n, w = q[3] / n;
    M3 r;
    r[0][0] = 1 - 2 * (y * y + z * z); r[0][1] = 2 * (x * y - z * w); r[0][2] = 2 * (x * z + y * w);
    r[1][0] = 2 * (x * y + z * w); r[1][1] = 1 - 2 * (x * x + z * z); r[1][2] = 2 * (y * z - x * w);
    r[2][0] = 2 * (x * z - y * w); r[2][1] = 2 * (y * z + x * w); r[2][2] = 1 - 2 * (x * x + y * y);
    return r;
}

/// Inverse of a symmetric 3x3 matrix. False if it is singular.
inline bool invSym(const double* a, double* o) {
    double c0 = a[4] * a[8] - a[5] * a[5], c1 = a[2] * a[5] - a[1] * a[8], c2 = a[1] * a[5] - a[2] * a[4];
    double d = a[0] * c0 + a[1] * c1 + a[2] * c2;
    if (!(std::abs(d) > 1e-300)) return false;
    d = 1 / d;
    o[0] = c0 * d; o[1] = o[3] = c1 * d; o[2] = o[6] = c2 * d;
    o[4] = (a[0] * a[8] - a[2] * a[2]) * d; o[5] = o[7] = (a[1] * a[2] - a[0] * a[5]) * d; o[8] = (a[0] * a[4] - a[1] * a[1]) * d;
    return true;
}

/// Solves A x = b for a symmetric positive matrix. Uses and destroys the lower half of A.
inline bool cholesky(std::vector<double>& A, std::vector<double>& b, int n) {
    for (int j = 0; j < n; j++) {
        double* rj = &A[(size_t)j * n];
        double d = rj[j];
        for (int k = 0; k < j; k++) d -= rj[k] * rj[k];
        if (!(d > 0)) return false;
        d = std::sqrt(d);
        rj[j] = d;
        for (int i = j + 1; i < n; i++) {
            double* ri = &A[(size_t)i * n];
            double s = ri[j];
            for (int k = 0; k < j; k++) s -= ri[k] * rj[k];
            ri[j] = s / d;
        }
    }
    for (int i = 0; i < n; i++) { double s = b[i]; for (int k = 0; k < i; k++) s -= A[(size_t)i * n + k] * b[k]; b[i] = s / A[(size_t)i * n + i]; }
    for (int i = n - 1; i >= 0; i--) { double s = b[i]; for (int k = i + 1; k < n; k++) s -= A[(size_t)k * n + i] * b[k]; b[i] = s / A[(size_t)i * n + i]; }
    return true;
}

/// Runs f(index, worker) for every index on several cores. The first error is passed on.
inline void parallel(int n, int workers, const std::function<void(int, int)>& f) {
    workers = std::max(1, std::min(workers, n));
    if (workers == 1) { for (int i = 0; i < n; i++) f(i, 0); return; }
    std::atomic<int> next{0};
    std::exception_ptr failed;
    std::mutex guard;
    std::vector<std::thread> t;
    for (int w = 0; w < workers; w++) t.emplace_back([&, w] {
        try { for (int i; (i = next++) < n;) f(i, w); }
        catch (...) { next = n; std::lock_guard<std::mutex> l(guard); failed = std::current_exception(); }
    });
    for (auto& x : t) x.join();
    if (failed) std::rethrow_exception(failed);  // otherwise a problem on another core would end the whole app
}

/// Same random numbers on every run, so that a scan always gives the same model.
struct Random {
    uint64_t s;
    explicit Random(uint64_t seed) : s(seed * 0x9E3779B97F4A7C15ull + 1) {}
    uint32_t next() { s ^= s << 13; s ^= s >> 7; s ^= s << 17; return (uint32_t)(s >> 32); }
    int below(int n) { return (int)(((uint64_t)next() * n) >> 32); }
};

template <class T> T median(std::vector<T> v) {
    if (v.empty()) return T();
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    return v[v.size() / 2];
}

/// A lens as the phone calibrated it, in pixels of the saved picture, counted from the middle of the first pixel.
struct Lens {
    int w = 0, h = 0;
    double fx = 1, fy = 1, cx = 0, cy = 0, k[3] = {0, 0, 0}, p[2] = {0, 0};
    /// Bends a straight direction (x, y, 1) the way the lens does.
    void bend(double x, double y, double& a, double& b) const {
        double r = x * x + y * y, g = 1 + r * (k[0] + r * (k[1] + r * k[2]));
        a = x * g + 2 * p[0] * x * y + p[1] * (r + 2 * x * x);
        b = y * g + p[0] * (r + 2 * y * y) + 2 * p[1] * x * y;
    }
    void toPixel(double x, double y, double& u, double& v) const { double a, b; bend(x, y, a, b); u = fx * a + cx; v = fy * b + cy; }
    /// The straight direction (x, y, 1) that belongs to a pixel.
    V3 ray(double u, double v) const {
        double a = (u - cx) / fx, b = (v - cy) / fy, x = a, y = b;
        for (int i = 0; i < 25; i++) {
            double c, d; bend(x, y, c, d);
            double ex = a - c, ey = b - d;
            x += ex; y += ey;
            if (ex * ex + ey * ey < 1e-20) break;
        }
        return {x, y, 1};
    }
};

struct Pose { M3 R; V3 C; int lens = 0; };  // camera from world, and where the camera stands

struct Stopped {};
struct Problem { std::string text; };

}  // namespace s3d
