#include "poses.h"
#include <numeric>
namespace s3d {
namespace {

struct Link { int a, b; std::vector<std::pair<int, int>> m; M3 R; bool ok = false; };  // R: camera b from camera a

double sampson(const M3& E, V3 a, V3 b) {
    V3 l = E * a, k = transpose(E) * b;
    double e = dot(b, l);
    return e * e / (l.x * l.x + l.y * l.y + k.x * k.x + k.y * k.y + 1e-18);
}
M3 essential(const M3& R, V3 t) { M3 K; K.m[0] = K.m[4] = K.m[8] = 0; K[0][1] = -t.z; K[0][2] = t.y; K[1][0] = t.z; K[1][2] = -t.x; K[2][0] = -t.y; K[2][1] = t.x; return K * R; }

/// Improves rotation and direction so that the given matches lie on their epipolar lines.
bool polish(M3& R, V3& t, const std::vector<V3>& a, const std::vector<V3>& b, const std::vector<int>& use, int rounds) {
    for (int it = 0; it < rounds; it++) {
        V3 t1 = unit(cross(t, std::abs(t.x) < 0.7 ? V3{1, 0, 0} : V3{0, 1, 0})), t2 = cross(t, t1);
        std::vector<double> A(25), g(5);
        M3 E = essential(R, t), Et = transpose(E);
        for (int i : use) {
            V3 q = R * a[i], n = cross(q, b[i]), s = cross(q, cross(b[i], t)), l = E * a[i], k = Et * b[i];
            double w = 1 / (l.x * l.x + l.y * l.y + k.x * k.x + k.y * k.y + 1e-12), r = dot(t, n);
            double J[5] = {s.x, s.y, s.z, dot(t1, n), dot(t2, n)};
            for (int x = 0; x < 5; x++) { g[x] -= w * J[x] * r; for (int y = 0; y <= x; y++) A[x * 5 + y] += w * J[x] * J[y]; }
        }
        for (int x = 0; x < 5; x++) A[x * 6] = A[x * 6] * (1 + 1e-9) + 1e-12;
        if (!cholesky(A, g, 5)) return false;
        V3 w{g[0], g[1], g[2]};
        if (norm(w) > 0.5) return false;
        R = expm(w) * R;
        t = unit(t + t1 * g[3] + t2 * g[4]);
        if (g[0] * g[0] + g[1] * g[1] + g[2] * g[2] + g[3] * g[3] + g[4] * g[4] < 1e-18) break;
    }
    return true;
}

/// Keeps the matches that fit one movement between the two pictures. Starts from the motion sensors.
void verify(Link& l, const std::vector<std::vector<V3>>& rays, const M3& guess, double tolerance) {
    int n = (int)l.m.size();
    l.ok = false;
    if (n < 25) return;
    std::vector<V3> a(n), b(n);
    for (int i = 0; i < n; i++) { a[i] = rays[l.a][l.m[i].first]; b[i] = rays[l.b][l.m[i].second]; }
    Random rnd(l.a * 1000 + l.b);
    double t2 = tolerance * tolerance;
    int best = 0, need = 400;
    M3 bestR; V3 bestT;
    auto count = [&](const M3& R, V3 t, std::vector<int>* in) {
        M3 E = essential(R, t);
        int c = 0;
        for (int i = 0; i < n; i++) if (sampson(E, a[i], b[i]) < t2) { c++; if (in) in->push_back(i); }
        return c;
    };
    for (int it = 0; it < need; it++) {
        std::vector<int> s;
        while (s.size() < 5) { int i = rnd.below(n); if (std::find(s.begin(), s.end(), i) == s.end()) s.push_back(i); }
        M3 R = guess;
        V3 t = cross(cross(R * a[s[0]], b[s[0]]), cross(R * a[s[1]], b[s[1]]));
        if (norm(t) < 1e-12) continue;
        t = unit(t);
        if (!polish(R, t, a, b, s, 8) || angle(R, guess) > 0.3) continue;
        int c = count(R, t, nullptr);
        if (c > best) {
            best = c; bestR = R; bestT = t;
            double p = std::pow((double)c / n, 5);
            // Limit it before it becomes a whole number: few hits ask for billions of tries
            need = (int)std::min(400., std::log(1e-4) / std::log(std::max(1e-12, 1 - std::clamp(p, 1e-9, 1 - 1e-9))) + 10);
        }
    }
    if (best < 20) return;
    std::vector<int> in;
    for (int r = 0; r < 4; r++) {
        in.clear();
        count(bestR, bestT, &in);
        if (in.size() < 20 || !polish(bestR, bestT, a, b, in, 4)) return;
    }
    in.clear();
    count(bestR, bestT, &in);
    if ((int)in.size() < 25 || in.size() < 0.25 * n) return;
    std::vector<std::pair<int, int>> keep;
    for (int i : in) keep.push_back(l.m[i]);
    l.m = std::move(keep);
    l.R = bestR;
    l.ok = true;
}

/// Finds one rotation per camera that agrees best with all measured rotations between two cameras.
void averageRotations(std::vector<M3>& R, std::vector<Link>& links) {
    int n = (int)R.size();
    for (int it = 0; it < 25; it++) {
        double limit = std::max(0.004, 0.06 * std::pow(0.7, it));
        std::vector<double> A((size_t)9 * n * n), g(3 * n);
        for (int i = 0; i < 3 * n; i++) A[(size_t)i * 3 * n + i] = 1e-4;
        auto add = [&](int r, int c, double v) { if (r >= c) A[(size_t)r * 3 * n + c] += v; };
        for (auto& l : links) if (l.ok) {
            V3 e = logm(l.R * R[l.a] * transpose(R[l.b]));  // d_b - R_ab d_a = e
            double w = 1 / (1 + dot(e, e) / (limit * limit));
            w *= w * std::min(1.0, l.m.size() / 200.0);
            V3 re = transpose(l.R) * e;
            for (int i = 0; i < 3; i++) {
                add(3 * l.b + i, 3 * l.b + i, w); add(3 * l.a + i, 3 * l.a + i, w);
                g[3 * l.b + i] += w * e[i]; g[3 * l.a + i] -= w * re[i];
                for (int j = 0; j < 3; j++) { add(3 * l.b + i, 3 * l.a + j, -w * l.R[i][j]); add(3 * l.a + j, 3 * l.b + i, -w * l.R[i][j]); }
            }
        }
        if (!cholesky(A, g, 3 * n)) return;
        double big = 0;
        for (int i = 0; i < n; i++) { V3 d{g[3 * i], g[3 * i + 1], g[3 * i + 2]}; R[i] = expm(d) * R[i]; big = std::max(big, norm(d)); }
        if (it > 12 && big < 1e-7) break;
    }
    for (auto& l : links) if (l.ok && angle(l.R * R[l.a], R[l.b]) > 0.02) l.ok = false;
}

struct Set { std::vector<int> p; explicit Set(int n) : p(n) { std::iota(p.begin(), p.end(), 0); } int find(int i) { while (p[i] != i) i = p[i] = p[p[i]]; return i; } void join(int a, int b) { p[find(a)] = find(b); } };

/// With all rotations known, positions and points follow from one linear problem, solved repeatedly
/// while sightings that disagree lose weight. The rough guess only fixes place and size.
void positions(Scene& s, const std::vector<std::vector<V3>>& rays, const std::vector<int>& feature, const std::vector<int>& start, double distance, int workers) {
    int n = (int)s.cams.size(), m = (int)s.pts.size();
    std::vector<V3> guess(n), dir(s.obs.size());
    std::vector<double> depth(s.obs.size(), distance), weight(s.obs.size(), 1.0);
    for (int i = 0; i < n; i++) guess[i] = s.cams[i].C;
    for (size_t o = 0; o < s.obs.size(); o++) dir[o] = unit(transpose(s.cams[s.obs[o].cam].R) * rays[s.obs[o].cam][feature[o]]);
    for (int it = 0; it < 25; it++) {
        double limit = std::max(0.003, 0.15 * std::pow(0.72, it));
        std::vector<std::vector<double>> As(workers, std::vector<double>((size_t)9 * n * n)), gs(workers, std::vector<double>(3 * n));
        std::vector<double> Hi((size_t)m * 9);
        const int CHUNK = 256;
        parallel((m + CHUNK - 1) / CHUNK, workers, [&](int c, int wk) {
            auto &A = As[wk];
            for (int k = c * CHUNK; k < std::min(m, (c + 1) * CHUNK); k++) {
                double H[9] = {};
                std::vector<std::pair<int, std::array<double, 9>>> B;
                for (int o = start[k]; o < start[k + 1]; o++) {
                    double w = weight[o] / (depth[o] * depth[o]);
                    V3 d = dir[o];
                    std::array<double, 9> P;
                    for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) { P[i * 3 + j] = w * ((i == j) - d[i] * d[j]); H[i * 3 + j] += P[i * 3 + j]; }
                    B.push_back({s.obs[o].cam, P});
                }
                for (int i = 0; i < 9; i += 4) H[i] += 1e-12;
                double* I = &Hi[(size_t)k * 9];
                if (!invSym(H, I)) { std::fill(I, I + 9, 0.); continue; }
                for (auto& [ci, P] : B) {
                    for (int i = 0; i < 3; i++) for (int j = 0; j <= i; j++) A[(size_t)(3 * ci + i) * 3 * n + 3 * ci + j] += P[i * 3 + j];
                    double T[9] = {};
                    for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) for (int q = 0; q < 3; q++) T[i * 3 + j] += P[i * 3 + q] * I[q * 3 + j];
                    for (auto& [cj, Q] : B) if (cj <= ci)
                        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) { double v = 0; for (int q = 0; q < 3; q++) v += T[i * 3 + q] * Q[q * 3 + j]; if (ci != cj || j <= i) A[(size_t)(3 * ci + i) * 3 * n + 3 * cj + j] -= v; }
                }
            }
        });
        for (int w = 1; w < workers; w++) for (size_t i = 0; i < As[0].size(); i++) As[0][i] += As[w][i];
        std::vector<double> g(3 * n);
        // The pull towards the guess gets weaker and weaker
        double pull = 30 / (distance * distance) * std::pow(0.6, it) + 1e-3 / (distance * distance);
        for (int i = 0; i < 3 * n; i++) { As[0][(size_t)i * 3 * n + i] += pull; g[i] = pull * guess[i / 3][i % 3]; }
        if (!cholesky(As[0], g, 3 * n)) throw Problem{"The pictures could not be fitted together."};
        for (int i = 0; i < n; i++) s.cams[i].C = {g[3 * i], g[3 * i + 1], g[3 * i + 2]};
        parallel(m, workers, [&](int k, int) {
            V3 b;
            for (int o = start[k]; o < start[k + 1]; o++) { V3 c = s.cams[s.obs[o].cam].C, d = dir[o]; b = b + (c - d * dot(d, c)) * (weight[o] / (depth[o] * depth[o])); }
            const double* I = &Hi[(size_t)k * 9];
            V3 X{I[0] * b.x + I[1] * b.y + I[2] * b.z, I[3] * b.x + I[4] * b.y + I[5] * b.z, I[6] * b.x + I[7] * b.y + I[8] * b.z};
            s.pts[k] = X;
            for (int o = start[k]; o < start[k + 1]; o++) {
                V3 v = X - s.cams[s.obs[o].cam].C;
                double z = dot(v, dir[o]);
                depth[o] = std::clamp(z, distance * 0.3, distance * 5);
                double e = norm(v - dir[o] * z) / depth[o];
                double q = 1 / (1 + e * e / (limit * limit));
                weight[o] = z > 0 ? q * q : 1e-6;
            }
        });
    }
}
}  // namespace

