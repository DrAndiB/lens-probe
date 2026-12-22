#include "scan3d.h"
#include <chrono>
#include <cstdio>
#include <memory>
#include <mutex>
#include <unistd.h>
#ifdef __ANDROID__
#include <malloc.h>
#endif
#include "poses.h"
#include "surface.h"
using namespace s3d;

struct s3d_job {
    s3d_config c;
    Lens lens[2]; V3 at[2]; M3 turn[2];
    std::vector<M3> device;
    std::vector<Features> features; double px = 1;
    Scene scene; double scale = 1; bool real = false;
    V3 centre, tableN; double radius = 0, tableD = 0; bool table = false;
    std::vector<Crop> crops;
    Mesh mesh; double dims[3] = {}, cube = 0, spread = 0; int placed = 0, placedWide = 0; bool patchy = false;
    std::vector<std::string> notes; std::string text;
    std::atomic<bool> stop{false}; std::atomic<double> progress{0};
    std::string logFile; std::mutex logGuard; std::chrono::steady_clock::time_point began = std::chrono::steady_clock::now();
    /// One line in the log, with the time and the memory at that moment
    void say(const std::string& what) {
        if (logFile.empty()) return;
        std::lock_guard<std::mutex> l(logGuard);
        long pages = 0, dummy = 0, left = 0; char line[200];
        if (FILE* f = fopen("/proc/self/statm", "r")) { if (fscanf(f, "%ld %ld", &dummy, &pages) != 2) pages = 0; fclose(f); }
        if (FILE* f = fopen("/proc/meminfo", "r")) { while (fgets(line, sizeof line, f)) if (sscanf(line, "MemAvailable: %ld", &left) == 1) break; fclose(f); }
        if (FILE* f = fopen(logFile.c_str(), "a")) {
            fprintf(f, "%6.1f s  %s  [app %ld MB, free %ld MB]\n", std::chrono::duration<double>(std::chrono::steady_clock::now() - began).count(), what.c_str(), (long)(pages * (sysconf(_SC_PAGESIZE) / 1024.) / 1024), left / 1024);
            fclose(f);
        }
    }
    /// Gives memory that is no longer used back to the phone
    static void tidy() {
#if defined(__ANDROID__) && defined(M_PURGE)
        mallopt(M_PURGE, 0);
#endif
    }
    int workers() const { return std::max(1, c.workers); }
    void tick(double p) { progress = p; if (stop) throw Stopped{}; }
    View view(int i) const { return {scene.cams[i], scene.lens[0], &crops[i]}; }
};

static std::string f(const char* fmt, double a, double b = 0, double c = 0) { char s[400]; snprintf(s, sizeof s, fmt, a, b, c); return s; }

template <class F> static int guarded(s3d_job* j, F run) {
    try { run(); return S3D_OK; }
    catch (Stopped&) { j->say("stopped"); return S3D_STOPPED; }
    catch (Problem& p) { j->say("PROBLEM: " + p.text); j->text = p.text; return S3D_PROBLEM; }
    catch (std::bad_alloc&) { j->text = "Not enough memory. Close other apps and try again, or use the PC."; return S3D_PROBLEM; }
    catch (std::exception& e) { j->text = std::string("Internal error: ") + e.what(); return S3D_PROBLEM; }
}

s3d_job* s3d_new(const s3d_config* c, const double* q) {
    auto* j = new s3d_job();
    j->c = *c;
    for (int l = 0; l < 2; l++) {
        const double* v = c->lens[l]; Lens& o = j->lens[l];
        o.w = (int)v[0]; o.h = (int)v[1]; o.fx = v[2]; o.fy = v[3]; o.cx = v[4]; o.cy = v[5];
        if (!c->straightened) { for (int i = 0; i < 3; i++) o.k[i] = v[6 + i]; o.p[0] = v[9]; o.p[1] = v[10]; }
        j->at[l] = {v[11], v[12], v[13]};
        j->turn[l] = fromQuat(v + 14);
    }
    for (int i = 0; i < c->shots; i++) j->device.push_back(fromQuat(q + 4 * i));
    j->features.resize(2 * c->shots);
    j->crops.resize(c->shots);
    return j;
}
void s3d_free(s3d_job* j) { delete j; s3d_job::tidy(); }
void s3d_log(s3d_job* j, const char* path) { j->logFile = path; }

