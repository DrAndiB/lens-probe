// Turns the pictures of one scan into a 3D model, on the phone. Plain C interface.
//
//   s3d_new -> s3d_features for every picture of both lenses -> s3d_solve
//           -> s3d_crop for every picture of the detail lens -> s3d_surface -> s3d_save
//
// s3d_features and s3d_crop may run on several threads at once, for different pictures.
#pragma once
#ifdef __cplusplus
extern "C" {
#endif
typedef struct s3d_job s3d_job;

enum { S3D_OK = 0, S3D_PROBLEM = 1, S3D_STOPPED = 2 };

/// Values of one lens, in this order: width height fx fy cx cy k1 k2 k3 p1 p2, position x y z (metres), rotation x y z w
enum { S3D_LENS = 18 };
typedef struct {
    double lens[2][S3D_LENS];   // detail lens, ultrawide; pixels of the saved pictures
    int shots;
    double ring;                // part of the short side that the circle on the screen covers
    double distance_mm;         // rough distance to the object, 0 if unknown
    int position_known;         // the distance between the two lenses can be trusted
    int straightened;           // the phone has already corrected the lens distortion
    int workers;                // processor cores to use
    int at_once;                // stereo pairs at the same time, about 250 MB each
    int size, partners, cubes;  // pixels across the object, stereo partners per picture, cubes across the object
} s3d_config;

/// `rotations`: x y z w per shot, device to world
s3d_job* s3d_new(const s3d_config* c, const double* rotations);
void s3d_free(s3d_job* j);
/// Appends every step to this file at once, so that it survives a crash. Call it before anything else.
void s3d_log(s3d_job* j, const char* path);
/// `pixels`: 1, 3 or 4 bytes per pixel, red first. The picture may be a reduced copy of the saved one.
int s3d_features(s3d_job* j, int lens, int shot, const unsigned char* pixels, int w, int h, int channels, int stride);
int s3d_solve(s3d_job* j);
/// 1 if the position of this picture is known and it is worth cropping
int s3d_placed(const s3d_job* j, int shot);
int s3d_crop(s3d_job* j, int shot, const unsigned char* pixels, int w, int h, int channels, int stride);
int s3d_surface(s3d_job* j);
int s3d_save(const s3d_job* j, const char* stl, const char* ply);

void s3d_cancel(s3d_job* j);
/// 0 to 1 within s3d_solve or s3d_surface
double s3d_progress(const s3d_job* j);
/// What was found, one line each, or the reason why it did not work
const char* s3d_text(const s3d_job* j);
/// length width height (mm), 1 if they are real millimetres, triangles, cube size, pictures placed, wide pictures placed, lens distance spread, pixels error, 1 if patchy
void s3d_numbers(const s3d_job* j, double out[11]);
/// Points as x y z nx ny nz (float) and r g b a (bytes), 28 bytes each, and triangle corners. Call with null to get the counts.
void s3d_mesh(const s3d_job* j, int* points, int* triangles, void* vertices, unsigned int* corners);
/// For tests: position of the camera of one picture (0 .. 2 * shots), in mm. 0 if it is not placed.
int s3d_camera(const s3d_job* j, int index, double out[3]);
#ifdef __cplusplus
}
#endif
