#pragma once
#include "base.h"
#include "sift.h"
namespace s3d {
struct Obs { int cam, pt; double u, v; };          // point pt seen by camera cam at pixel u, v
struct Scene {
    std::vector<Pose> cams;                         // detail lens first, then the ultrawide in the same order
    std::vector<char> placed;
    std::vector<V3> pts;
    std::vector<Obs> obs;                           // sorted by point
    Lens lens[2];
    double error = 0;                               // typical distance between seen and expected, in pixels
};
struct Fit { bool focal = true, bend = false, centre = false; };

using Tick = std::function<void(double)>;           // progress 0..1, throws Stopped

/// Moves cameras, points and the chosen lens values until the pictures agree best (bundle adjustment).
void adjust(Scene& s, Fit fit, double px, int rounds, int workers, const Tick& tick);
/// Drops sightings that are further off than `limit` pixels and points that are left with too few.
void prune(Scene& s, double limit);

/**
 * Works out where all pictures were taken. `prior` is the rotation of every camera from the motion
 * sensors, `distance` the rough distance to the object, `px` the size of a searched pixel in saved pixels.
 */
Scene solvePoses(const std::vector<Features>& f, const Lens lens[2], const std::vector<M3>& prior,
                 double distance, double px, int workers, const Tick& tick, std::vector<std::string>& log);
/// How much the ultrawide is zoomed compared with its calibration (1 = not at all), or 0 if unknown.
double zoomOfWide(const std::vector<Features>& f, const Lens lens[2], int workers);
}
