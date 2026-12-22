"""Makes a scan ZIP of a computed object, as the app would take it, to test scan3d.py against the truth.

    python simulate_scan.py test-scan.zip [--scale 0.5] [--shots 56]

Also writes test-scan-truth.ply. Uses the lens values that a Galaxy S26 Ultra reported to Lens Probe.
"""
import argparse
import io
import json
import zipfile
from pathlib import Path

import cv2
import numpy as np
import open3d as o3d

from scan3d import quat

DETAIL = dict(name="Main 23 mm", id="5", focal_mm=6.5, sensor_mm=[9.79, 7.34], k=[2822.932, 2826.521, 2023.901, 1543.313],
              distortion=[0.122198, -0.316282, 0.239248, 0, 0], position_m=[0, 0, 0], rotation_xyzw=[0.70711, -0.70711, 0, 0])
WIDE = dict(name="Ultrawide 13 mm", id="2", focal_mm=2.2, sensor_mm=[5.71, 4.28], k=[1639.933, 1642.243, 2013.367, 1529.047],
            distortion=[0.012815, -0.001970, -0.001048, 0, 0], position_m=[0, 0.01802, 0], rotation_xyzw=[0.70748, -0.70673, -0.00166, -0.00155])


def noise(p, seed, lib={}):
    """Smooth random pattern in space, several sizes on top of each other."""
    if not lib:
        import ctypes, subprocess, tempfile
        d = Path(tempfile.mkdtemp())
        (d / "n.c").write_text(r"""
#include <math.h>
#include <stdint.h>
static inline float h(int x,int y,int z,int s){uint32_t n=(uint32_t)x*374761393u+(uint32_t)y*668265263u+(uint32_t)z*2147483647u+(uint32_t)s*1274126177u;n=(n^(n>>13))*1274126177u;n^=n>>16;return (n&0xffffff)/16777215.0f;}
void noise(const float*p,long n,int seed,float base,int oct,float*out){
 for(long i=0;i<n;i++){float a=1,t=0,w=0,f=1/base;for(int o=0;o<oct;o++){float x=p[3*i]*f+17.3f*o,y=p[3*i+1]*f+9.1f*o,z=p[3*i+2]*f+4.7f*o;int X=(int)floorf(x),Y=(int)floorf(y),Z=(int)floorf(z);x-=X;y-=Y;z-=Z;x=x*x*(3-2*x);y=y*y*(3-2*y);z=z*z*(3-2*z);float v=0;for(int c=0;c<8;c++){int cx=c&1,cy=(c>>1)&1,cz=c>>2;v+=(cx?x:1-x)*(cy?y:1-y)*(cz?z:1-z)*h(X+cx,Y+cy,Z+cz,seed+o);}t+=a*v;w+=a;a*=0.75f;f*=2.1f;}out[i]=t/w;}}
""")
        subprocess.run(["gcc", "-O3", "-march=native", "-ffast-math", "-shared", "-fPIC", "-o", str(d / "n.so"), str(d / "n.c"), "-lm"], check=True)
        lib["f"] = ctypes.CDLL(str(d / "n.so")).noise
        lib["c"] = ctypes
    c = lib["c"]
    p = np.ascontiguousarray(p, np.float32)
    out = np.empty(len(p), np.float32)
    lib["f"](p.ctypes.data_as(c.c_void_p), c.c_long(len(p)), c.c_int(seed), c.c_float(14.0), c.c_int(7), out.ctypes.data_as(c.c_void_p))
    return out