int s3d_features(s3d_job* j, int lens, int shot, const unsigned char* p, int w, int h, int ch, int stride) {
    return guarded(j, [&] {
        if (j->stop) throw Stopped{};
        std::vector<float> g((size_t)w * h);
        for (int y = 0; y < h; y++) { const uint8_t* s = p + (size_t)y * stride; float* o = &g[(size_t)y * w]; for (int x = 0; x < w; x++) o[x] = ch == 1 ? s[x] : 0.299f * s[x * ch] + 0.587f * s[x * ch + 1] + 0.114f * s[x * ch + 2]; }
        j->features[lens * j->c.shots + shot] = findFeatures(g, w, h, lens == 0 ? 4000 : 3000);
        if (lens == 0) j->px = (double)j->lens[0].w / w;
        j->say(f("points: lens %.0f picture %.0f has ", lens, shot) + std::to_string(j->features[lens * j->c.shots + shot].size()));
    });
}

// ---------------------------------------------------------------- Object and table

static void sphere(s3d_job* j) {
    double A[9] = {}; V3 b; std::vector<double> r; std::vector<int> use;
    for (int i = 0; i < j->c.shots; i++) if (j->scene.placed[i]) use.push_back(i);
    for (int i : use) { const Pose& p = j->scene.cams[i]; V3 a = p.R.row(2); for (int x = 0; x < 3; x++) for (int y = 0; y < 3; y++) A[x * 3 + y] += (x == y) - a[x] * a[y]; b = b + p.C - a * dot(a, p.C); }
    double I[9];
    if (!invSym(A, I)) throw Problem{"All pictures were taken from the same direction."};
    j->centre = {I[0] * b.x + I[1] * b.y + I[2] * b.z, I[3] * b.x + I[4] * b.y + I[5] * b.z, I[6] * b.x + I[7] * b.y + I[8] * b.z};
    for (int i : use) { const Pose& p = j->scene.cams[i]; r.push_back(dot(p.R.row(2), j->centre - p.C) * j->c.ring * std::min(j->lens[0].w, j->lens[0].h) / 2 / j->scene.lens[0].fx); }
    j->radius = median(r) * 1.12;
}

static std::vector<V3> firmPoints(const s3d_job* j) {
    std::vector<int> c(j->scene.pts.size()); for (auto& o : j->scene.obs) c[o.pt]++;
    std::vector<V3> p; for (size_t i = 0; i < c.size(); i++) if (c[i] >= 3) p.push_back(j->scene.pts[i]);
    return p;
}

