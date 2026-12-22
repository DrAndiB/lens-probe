#pragma once
#include "base.h"
namespace s3d {
/// The part of a picture around the object, already at the size that the stereo step needs.
struct Crop { int w = 0, h = 0; double x0 = 0, y0 = 0, scale = 1; std::vector<uint8_t> rgb; };  // saved pixel = (i + 0.5) / scale - 0.5 + x0
struct View { Pose pose; Lens lens; const Crop* crop = nullptr; };
/// Distance picture of a camera that stands at view a and is turned so that it shares its rows with view b.
struct Depth { int size = 0; double f = 0, cx = 0, cy = 0; M3 R; V3 C; std::vector<float> z; std::vector<uint8_t> rgb; double filled = 0; int steps = 0; };
Depth stereo(const View& a, const View& b, V3 centre, double radius, int size);
}
