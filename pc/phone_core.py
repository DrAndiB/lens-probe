"""Runs the phone's own processing (core/) on a PC, to test it.

    python phone_core.py scan.zip out-folder [--reduce 2] [--truth true.npz]

Needs g++. Uses the same C++ code as the app, so results match what the phone would make.
"""
import argparse
import ctypes as C
import json
import resource
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import cv2
import numpy as np

from scan3d import unpack

HERE = Path(__file__).resolve().parent.parent / "core"


class Config(C.Structure):
    _fields_ = [("lens", C.c_double * 18 * 2), ("shots", C.c_int), ("ring", C.c_double), ("distance_mm", C.c_double), ("position_known", C.c_int),
                ("straightened", C.c_int), ("workers", C.c_int), ("at_once", C.c_int), ("size", C.c_int), ("partners", C.c_int), ("cubes", C.c_int)]


def build():
    so = Path("/tmp/libscan3d.so")
    src = [str(HERE / n) for n in ("sift.cpp", "poses.cpp", "stereo.cpp", "surface.cpp", "scan3d.cpp")]
    subprocess.run(["g++", "-O3", "-march=native", "-std=c++17", "-shared", "-fPIC", "-pthread", "-o", str(so), *src], check=True)
    lib = C.CDLL(str(so))
    lib.s3d_new.restype = C.c_void_p
    lib.s3d_text.restype = C.c_char_p
    lib.s3d_progress.restype = C.c_double
    for n in ("s3d_free", "s3d_solve", "s3d_text", "s3d_surface", "s3d_progress", "s3d_cancel"):
        getattr(lib, n).argtypes = [C.c_void_p]
    lib.s3d_features.argtypes = [C.c_void_p, C.c_int, C.c_int, C.c_void_p, C.c_int, C.c_int, C.c_int, C.c_int]
    lib.s3d_crop.argtypes = [C.c_void_p, C.c_int, C.c_void_p, C.c_int, C.c_int, C.c_int, C.c_int]
    lib.s3d_placed.argtypes = [C.c_void_p, C.c_int]
    lib.s3d_save.argtypes = [C.c_void_p, C.c_char_p, C.c_char_p]
    lib.s3d_numbers.argtypes = [C.c_void_p, C.c_void_p]
    lib.s3d_camera.argtypes = [C.c_void_p, C.c_int, C.c_void_p]
    return lib