// ---------------------------------------------------------------- Fine-tuning

namespace {
struct Row { double r[2], cam[2][6], len[2][6], pt[2][3], w; };

/// Error of one sighting and how it changes with camera, lens and point. False if it lies behind the camera.
bool look(const Pose& c, const Lens& l, V3 X, const Obs& o, double px, Row* q, double& e2) {
    V3 p = c.R * (X - c.C);
    if (p.z < 1e-6) return false;
    double x = p.x / p.z, y = p.y / p.z, r = x * x + y * y, a, b;
    l.bend(x, y, a, b);
    double ru = (l.fx * a + l.cx - o.u) / px, rv = (l.fy * b + l.cy - o.v) / px;
    e2 = ru * ru + rv * rv;
    if (!q) return true;
    double g = 1 + r * (l.k[0] + r * (l.k[1] + r * l.k[2])), dg = l.k[0] + r * (2 * l.k[1] + 3 * r * l.k[2]);
    double axx = g + 2 * x * x * dg + 2 * l.p[0] * y + 6 * l.p[1] * x, axy = 2 * x * y * dg + 2 * l.p[0] * x + 2 * l.p[1] * y, ayy = g + 2 * y * y * dg + 6 * l.p[0] * y + 2 * l.p[1] * x;
    double iz = 1 / p.z, J[2][3];
    double fu = l.fx / px, fv = l.fy / px;
    J[0][0] = fu * axx * iz; J[0][1] = fu * axy * iz; J[0][2] = -fu * (axx * x + axy * y) * iz;
    J[1][0] = fv * axy * iz; J[1][1] = fv * ayy * iz; J[1][2] = -fv * (axy * x + ayy * y) * iz;
    q->r[0] = ru; q->r[1] = rv;
    for (int i = 0; i < 2; i++) {
        V3 j{J[i][0], J[i][1], J[i][2]}, w = cross(p, j);  // turning by d moves p by d x p
        for (int k = 0; k < 3; k++) {
            q->cam[i][k] = w[k];
            double d = j.x * c.R[0][k] + j.y * c.R[1][k] + j.z * c.R[2][k];
            q->cam[i][3 + k] = -d;
            q->pt[i][k] = d;
        }
    }
    double n[2] = {fu * a, fv * b}, m[2] = {fu * x, fv * y};
    for (int i = 0; i < 2; i++) { q->len[i][0] = n[i]; q->len[i][1] = m[i] * r; q->len[i][2] = m[i] * r * r; q->len[i][3] = m[i] * r * r * r; q->len[i][4] = i == 0 ? 1 / px : 0; q->len[i][5] = i == 1 ? 1 / px : 0; }
    return true;
}
const double SOFT = 1.0;  // pixels beyond which a sighting counts less and less
double loss(double e2) { return SOFT * SOFT * std::log1p(e2 / (SOFT * SOFT)); }
}  // namespace