static void findTable(s3d_job* j) {
    std::vector<V3> p, cams;
    for (V3 v : firmPoints(j)) if (norm(v - j->centre) < j->radius * 3) p.push_back(v);
    for (int i = 0; i < j->c.shots; i++) if (j->scene.placed[i]) cams.push_back(j->scene.cams[i].C);
    // Which way is up, from the motion sensors
    V3 up; for (int i = 0; i < j->c.shots; i++) if (j->scene.placed[i]) up = up + transpose(j->scene.cams[i].R) * (j->turn[0] * (transpose(j->device[i]) * V3{0, 0, 1}));
    up = unit(up);
    if (p.size() < 100) return;
    Random rnd(7);
    const double thick = j->radius * 0.012;
    int best = 0;
    for (int it = 0; it < 4000; it++) {
        V3 a = p[rnd.below((int)p.size())], b = p[rnd.below((int)p.size())], c = p[rnd.below((int)p.size())], n = cross(b - a, c - a);
        if (norm(n) < 1e-9 * j->radius * j->radius) continue;
        n = unit(n); if (dot(n, up) < 0) n = n * -1;
        // A table is level, has every camera above it and lies below the middle of the object
        if (dot(n, up) < 0.94) continue;
        double d = -dot(n, a);
        if (dot(j->centre, n) + d < -0.1 * j->radius) continue;
        int in = 0; for (V3 v : p) in += std::abs(dot(v, n) + d) < thick;
        if (in <= best) continue;
        bool above = true; for (V3 v : cams) above &= dot(v, n) + d > 0;
        if (above) { best = in; j->tableN = n; j->tableD = d; }
    }
    if (best < std::max(60., 0.12 * p.size())) return;
    for (int it = 0; it < 5; it++) {  // least squares through all points of the table
        V3 m; int c = 0; std::vector<V3> in;
        for (V3 v : p) if (std::abs(dot(v, j->tableN) + j->tableD) < thick) { in.push_back(v); m = m + v; c++; }
        m = m * (1. / c);
        V3 x = unit(cross(j->tableN, std::abs(j->tableN.x) < 0.7 ? V3{1, 0, 0} : V3{0, 1, 0})), y = cross(j->tableN, x);
        double xx = 0, xy = 0, yy = 0, xz = 0, yz = 0;
        for (V3 v : in) { V3 q = v - m; double a = dot(q, x), b = dot(q, y), e = dot(q, j->tableN); xx += a * a; xy += a * b; yy += b * b; xz += a * e; yz += b * e; }
        double det = xx * yy - xy * xy; if (std::abs(det) < 1e-12) break;
        double a = (xz * yy - yz * xy) / det, b = (yz * xx - xz * xy) / det;
        j->tableN = unit(j->tableN - x * a - y * b); j->tableD = -dot(j->tableN, m);
    }
    j->table = true;
}

/// The circle on the screen is only an upper limit. Take the object's own size from the points above the table.
static void tighten(s3d_job* j) {
    std::vector<V3> p;
    for (V3 v : firmPoints(j)) if (norm(v - j->centre) < j->radius && dot(v, j->tableN) + j->tableD > j->radius * 0.02) p.push_back(v);
    if (p.size() < 60) return;
    std::vector<int> g(p.size()); for (size_t i = 0; i < g.size(); i++) g[i] = (int)i;
    auto find = [&](int i) { while (g[i] != i) i = g[i] = g[g[i]]; return i; };
    double near = j->radius * 0.12;
    for (size_t a = 0; a < p.size(); a++) for (size_t b = 0; b < a; b++) if (norm(p[a] - p[b]) < near) g[find((int)a)] = find((int)b);
    std::vector<int> c(p.size()); for (size_t i = 0; i < p.size(); i++) c[find((int)i)]++;
    int main = (int)(std::max_element(c.begin(), c.end()) - c.begin());
    std::vector<V3> q; for (size_t i = 0; i < p.size(); i++) if (find((int)i) == main) q.push_back(p[i]);
    if (q.size() < 30) return;
    V3 mid; size_t cut = q.size() / 200;
    for (int e = 0; e < 3; e++) { std::vector<double> v; for (V3 a : q) v.push_back(a[e]); std::sort(v.begin(), v.end()); mid[e] = (v[cut] + v[v.size() - 1 - cut]) / 2; }
    std::vector<double> r; for (V3 a : q) r.push_back(norm(a - mid)); std::sort(r.begin(), r.end());
    double reach = std::max(r[r.size() - 1 - cut], dot(mid, j->tableN) + j->tableD) * 1.25;
    if (reach < j->radius) { j->centre = mid; j->radius = reach; }
}