def main():
    p = argparse.ArgumentParser()
    p.add_argument("scan", type=Path)
    p.add_argument("out", type=Path)
    p.add_argument("--reduce", type=int, default=1, help="shrink the pictures by this factor before searching them, as the app does with 2")
    p.add_argument("--drift", type=float, default=0, help="degrees that the simulated motion sensor drifts during the scan")
    p.add_argument("--truth", type=Path, help="true camera positions from the simulator")
    p.add_argument("--size", type=int, default=700)
    p.add_argument("--partners", type=int, default=3)
    p.add_argument("--cubes", type=int, default=260)
    a = p.parse_args()
    a.out.mkdir(parents=True, exist_ok=True)
    lib = build()
    root = unpack(a.scan, a.out)
    scan = json.loads((root / "scan.json").read_text())
    shots = scan["shots"]
    c = Config(shots=len(shots), ring=scan["ring_fraction"], position_known=scan["baseline_known"], straightened=scan["lock"]["distortion_correction"] == "on",
               workers=2, at_once=2, size=a.size, partners=a.partners, cubes=a.cubes, distance_mm=1000 / (scan["lock"]["focus_diopters"] or 3.3))
    for i, k in enumerate(("detail", "wide")):
        l = scan[k]
        sx, sy = l["width"] / l["intrinsics_grid"][0], l["height"] / l["intrinsics_grid"][1]
        v = l["intrinsics"]
        for q, x in enumerate([l["width"], l["height"], v[0] * sx, v[1] * sy, v[2] * sx, v[3] * sy, *l["distortion"], *l["position_m"], *l["rotation_xyzw"]]):
            c.lens[i][q] = x
    rot = np.array([s["rotation_xyzw"] for s in shots], np.float64)
    if a.drift:
        # What motion sensors really do: the heading creeps away, and every value is a little off
        rnd = np.random.default_rng(5)
        for i, q in enumerate(rot):
            yaw = np.radians(a.drift) * i / len(rot)
            n = rnd.normal(0, np.radians(0.8), 3) / 2
            x1, y1, z1, w1 = n[0], n[1], np.sin(yaw / 2) + n[2], np.cos(yaw / 2)
            x2, y2, z2, w2 = q
            r = np.array([w1 * x2 + x1 * w2 + y1 * z2 - z1 * y2, w1 * y2 - x1 * z2 + y1 * w2 + z1 * x2, w1 * z2 + x1 * y2 - y1 * x2 + z1 * w2, w1 * w2 - x1 * x2 - y1 * y2 - z1 * z2])
            rot[i] = r / np.linalg.norm(r)
        c.distance_mm *= 0.7
    lib.s3d_log.argtypes = [C.c_void_p, C.c_char_p]
    job = lib.s3d_new(C.byref(c), rot.ctypes.data)
    (a.out / "log.txt").unlink(missing_ok=True)
    lib.s3d_log(job, str(a.out / "log.txt").encode())
    t0 = time.time()

    def step(name, code):
        print(f"[{time.time() - t0:5.0f} s] {name}", flush=True)
        if code:
            sys.exit(f"Stopped ({code}): {lib.s3d_text(job).decode()}")

    def load(k, i, full=False):
        img = cv2.cvtColor(cv2.imread(str(root / "images" / k / shots[i]["file"])), cv2.COLOR_BGR2RGB)
        if a.reduce > 1 and not full:
            img = cv2.resize(img, None, fx=1 / a.reduce, fy=1 / a.reduce, interpolation=cv2.INTER_AREA)
        return np.ascontiguousarray(img)

    def features(x):
        img = load(*x)
        return lib.s3d_features(job, x[0] == "wide", x[1], img.ctypes.data, img.shape[1], img.shape[0], 3, img.shape[1] * 3)

    def crop(i):
        img = load("detail", i, full=True)
        return lib.s3d_crop(job, i, img.ctypes.data, img.shape[1], img.shape[0], 3, img.shape[1] * 3)

    with ThreadPoolExecutor(2) as pool:
        step("points found in the pictures", max(pool.map(features, [(k, i) for k in ("detail", "wide") for i in range(len(shots))])))
        step("positions solved", lib.s3d_solve(job))
        if a.truth:
            truth = np.load(a.truth)["eye"]
            got, want = [], []
            for i in range(len(shots)):
                v = np.zeros(3)
                if lib.s3d_camera(job, i, v.ctypes.data):
                    got.append(v), want.append(truth[i])
            A, B = np.array(got), np.array(want)
            x, y = A - A.mean(0), B - B.mean(0)
            U, S, Vt = np.linalg.svd(x.T @ y)
            D = np.diag([1, 1, np.sign(np.linalg.det(Vt.T @ U.T))])
            k = (S * np.diag(D)).sum() / (x ** 2).sum()
            e = np.linalg.norm(k * x @ (Vt.T @ D @ U.T).T - y, axis=1)
            print(f"   {len(A)} cameras, size error {(1 / k - 1) * 100:+.3f} %, position error typical {np.median(e):.3f} mm, worst {e.max():.2f} mm")
        step("object cut out", max(pool.map(crop, [i for i in range(len(shots)) if lib.s3d_placed(job, i)])))
    step("surface built", lib.s3d_surface(job))
    step("saved", lib.s3d_save(job, str(a.out / "model.stl").encode(), str(a.out / "model.ply").encode()))
    n = np.zeros(11)
    lib.s3d_numbers(job, n.ctypes.data)
    print(f"{n[0]:.1f} x {n[1]:.1f} x {n[2]:.1f} mm, {n[4]:.0f} triangles, cubes of {n[5]:.2f} mm\n{lib.s3d_text(job).decode()}")
    print(f"Most memory used: {resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024:.0f} MB")
    lib.s3d_free(job)


if __name__ == "__main__":
    main()