void adjust(Scene& s, Fit fit, double px, int rounds, int workers, const Tick& tick) {
    const int nc = (int)s.cams.size(), np = (int)s.pts.size(), n = 6 * nc + 12;
    std::vector<int> start(np + 1);
    for (auto& o : s.obs) start[o.pt + 1]++;
    for (int i = 0; i < np; i++) start[i + 1] += start[i];
    const int CHUNK = 128, chunks = (np + CHUNK - 1) / CHUNK;
    auto cost = [&](const Scene& q) {
        std::vector<double> c(workers);
        parallel(chunks, workers, [&](int k, int w) {
            for (int p = k * CHUNK; p < std::min(np, (k + 1) * CHUNK); p++) for (int o = start[p]; o < start[p + 1]; o++) {
                const Obs& b = q.obs[o]; double e;
                c[w] += look(q.cams[b.cam], q.lens[q.cams[b.cam].lens], q.pts[p], b, px, nullptr, e) ? loss(e) : 100.;
            }
        });
        return std::accumulate(c.begin(), c.end(), 0.);
    };
    bool on[6] = {fit.focal, fit.bend, fit.bend, fit.bend, fit.centre, fit.centre};
    double now = cost(s), damp = 1e-4;
    std::vector<std::vector<double>> As(workers), gs(workers);
    std::vector<double> Vi((size_t)np * 9);
    std::vector<V3> gp(np);
    std::vector<Row> rows(s.obs.size());
    for (int it = 0; it < rounds; it++) {
        tick((double)it / rounds);
        for (int w = 0; w < workers; w++) { As[w].assign((size_t)n * n, 0.); gs[w].assign(n, 0.); }
        parallel(chunks, workers, [&](int ch, int wk) {
            auto &A = As[wk], &g = gs[wk];
            struct Block { int at; double W[6][3]; };
            std::vector<Block> B;
            for (int p = ch * CHUNK; p < std::min(np, (ch + 1) * CHUNK); p++) {
                double V[9] = {}; V3 b; B.clear();
                Block L[2]; L[0].at = 6 * nc; L[1].at = 6 * nc + 6; std::memset(L[0].W, 0, sizeof L[0].W); std::memset(L[1].W, 0, sizeof L[1].W);
                for (int o = start[p]; o < start[p + 1]; o++) {
                    Row& q = rows[o]; const Obs& ob = s.obs[o]; double e;
                    int l = s.cams[ob.cam].lens;
                    if (!look(s.cams[ob.cam], s.lens[l], s.pts[p], ob, px, &q, e)) { q.w = 0; continue; }
                    q.w = 1 / (1 + e / (SOFT * SOFT));
                    for (int i = 0; i < 6; i++) if (!on[i]) q.len[0][i] = q.len[1][i] = 0;
                    Block c; c.at = 6 * ob.cam;
                    int la = 6 * nc + 6 * l;
                    for (int r = 0; r < 3; r++) for (int t = 0; t < 3; t++) V[r * 3 + t] += q.w * (q.pt[0][r] * q.pt[0][t] + q.pt[1][r] * q.pt[1][t]);
                    for (int r = 0; r < 3; r++) b[r] -= q.w * (q.pt[0][r] * q.r[0] + q.pt[1][r] * q.r[1]);
                    for (int r = 0; r < 6; r++) {
                        g[c.at + r] -= q.w * (q.cam[0][r] * q.r[0] + q.cam[1][r] * q.r[1]);
                        g[la + r] -= q.w * (q.len[0][r] * q.r[0] + q.len[1][r] * q.r[1]);
                        for (int t = 0; t <= r; t++) { A[(size_t)(c.at + r) * n + c.at + t] += q.w * (q.cam[0][r] * q.cam[0][t] + q.cam[1][r] * q.cam[1][t]); A[(size_t)(la + r) * n + la + t] += q.w * (q.len[0][r] * q.len[0][t] + q.len[1][r] * q.len[1][t]); }
                        for (int t = 0; t < 6; t++) A[(size_t)(la + r) * n + c.at + t] += q.w * (q.len[0][r] * q.cam[0][t] + q.len[1][r] * q.cam[1][t]);
                        for (int t = 0; t < 3; t++) { c.W[r][t] = q.w * (q.cam[0][r] * q.pt[0][t] + q.cam[1][r] * q.pt[1][t]); L[l].W[r][t] += q.w * (q.len[0][r] * q.pt[0][t] + q.len[1][r] * q.pt[1][t]); }
                    }
                    B.push_back(c);
                }
                for (int i = 0; i < 9; i += 4) V[i] = V[i] * (1 + damp) + 1e-12;
                double* I = &Vi[(size_t)p * 9];
                gp[p] = b;
                if (!invSym(V, I)) { std::fill(I, I + 9, 0.); continue; }
                B.push_back(L[0]); B.push_back(L[1]);
                for (auto& x : B) {
                    double T[6][3];
                    for (int r = 0; r < 6; r++) for (int t = 0; t < 3; t++) T[r][t] = x.W[r][0] * I[t] + x.W[r][1] * I[3 + t] + x.W[r][2] * I[6 + t];
                    for (int r = 0; r < 6; r++) g[x.at + r] -= T[r][0] * b.x + T[r][1] * b.y + T[r][2] * b.z;
                    for (auto& y : B) if (y.at <= x.at)
                        for (int r = 0; r < 6; r++) { double* a = &A[(size_t)(x.at + r) * n + y.at]; for (int t = 0; t < 6; t++) a[t] -= T[r][0] * y.W[t][0] + T[r][1] * y.W[t][1] + T[r][2] * y.W[t][2]; }
                }
            }
        });
        for (int w = 1; w < workers; w++) { for (size_t i = 0; i < As[0].size(); i++) As[0][i] += As[w][i]; for (int i = 0; i < n; i++) gs[0][i] += gs[w][i]; }
        for (int i = 0; i < n; i++) { double& d = As[0][(size_t)i * n + i]; d = d * (1 + damp) + 1e-9; if (i >= 6 * nc && !on[(i - 6 * nc) % 6]) d = 1; }
        for (int i = 0; i < nc; i++) if (!s.placed[i]) for (int j = 0; j < 6; j++) As[0][(size_t)(6 * i + j) * n + 6 * i + j] += 1;
        std::vector<double>& d = gs[0];
        bool good = cholesky(As[0], d, n);
        Scene t = s;
        if (good) {
            for (int i = 0; i < nc; i++) if (s.placed[i]) { t.cams[i].R = expm({d[6 * i], d[6 * i + 1], d[6 * i + 2]}) * s.cams[i].R; t.cams[i].C = s.cams[i].C + V3{d[6 * i + 3], d[6 * i + 4], d[6 * i + 5]}; }
            for (int l = 0; l < 2; l++) { double* e = &d[6 * nc + 6 * l]; Lens& q = t.lens[l]; q.fx *= 1 + e[0]; q.fy *= 1 + e[0]; for (int i = 0; i < 3; i++) q.k[i] += e[1 + i]; q.cx += e[4]; q.cy += e[5]; }
            parallel(np, workers, [&](int p, int) {
                V3 b = gp[p];
                for (int o = start[p]; o < start[p + 1]; o++) {
                    const Row& q = rows[o]; if (q.w == 0) continue;
                    const double *c = &d[6 * s.obs[o].cam], *e = &d[6 * nc + 6 * s.cams[s.obs[o].cam].lens];
                    for (int i = 0; i < 2; i++) { double v = 0; for (int j = 0; j < 6; j++) v += q.cam[i][j] * c[j] + q.len[i][j] * e[j]; for (int j = 0; j < 3; j++) b[j] -= q.w * q.pt[i][j] * v; }
                }
                const double* I = &Vi[(size_t)p * 9];
                t.pts[p] = s.pts[p] + V3{I[0] * b.x + I[1] * b.y + I[2] * b.z, I[3] * b.x + I[4] * b.y + I[5] * b.z, I[6] * b.x + I[7] * b.y + I[8] * b.z};
            });
            double then = cost(t);
            if (then < now) {
                double gain = (now - then) / now;
                s = std::move(t); now = then; damp = std::max(1e-9, damp / 5);
                if (gain < 1e-6) break;
                continue;
            }
        }
        damp *= 8;
        if (damp > 1e6) break;
    }
    double sum = 0;
    for (auto& o : s.obs) { double e = 0; look(s.cams[o.cam], s.lens[s.cams[o.cam].lens], s.pts[o.pt], o, px, nullptr, e); sum += std::sqrt(e); }
    s.error = s.obs.empty() ? 0 : sum / s.obs.size();
}