def make_object():
    """A lumpy stone, 100 mm long, with a sharp-edged block next to it. Millimetres, standing on z = 0."""
    ball = o3d.geometry.TriangleMesh.create_sphere(1.0, 260)
    v = np.asarray(ball.vertices)
    bump = 1 + 0.16 * np.sin(3 * v[:, 0] + 1) * np.cos(4 * v[:, 1]) + 0.05 * np.sin(11 * v[:, 2] + 5 * v[:, 0]) + 0.02 * np.sin(23 * v[:, 1])
    v = v * bump[:, None] * [44, 32, 30]
    v[:, 2] -= v[:, 2].min()
    ball.vertices = o3d.utility.Vector3dVector(v)
    block = o3d.geometry.TriangleMesh.create_box(24, 30, 40)
    block.rotate(o3d.geometry.get_rotation_matrix_from_xyz([0, 0, 0.4]), [0, 0, 0])
    block.translate([26, -10, 0])
    m = ball + block
    m.translate([-8, 0, 0])
    m.compute_vertex_normals()
    return m


def rays(lens, w, h, s):
    fx, fy, cx, cy = (np.array(lens["k"]) * s)
    k1, k2, k3, p1, p2 = lens["distortion"]
    u, v = np.meshgrid(np.arange(w, dtype=np.float32), np.arange(h, dtype=np.float32))
    d = cv2.undistortPoints(np.stack([u.ravel(), v.ravel()], 1)[:, None], np.array([[fx, 0, cx], [0, fy, cy], [0, 0, 1.0]]),
                            np.array([k1, k2, p1, p2, k3]))[:, 0]
    return np.concatenate([d, np.ones((len(d), 1), np.float32)], 1).astype(np.float32)