int s3d_solve(s3d_job* j) {
    return guarded(j, [&] {
        const int n = j->c.shots, W = j->workers();
        j->progress = 0;
        Lens lens[2] = {j->lens[0], j->lens[1]};
        s3d_job::tidy();
        j->say(f("solve: %.0f pictures, %.0f cores", n, W));
        double zoom = zoomOfWide(j->features, lens, W);
        j->say(f("ultrawide zoom %.3f", zoom));
        if (zoom > 0 && std::abs(zoom - 1) > 0.12) {
            // A crop around the middle zooms the picture. The distortion counts in angles and stays the same.
            Lens& l = lens[1]; double mx = l.w / 2., my = l.h / 2.;
            l.fx *= zoom; l.fy *= zoom; l.cx = (l.cx - mx) * zoom + mx; l.cy = (l.cy - my) * zoom + my;
            j->notes.push_back(f("The phone zooms the ultrawide %.2fx compared with its calibration. Corrected.", zoom));
        }
        std::vector<M3> prior;
        for (int l = 0; l < 2; l++) for (int i = 0; i < n; i++) prior.push_back(j->turn[l] * transpose(j->device[i]));
        double distance = j->c.distance_mm > 50 ? j->c.distance_mm : 300;
        std::vector<std::string> log;
        Scene s = solvePoses(j->features, lens, prior, distance, j->px, W, [&](double p) { j->tick(0.8 * p); }, log);
        for (auto& t : log) j->say(t);
        j->say(f("positions: error %.3f px, %.0f points, %.0f sightings", s.error, (double)s.pts.size(), (double)s.obs.size()));
        for (int i = 0; i < 2 * n; i++) (i < n ? j->placed : j->placedWide) += s.placed[i];
        if (j->placed < 8) throw Problem{f("Only %.0f of %.0f pictures could be placed. More pattern around the object or more pictures would help.", j->placed, n)};

        // Try the phone's own calibration first and let go of it only if the pictures clearly disagree
        auto fit = [&](Fit how, double from) { Scene t = s; adjust(t, how, j->px, 25, W, [&](double p) { j->tick(from + 0.06 * p); }); return t; };
        bool calibrated = !j->c.straightened && (lens[0].k[0] != 0 || lens[0].k[1] != 0);
        Scene open = fit({true, true, false}, 0.8);
        if (!calibrated) { s = std::move(open); j->notes.push_back("Lens distortion was measured from the pictures."); }
        else {
            Scene moved = fit({true, false, true}, 0.86);
            if (moved.error < std::min(s.error, open.error) * 0.95) { j->notes.push_back(f("The optical centre is not where the phone says (%.2f instead of %.2f pixels). Refitted.", moved.error, s.error)); s = std::move(moved); }
            else if (s.error < open.error * 1.05) j->notes.push_back(f("The phone's lens calibration fits the pictures (%.2f pixels, %.2f when measured freely).", s.error, open.error));
            else { j->notes.push_back(f("The phone's lens calibration does NOT fit the pictures (%.2f pixels, %.2f when measured freely). Used the measured one.", s.error, open.error)); s = std::move(open); }
        }
        j->notes.insert(j->notes.begin(), f("%.0f of %.0f pictures of the detail lens fitted together, ", j->placed, n) + f("%.0f of the ultrawide. Typical error %.2f pixels.", j->placedWide, s.error));
        j->tick(0.94);

        // Real size from the known distance between the two lenses
        std::vector<double> d;
        for (int i = 0; i < n; i++) if (s.placed[i] && s.placed[n + i]) d.push_back(norm(s.cams[i].C - s.cams[n + i].C));
        if (d.size() >= 5) {
            double m = median(d); std::vector<double> e; for (double x : d) e.push_back(std::abs(x - m));
            j->spread = 1.4826 * median(e) / m;
            j->notes.push_back(f("Distance between the lenses varies by %.1f %% over %.0f pictures", j->spread * 100, (double)d.size()) + (j->spread < 0.05 ? " (steady, so they fire together)." : " (NOT steady: they may not fire together, so don't trust the size)."));
            double known = norm(j->at[0] - j->at[1]) * 1000;
            if (j->c.position_known && known > 1) { j->scale = known / m; j->real = true; }
        }
        if (!j->real) j->notes.push_back("NO REAL SIZE: the distance between the lenses is not known.");
        for (auto& c : s.cams) c.C = c.C * j->scale;
        for (auto& p : s.pts) p = p * j->scale;
        j->scene = std::move(s);
        j->features.clear(); j->features.shrink_to_fit();
        for (auto& t : j->notes) j->say(t);
        sphere(j);
        findTable(j);
        j->say(f("circle radius %.1f, table %.0f", j->radius, j->table));
        if (j->table) tighten(j); else j->notes.push_back("No table was found, so its surface may still be part of the model.");
        { std::vector<double> d; for (int i = 0; i < n; i++) if (j->scene.placed[i]) d.push_back(norm(j->scene.cams[i].C - j->centre)); std::sort(d.begin(), d.end()); j->say(f("object radius %.1f, ", j->radius) + f("camera distance %.1f to %.1f to %.1f", d[0], d[d.size() / 2], d.back())); }
        j->tick(1);
    });
}