void prune(Scene& s, double limit) {
    std::vector<std::vector<Obs>> keep(s.pts.size());
    for (auto& o : s.obs) {
        double e;
        // limit is in searched pixels; look() works in saved ones when px is 1
        if (s.placed[o.cam] && look(s.cams[o.cam], s.lens[s.cams[o.cam].lens], s.pts[o.pt], o, 1, nullptr, e) && e < limit * limit) keep[o.pt].push_back(o);
    }
    std::vector<V3> pts; std::vector<Obs> obs;
    for (size_t p = 0; p < keep.size(); p++) {
        if (keep[p].size() < 2) continue;
        double wide = 0;
        for (auto& a : keep[p]) for (auto& b : keep[p]) if (a.cam < b.cam) wide = std::max(wide, 1 - dot(unit(s.pts[p] - s.cams[a.cam].C), unit(s.pts[p] - s.cams[b.cam].C)));
        if (wide < 1 - std::cos(0.03)) continue;  // lines of sight that hardly cross say little about depth
        for (auto& o : keep[p]) { obs.push_back(o); obs.back().pt = (int)pts.size(); }
        pts.push_back(s.pts[p]);
    }
    s.pts = std::move(pts); s.obs = std::move(obs);
}

// ---------------------------------------------------------------- All together