def main():
    a = argparse.ArgumentParser()
    a.add_argument("out", type=Path)
    a.add_argument("--scale", type=float, default=0.5, help="size of the pictures compared with the phone's")
    a.add_argument("--shots", type=int, default=56)
    a.add_argument("--object", type=float, default=1.0, help="size of the object, 2 fills the circle on the screen")
    a.add_argument("--wobble", type=float, default=0.03, help="how much the distance changes between pictures")
    a.add_argument("--hard", action="store_true", help="weak pattern on the object, soft and noisy pictures, cropped ultrawide")
    a = a.parse_args()
    rnd = np.random.default_rng(3)
    obj = make_object()
    obj.scale(a.object, np.zeros(3))
    o3d.io.write_triangle_mesh(str(a.out.with_name(a.out.stem + "-truth.ply")), obj)
    scene = o3d.t.geometry.RaycastingScene()
    scene.add_triangles(o3d.t.geometry.TriangleMesh.from_legacy(obj))
    w, h = int(4080 * a.scale), int(3060 * a.scale)
    dirs = {k: rays(l, w, h, a.scale) for k, l in (("detail", DETAIL), ("wide", WIDE))}
    target = np.array([0, 0, 24.0 * a.object])
    light = np.array([0.35, 0.25, 0.9]) / np.linalg.norm([0.35, 0.25, 0.9])
    # The dome of the app: 24, 20, 11 and 1 views
    spots = [((i + .5) * 360 / n, e) for n, e in ((24, 13), (20, 39), (11, 63), (1, 88)) for i in range(n)][: a.shots]
    shots = []
    with zipfile.ZipFile(a.out, "w") as z:
        for i, (az, el) in enumerate(spots, 1):
            az, el = np.radians(az + rnd.normal(0, 2)), np.radians(el + rnd.normal(0, 2))
            back = np.array([np.cos(az) * np.cos(el), np.sin(az) * np.cos(el), np.sin(el)])
            # Device axes in the world: z towards the person, x to the right, held upright with a little tilt
            x = np.cross([0, 0, 1], back)
            x /= np.linalg.norm(x)
            R = np.stack([x, np.cross(back, x), back], 1) @ cv2.Rodrigues(rnd.normal(0, 0.025, 3))[0]
            eye = target + R[:, 2] * 300 * rnd.normal(1, a.wobble) + rnd.normal(0, 3, 3)
            for key, lens in (("detail", DETAIL), ("wide", WIDE)):
                cam = R @ quat(lens["rotation_xyzw"]).T  # camera to world
                c = (eye + R @ np.array(lens["position_m"]) * 1000).astype(np.float32)
                d = (dirs[key] @ cam.T).astype(np.float32)
                hit = scene.cast_rays(o3d.core.Tensor(np.concatenate([np.broadcast_to(c, d.shape), d], 1)))
                t, n = hit["t_hit"].numpy(), hit["primitive_normals"].numpy()
                table = np.where(d[:, 2] < -1e-6, -c[2] / np.minimum(d[:, 2], -1e-6), np.inf)
                on_table = table < t
                t = np.minimum(t, table)
                ok = np.isfinite(t) & (t < 1500)
                p = c + d * np.where(ok, t, 0)[:, None]
                n = np.where(on_table[:, None], [0, 0, 1], n)
                n *= np.sign(-(n * d).sum(1, keepdims=True) + 1e-12)
                col = np.full((len(d), 3), 0.35, np.float32)
                g = [np.clip((noise(p[ok], s) - 0.5) * 2.6 + 0.5, 0.02, 1) for s in (1, 50, 90)]
                if a.hard:
                    g = [np.where(on_table[ok], v, 0.5 + 0.3 * (v - 0.5)) for v in g]
                tint = np.where(on_table[ok][:, None], [0.75, 0.78, 0.8], [0.8, 0.6, 0.42])
                col[ok] = np.stack([0.75 * g[0] + 0.25 * g[1], g[0], 0.75 * g[0] + 0.25 * g[2]], 1) * tint * (0.45 + 0.55 * np.clip(n[ok] @ light, 0, 1))[:, None]
                img = col.reshape(h, w, 3) * 255
                img = cv2.GaussianBlur(img, (0, 0), 1.3 if a.hard else 0.7) + rnd.normal(0, 5.0 if a.hard else 2.0, img.shape)
                if a.hard and key == "wide":  # as if the phone zoomed the ultrawide to match the main lens
                    m = cv2.getRotationMatrix2D((w / 2 - 0.5, h / 2 - 0.5), 0, 1.4)
                    img = cv2.warpAffine(img, m, (w, h), flags=cv2.INTER_CUBIC)
                jpg = cv2.imencode(".jpg", np.clip(img, 0, 255).astype(np.uint8)[:, :, ::-1], [cv2.IMWRITE_JPEG_QUALITY, 92])[1]
                z.writestr(f"{a.out.stem}/images/{key}/{i:04d}.jpg", jpg.tobytes())
            r = cv2.Rodrigues(R)[0].ravel()
            angle = np.linalg.norm(r)
            q = [*(r / angle * np.sin(angle / 2)), np.cos(angle / 2)]
            st = dict(timestamp_ns=i * 10 ** 9, focus_diopters=3.3, focus_moving=False, exposure_ns=10_000_000, iso=400,
                      stabiliser_on=False, crop=None, intrinsics=None)
            shots.append(dict(file=f"{i:04d}.jpg", detail=st, wide=st, rotation_xyzw=q, azimuth=float(np.degrees(az)), elevation=float(np.degrees(el)),
                              turn_rad_s=0.02, sharpness=0.4, automatic=True))
            print(f"\r{i} of {len(spots)}", end="", flush=True)

        def lens(l):
            return dict(name=l["name"], id=l["id"], width=w, height=h, focal_mm=l["focal_mm"], sensor_mm=l["sensor_mm"], aperture=1.4,
                        intrinsics=[*l["k"], 0], intrinsics_grid=[4080, 3060], distortion=l["distortion"], position_m=l["position_m"],
                        rotation_xyzw=l["rotation_xyzw"], position_reference="primary camera", sensor_orientation=90, closest_focus_diopters=10)

        z.writestr(f"{a.out.stem}/scan.json", json.dumps(dict(
            format=1, name=a.out.stem, device="Simulated phone", app="test", ring_fraction=0.72, detail=lens(DETAIL), wide=lens(WIDE), baseline_known=True,
            lock=dict(focus_fixed=True, exposure_fixed=True, per_lens=True, stabiliser_off=True, focus_diopters=3.3, exposure_ns=10_000_000, iso=400,
                      light="good", sharpness=0.4, distortion_correction="off"), shots=shots)))
    print()


if __name__ == "__main__":
    main()
