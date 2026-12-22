#pragma once
#include "base.h"
namespace s3d {
struct Features {
    std::vector<float> x, y;          // in pixels of the picture that was searched
    std::vector<uint8_t> desc;        // 128 per point
    int size() const { return (int)x.size(); }
};
/// Finds up to about `keep` points that can be recognised from other directions (SIFT, Lowe 2004).
Features findFeatures(const std::vector<float>& grey, int w, int h, int keep);
/// Pairs of points that are clearly each other's best match.
std::vector<std::pair<int, int>> matchFeatures(const Features& a, const Features& b);
}