double zoomOfWide(const std::vector<Features>& f, const Lens lens[2], int workers) {
    int n = (int)f.size() / 2, step = std::max(1, n / 8);
    std::vector<double> z(n / step + 1);
    parallel(n / step, workers, [&](int q, int) {
        const Features &a = f[q * step], &b = f[n + q * step];
        auto m = matchFeatures(a, b);
        if (m.size() < 20) return;
        Random rnd(q + 1);
        int best = 0; double at = 0;
        for (int it = 0; it < 500; it++) {
            auto s = m[rnd.below((int)m.size())], t = m[rnd.below((int)m.size())];
            double ax = a.x[t.first] - a.x[s.first], ay = a.y[t.first] - a.y[s.first], bx = b.x[t.second] - b.x[s.second], by = b.y[t.second] - b.y[s.second], d = ax * ax + ay * ay;
            if (d < 100 * 100) continue;
            double c = (ax * bx + ay * by) / d, e = (ax * by - ay * bx) / d;
            int in = 0;
            for (auto& k : m) { double x = a.x[k.first] - a.x[s.first], y = a.y[k.first] - a.y[s.first], u = c * x - e * y - (b.x[k.second] - b.x[s.second]), v = e * x + c * y - (b.y[k.second] - b.y[s.second]); in += u * u + v * v < 64; }
            if (in > best) { best = in; at = std::hypot(c, e); }
        }
        if (best >= 15) z[q] = at;
    });
    z.erase(std::remove(z.begin(), z.end(), 0.), z.end());
    return z.size() < 2 ? 0 : median(z) * lens[0].fx / lens[1].fx;
}