int s3d_placed(const s3d_job* j, int shot) { return shot < (int)j->scene.placed.size() && j->scene.placed[shot]; }

int s3d_crop(s3d_job* j, int shot, const unsigned char* p, int w, int h, int ch, int stride) {
    return guarded(j, [&] {
        if (j->stop) throw Stopped{};
        const Pose& c = j->scene.cams[shot]; const Lens& l = j->scene.lens[0];
        V3 q = c.R * (j->centre - c.C);
        double u, v, in = (double)j->lens[0].w / w;  // size of a given pixel in saved ones
        l.toPixel(q.x / q.z, q.y / q.z, u, v);
        double reach = l.fx * j->radius / (q.z - j->radius) * 1.06 + 4 * in;
        double want = std::min(1.0, j->c.size / 2.0 / (j->radius / q.z) * 0.94 * 1.1 / l.fx) * in;  // output pixels per given pixel
        want = std::min(want, 1.0);
        int x0 = std::max(0, (int)((u - reach) / in)), y0 = std::max(0, (int)((v - reach) / in)), x1 = std::min(w, (int)((u + reach) / in) + 1), y1 = std::min(h, (int)((v + reach) / in) + 1);
        if (x1 - x0 < 40 || y1 - y0 < 40) return;
        Crop o; o.w = (int)((x1 - x0) * want); o.h = (int)((y1 - y0) * want);

        o.x0 = x0 * in; o.y0 = y0 * in; o.scale = want / in;
        // Average all given pixels that fall into one output pixel, first along rows, then along columns
        struct Part { int from; std::vector<float> k; };
        auto parts = [&](int n, int limit) { std::vector<Part> r(n); for (int i = 0; i < n; i++) { double a = i / want, b = (i + 1) / want; int s = (int)a; r[i].from = s; for (int k = s; k < std::min(limit, (int)std::ceil(b)); k++) r[i].k.push_back((float)((std::min(b, k + 1.) - std::max(a, (double)k)) * want)); } return r; };
        auto px = parts(o.w, x1 - x0), py = parts(o.h, y1 - y0);
        std::vector<float> t((size_t)o.w * (y1 - y0) * 3);
        for (int y = y0; y < y1; y++) { const uint8_t* s = p + (size_t)y * stride; float* d = &t[(size_t)(y - y0) * o.w * 3]; for (int x = 0; x < o.w; x++) for (size_t k = 0; k < px[x].k.size(); k++) for (int e = 0; e < 3; e++) d[x * 3 + e] += px[x].k[k] * s[(size_t)(x0 + px[x].from + k) * ch + (ch < 3 ? 0 : e)]; }
        o.rgb.resize((size_t)o.w * o.h * 3);
        std::vector<float> row(o.w * 3);
        for (int y = 0; y < o.h; y++) { std::fill(row.begin(), row.end(), 0.f); for (size_t k = 0; k < py[y].k.size(); k++) { const float* s = &t[(size_t)(py[y].from + k) * o.w * 3]; for (int x = 0; x < o.w * 3; x++) row[x] += py[y].k[k] * s[x]; } for (int x = 0; x < o.w * 3; x++) o.rgb[(size_t)y * o.w * 3 + x] = (uint8_t)std::clamp(row[x] + 0.5f, 0.f, 255.f); }
        j->crops[shot] = std::move(o);
    });
}

