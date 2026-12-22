// Hands the calls of Native.kt on to core/scan3d.h.
#include <android/bitmap.h>
#include <jni.h>

#include <vector>

#include "scan3d.h"

#define JOB(h) reinterpret_cast<s3d_job*>(h)

static int withPixels(JNIEnv* env, jobject bitmap, int (*use)(s3d_job*, int, int, const unsigned char*, int, int, int, int), s3d_job* j, int a, int b) {
    AndroidBitmapInfo i;
    void* p = nullptr;
    if (AndroidBitmap_getInfo(env, bitmap, &i) != 0 || i.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return S3D_PROBLEM;
    if (AndroidBitmap_lockPixels(env, bitmap, &p) != 0) return S3D_PROBLEM;
    int r = use(j, a, b, static_cast<const unsigned char*>(p), (int)i.width, (int)i.height, 4, (int)i.stride);
    AndroidBitmap_unlockPixels(env, bitmap);
    return r;
}

extern "C" {

JNIEXPORT jlong JNICALL Java_lu_andreasbraun_objectscan_Native_create(
    JNIEnv* env, jobject, jdoubleArray lens, jint shots, jdoubleArray rotations, jdouble ring, jdouble distance, jboolean known, jboolean straight,
    jint workers, jint atOnce, jint size, jint partners, jint cubes) {
    if (env->GetArrayLength(lens) != 2 * S3D_LENS || env->GetArrayLength(rotations) != 4 * shots) return 0;
    s3d_config c{};
    env->GetDoubleArrayRegion(lens, 0, 2 * S3D_LENS, &c.lens[0][0]);
    std::vector<double> q(4 * shots);
    env->GetDoubleArrayRegion(rotations, 0, 4 * shots, q.data());
    c.shots = shots; c.ring = ring; c.distance_mm = distance; c.position_known = known; c.straightened = straight;
    c.workers = workers; c.at_once = atOnce; c.size = size; c.partners = partners; c.cubes = cubes;
    return reinterpret_cast<jlong>(s3d_new(&c, q.data()));
}
JNIEXPORT void JNICALL Java_lu_andreasbraun_objectscan_Native_free(JNIEnv*, jobject, jlong h) { s3d_free(JOB(h)); }
JNIEXPORT void JNICALL Java_lu_andreasbraun_objectscan_Native_log(JNIEnv* env, jobject, jlong h, jstring path) {
    const char* p = env->GetStringUTFChars(path, nullptr);
    s3d_log(JOB(h), p);
    env->ReleaseStringUTFChars(path, p);
}
JNIEXPORT void JNICALL Java_lu_andreasbraun_objectscan_Native_cancel(JNIEnv*, jobject, jlong h) { s3d_cancel(JOB(h)); }
JNIEXPORT jdouble JNICALL Java_lu_andreasbraun_objectscan_Native_progress(JNIEnv*, jobject, jlong h) { return s3d_progress(JOB(h)); }
JNIEXPORT jstring JNICALL Java_lu_andreasbraun_objectscan_Native_text(JNIEnv* env, jobject, jlong h) { return env->NewStringUTF(s3d_text(JOB(h))); }
JNIEXPORT jint JNICALL Java_lu_andreasbraun_objectscan_Native_features(JNIEnv* env, jobject, jlong h, jint lens, jint shot, jobject bitmap) { return withPixels(env, bitmap, s3d_features, JOB(h), lens, shot); }
JNIEXPORT jint JNICALL Java_lu_andreasbraun_objectscan_Native_solve(JNIEnv*, jobject, jlong h) { return s3d_solve(JOB(h)); }
JNIEXPORT jboolean JNICALL Java_lu_andreasbraun_objectscan_Native_placed(JNIEnv*, jobject, jlong h, jint shot) { return (jboolean)s3d_placed(JOB(h), shot); }
JNIEXPORT jint JNICALL Java_lu_andreasbraun_objectscan_Native_crop(JNIEnv* env, jobject, jlong h, jint shot, jobject bitmap) {
    return withPixels(env, bitmap, [](s3d_job* j, int s, int, const unsigned char* p, int w, int ht, int ch, int stride) { return s3d_crop(j, s, p, w, ht, ch, stride); }, JOB(h), shot, 0);
}
JNIEXPORT jint JNICALL Java_lu_andreasbraun_objectscan_Native_surface(JNIEnv*, jobject, jlong h) { return s3d_surface(JOB(h)); }
JNIEXPORT jint JNICALL Java_lu_andreasbraun_objectscan_Native_save(JNIEnv* env, jobject, jlong h, jstring stl, jstring ply) {
    const char* a = env->GetStringUTFChars(stl, nullptr);
    const char* b = env->GetStringUTFChars(ply, nullptr);
    int r = s3d_save(JOB(h), a, b);
    env->ReleaseStringUTFChars(stl, a);
    env->ReleaseStringUTFChars(ply, b);
    return r;
}
JNIEXPORT jdoubleArray JNICALL Java_lu_andreasbraun_objectscan_Native_numbers(JNIEnv* env, jobject, jlong h) {
    double v[11];
    s3d_numbers(JOB(h), v);
    jdoubleArray a = env->NewDoubleArray(11);
    if (a) env->SetDoubleArrayRegion(a, 0, 11, v);
    return a;
}
}