Scene solvePoses(const std::vector<Features>& f, const Lens lens[2], const std::vector<M3>& prior, double distance, double px, int workers, const Tick& tick, std::vector<std::string>& log) {
    const int n = (int)f.size(), half = n / 2;
    std::vector<std::vector<V3>> rays(n);
    auto saved = [px](double v) { return (v + 0.5) * px - 0.5; };
    parallel(n, workers, [&](int i, int) { const Lens& l = lens[i >= half]; for (int k = 0; k < f[i].size(); k++) rays[i].push_back(l.ray(saved(f[i].x[k]), saved(f[i].y[k]))); });

    // Compare only pictures that show the same side of the object
    std::vector<Link> links;
    auto apart = [&](int i, int j) { return std::acos(std::clamp(dot(prior[i].row(2), prior[j].row(2)), -1., 1.)) * 180 / M_PI; };
    auto near = [&](int i, int lo, int hi, double limit, int count, bool both) {
        std::vector<std::pair<double, int>> c;
        for (int j = lo; j < hi; j++) if (j != i && j != i + half) { double a = apart(i, j); if (a < limit) c.push_back({a, j}); }
        std::sort(c.begin(), c.end());
        for (int q = 0; q < std::min(count, (int)c.size()); q++) {
            int a = i, b = c[q].second;
            if (both && a > b) std::swap(a, b);
            bool known = false;
            for (auto& l : links) known |= l.a == a && l.b == b;
            if (!known) { Link l; l.a = a; l.b = b; links.push_back(l); }
        }
    };
    for (int i = 0; i < half; i++) { near(i, 0, half, 33, 9, true); Link l; l.a = i; l.b = half + i; links.push_back(l); }
    for (int i = 0; i < half; i++) near(i, half, n, 22, 3, false);
    for (int i = half; i < n; i++) near(i, half, n, 30, 4, true);
    std::atomic<int> done{0};
    parallel((int)links.size(), workers, [&](int i, int w) {
        Link& l = links[i];
        l.m = matchFeatures(f[l.a], f[l.b]);
        verify(l, rays, prior[l.b] * transpose(prior[l.a]), 2.0 * px / std::min(lens[l.a >= half].fx, lens[l.b >= half].fx));
        done++;
        if (w == 0) tick(0.6 * done / links.size());
    });
    int good = 0; for (auto& l : links) good += l.ok;
    log.push_back(std::to_string(good) + " of " + std::to_string(links.size()) + " picture pairs match");

    std::vector<M3> R = prior;
    averageRotations(R, links);
    Set group(n);
    for (auto& l : links) if (l.ok) group.join(l.a, l.b);
    std::vector<int> size(n);
    for (int i = 0; i < n; i++) size[group.find(i)]++;
    int main = (int)(std::max_element(size.begin(), size.end()) - size.begin());

    Scene s;
    s.lens[0] = lens[0]; s.lens[1] = lens[1];
    for (int i = 0; i < n; i++) { Pose p; p.R = R[i]; p.C = R[i].row(2) * -distance; p.lens = i >= half; s.cams.push_back(p); s.placed.push_back(group.find(i) == main); }

    // Join matches across pictures into points
    std::vector<int> first(n + 1);
    for (int i = 0; i < n; i++) first[i + 1] = first[i] + f[i].size();
    Set same(first[n]);
    for (auto& l : links) if (l.ok && s.placed[l.a]) for (auto& m : l.m) same.join(first[l.a] + m.first, first[l.b] + m.second);
    std::vector<std::vector<std::pair<int, int>>> track(first[n]);
    for (int i = 0; i < n; i++) if (s.placed[i]) for (int k = 0; k < f[i].size(); k++) track[same.find(first[i] + k)].push_back({i, k});
    std::vector<std::vector<std::pair<int, int>>> all;
    for (auto& t : track) {
        if (t.size() < 2) continue;
        bool clash = false;  // one point can't be in two places of the same picture
        for (size_t i = 1; i < t.size(); i++) clash |= t[i].first == t[i - 1].first;
        if (!clash) all.push_back(std::move(t));
    }
    track.clear();
    std::sort(all.begin(), all.end(), [](auto& a, auto& b) { return a.size() > b.size(); });
    std::vector<int> seen(n), feature, start{0};
    const int MOST = 24000;
    std::vector<char> take(all.size());
    int count = 0;
    for (size_t i = 0; i < all.size(); i++) { bool poor = false; for (auto& o : all[i]) poor |= seen[o.first] < 500; if (poor) { take[i] = 1; count++; for (auto& o : all[i]) seen[o.first]++; } }
    for (size_t i = 0; i < all.size() && count < MOST; i++) if (!take[i] && all[i].size() >= 3) { take[i] = 1; count++; }
    for (size_t i = 0; i < all.size(); i++) if (take[i]) {
        for (auto& o : all[i]) { s.obs.push_back({o.first, (int)s.pts.size(), saved(f[o.first].x[o.second]), saved(f[o.first].y[o.second])}); feature.push_back(o.second); }
        s.pts.push_back({}); start.push_back((int)s.obs.size());
    }
    if (s.pts.size() < 200) throw Problem{"The pictures could not be fitted together. Usual reasons: too few pictures, blur, or an object and table without any pattern."};
    log.push_back(std::to_string(s.pts.size()) + " points in " + std::to_string(s.obs.size()) + " sightings");
    positions(s, rays, feature, start, distance, workers);
    tick(0.65);
    // First with a generous limit, then stricter
    double limits[3] = {24, 6, 3};
    for (int r = 0; r < 3; r++) {
        prune(s, limits[r] * px);
        if (s.pts.size() < 200) throw Problem{"The pictures don't agree on the shape of the scene. Blur or moving things are the usual reasons."};
        std::vector<int> c(n);
        for (auto& o : s.obs) c[o.cam]++;
        for (int i = 0; i < n; i++) if (c[i] < 30) s.placed[i] = 0;
        prune(s, limits[r] * px);
        adjust(s, {}, px, r == 2 ? 25 : 15, workers, [&](double p) { tick(0.65 + 0.1 * (r + p)); });
    }
    prune(s, 3 * px);
    return s;
}
}  // namespace s3d