/// Neighbours at a good stereo angle, spread over different directions
static std::vector<int> partners(const s3d_job* j, int i) {
    struct Cand { double off; int k; V3 side; }; std::vector<Cand> c;
    const auto& cams = j->scene.cams;
    for (int k = 0; k < j->c.shots; k++) if (k != i && !j->crops[k].rgb.empty()) {
        double a = std::acos(std::clamp(dot(cams[k].R.row(2), cams[i].R.row(2)), -1., 1.)) * 180 / M_PI;
        if (a >= 6 && a <= 24) c.push_back({std::abs(a - 13), k, unit(cams[k].C - cams[i].C)});
    }
    std::sort(c.begin(), c.end(), [](const Cand& a, const Cand& b) { return a.off < b.off; });
    std::vector<int> out; std::vector<V3> sides;
    for (auto& x : c) { bool fresh = true; for (V3 s : sides) fresh &= dot(s, x.side) < 0.8; if (fresh) { out.push_back(x.k); sides.push_back(x.side); } if ((int)out.size() == j->c.partners) break; }
    return out;
}

int s3d_surface(s3d_job* j) {
    return guarded(j, [&] {
        j->progress = 0;
        std::vector<std::pair<int, int>> todo;
        for (int i = 0; i < j->c.shots; i++) if (!j->crops[i].rgb.empty()) for (int k : partners(j, i)) todo.push_back({i, k});
        auto volume = std::make_unique<Volume>(j->centre, j->radius, j->c.cubes, j->table ? &j->tableN : nullptr, j->tableD);
        j->say(f("surface: %.0f pairs, %.0f at a time", (double)todo.size(), std::max(1, std::min(j->workers(), j->c.at_once))));
        // Every pair needs around 100 MB, so run only some of them at a time
        const int W = j->workers(), at = std::max(1, std::min(W, j->c.at_once));
        int used = 0;
        for (size_t s = 0; s < todo.size(); s += at) {
            std::vector<Depth> d(std::min((size_t)at, todo.size() - s));
            parallel((int)d.size(), at, [&](int i, int) { if (!j->stop) d[i] = stereo(j->view(todo[s + i].first), j->view(todo[s + i].second), j->centre, j->radius, j->c.size); });
            j->tick(0.9 * s / todo.size());
            for (auto& x : d) if (x.filled > 0.02) { volume->add(x, W); used++; }
            { int steps = 0; double full = 0; for (auto& x : d) { steps = std::max(steps, x.steps); full += x.filled / d.size(); } j->say(f("pairs from %.0f: up to %.0f steps, ", (double)s, steps) + f("%.0f %% filled", full * 100)); }
        }
        if (!used) throw Problem{"No depth could be measured. The pictures are probably too far apart or the object has no pattern."};
        j->crops.clear();
        j->tick(0.9);
        j->say(f("depth finished, %.0f pairs used", used));
        Mesh m = volume->extract(3);
        j->say(f("surface: %.0f points", m.points()));
        j->cube = volume->cube();
        volume.reset();
        // Table at height zero, z up
        V3 z = j->table ? j->tableN : V3{0, 0, 1}, x = unit(cross(std::abs(z.y) < 0.9 ? V3{0, 1, 0} : V3{1, 0, 0}, z));
        M3 up = rows(x, cross(z, x), z);
        V3 foot = j->table ? j->centre - z * (dot(j->centre, z) + j->tableD) : j->centre;
        double low = j->table ? std::max(j->cube * 2.5, j->radius * 0.012) : -1e9;
        std::vector<char> ok(m.points());
        for (int i = 0; i < m.points(); i++) { float* p = &m.pos[i * 3]; V3 w{p[0], p[1], p[2]}; ok[i] = norm(w - j->centre) < j->radius; w = up * (w - foot); ok[i] &= w.z > low; for (int e = 0; e < 3; e++) p[e] = (float)w[e]; }
        std::vector<uint32_t> keep;
        for (size_t t = 0; t < m.tri.size(); t += 3) if (ok[m.tri[t]] && ok[m.tri[t + 1]] && ok[m.tri[t + 2]]) keep.insert(keep.end(), &m.tri[t], &m.tri[t] + 3);
        m.tri.swap(keep);
        if (m.tri.empty()) throw Problem{"Nothing was left of the object after removing the table."};
        keepLargest(m, 0.05);
        smooth(m, 8);
        normals(m);
        j->tick(0.97);
        j->patchy = openEdges(m, j->table ? j->radius * 0.08 : -1e9) / (2 * M_PI * j->radius) > 2.5;
        if (j->patchy) j->notes.push_back("PATCHY SURFACE: large parts have too little pattern to measure. A matt spray, some chalk dust or more light helps.");
        // Smallest upright box around the object
        double best = 1e300; float zMax = -1e9f, zMin = 1e9f;
        for (int i = 0; i < m.points(); i++) { zMax = std::max(zMax, m.pos[i * 3 + 2]); zMin = std::min(zMin, m.pos[i * 3 + 2]); }
        for (int a = 0; a < 180; a++) {
            float c = (float)std::cos(a * M_PI / 360), s = (float)std::sin(a * M_PI / 360), x0 = 1e9f, x1 = -1e9f, y0 = 1e9f, y1 = -1e9f;
            for (int i = 0; i < m.points(); i += 3) { float X = m.pos[i * 3], Y = m.pos[i * 3 + 1], u = c * X + s * Y, v = c * Y - s * X; x0 = std::min(x0, u); x1 = std::max(x1, u); y0 = std::min(y0, v); y1 = std::max(y1, v); }
            double l = x1 - x0, w = y1 - y0;
            if (l * w < best) { best = l * w; j->dims[0] = std::max(l, w); j->dims[1] = std::min(l, w); }
        }
        j->dims[2] = j->table ? zMax : zMax - zMin;
        j->notes.push_back(f("Surface from %.0f stereo pairs.", used));
        j->mesh = std::move(m);
        j->say(f("model: %.1f x %.1f x %.1f", j->dims[0], j->dims[1], j->dims[2]));
        j->tick(1);
    });
}

