#pragma once
#include "stereo.h"
namespace s3d {
struct Mesh { std::vector<float> pos, nrm; std::vector<uint8_t> rgb; std::vector<uint32_t> tri; int points() const { return (int)pos.size() / 3; } int triangles() const { return (int)tri.size() / 3; } };
/// A block of small cubes that collects how far each one lies in front of or behind the measured surfaces.
class Volume {
public:
    Volume(V3 centre, double radius, int across, const V3* normal, double offset);
    void add(const Depth& d, int workers);
    Mesh extract(int agree) const;
    double cube() const { return h; }
private:
    int n; double h, r; V3 o, c; bool table; V3 tn; double td;
    std::vector<float> dist; std::vector<uint8_t> weight; std::vector<uint16_t> col;
    size_t at(int x, int y, int z) const { return ((size_t)z * n + y) * n + x; }
};
void keepLargest(Mesh& m, double share);
void smooth(Mesh& m, int rounds);
void normals(Mesh& m);
/// Length of all open edges above `height` (z up).
double openEdges(const Mesh& m, double height);
/// Same mesh without holes, for 3D printing: a flat floor at height zero below gaps that reach down to `height`,
/// and a simple cover over all others.
Mesh closeUp(const Mesh& m, double height);
bool writeStl(const Mesh& m, const std::string& path);
bool writePly(const Mesh& m, const std::string& path);
}