int s3d_save(const s3d_job* j, const char* stl, const char* ply) { return (!stl || writeStl(closeUp(j->mesh, j->table ? j->radius * 0.08 : -1e9), stl)) && (!ply || writePly(j->mesh, ply)) ? S3D_OK : S3D_PROBLEM; }
void s3d_cancel(s3d_job* j) { j->stop = true; }
double s3d_progress(const s3d_job* j) { return j->progress; }
const char* s3d_text(const s3d_job* cj) {
    auto* j = const_cast<s3d_job*>(cj);
    if (j->text.empty() || !j->mesh.tri.empty()) { j->text.clear(); for (auto& n : j->notes) j->text += (j->text.empty() ? "" : "\n") + n; }
    return j->text.c_str();
}
void s3d_numbers(const s3d_job* j, double o[11]) {
    for (int i = 0; i < 3; i++) o[i] = j->dims[i];
    o[3] = j->real; o[4] = j->mesh.triangles(); o[5] = j->cube; o[6] = j->placed; o[7] = j->placedWide; o[8] = j->spread; o[9] = j->scene.error; o[10] = j->patchy;
}
void s3d_mesh(const s3d_job* j, int* points, int* triangles, void* vertices, unsigned int* corners) {
    const Mesh& m = j->mesh;
    if (points) *points = m.points();
    if (triangles) *triangles = m.triangles();
    if (vertices) for (int i = 0; i < m.points(); i++) { char* p = (char*)vertices + (size_t)i * 28; std::memcpy(p, &m.pos[i * 3], 12); std::memcpy(p + 12, &m.nrm[i * 3], 12); std::memcpy(p + 24, &m.rgb[i * 3], 3); p[27] = (char)255; }
    if (corners) std::copy(m.tri.begin(), m.tri.end(), corners);
}
int s3d_camera(const s3d_job* j, int i, double o[3]) { if (!j->scene.placed[i]) return 0; for (int e = 0; e < 3; e++) o[e] = j->scene.cams[i].C[e]; return 1; }
