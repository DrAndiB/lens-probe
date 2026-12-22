"""Turns a ZIP from the Object Scan app into a 3D model with real dimensions.

    python scan3d.py scan-20261222-134501.zip

Runs on Windows, Linux and macOS without a graphics card. Results go into a folder next to the ZIP:
model.ply (with colours), model.stl (for 3D printing), preview.png and report.md.
"""
import argparse
import json
import shutil
import sys
import time
import zipfile
from pathlib import Path

import cv2
import numpy as np
import open3d as o3d
import open3d.core as o3c
import pycolmap

QUALITY = {  # pixels across the object, stereo partners per picture, voxels across the object
    "fast": (700, 2, 220),
    "normal": (1100, 4, 380),
    "fine": (1700, 6, 600),
}
T0 = time.time()


def log(text):
    print(f"[{time.time() - T0:6.0f} s] {text}", flush=True)


class Problem(Exception):
    """Something that the person has to know about, in plain words."""


# ---------------------------------------------------------------- Reading the scan

def unpack(source: Path, out: Path) -> Path:
    if source.is_dir():
        found = list(source.rglob("scan.json"))
    else:
        target = out / "scan"
        shutil.rmtree(target, ignore_errors=True)
        with zipfile.ZipFile(source) as z:
            for n in z.namelist():
                if not (target / n).resolve().is_relative_to(target.resolve()):
                    raise Problem(f"The ZIP contains an unsafe path: {n}")
            z.extractall(target)
        found = list(target.rglob("scan.json"))
    if not found:
        raise Problem("No scan.json found. This is not a ZIP from Object Scan.")
    return found[0].parent


def quat(q):
    """x y z w to a rotation matrix"""
    x, y, z, w = np.asarray(q, float) / np.linalg.norm(q)
    return np.array([
        [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
        [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
        [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
    ])


def camera_params(lens, corrected):
    """
    fx fy cx cy k1 k2 p1 p2 in pixels of the saved pictures, from the phone's calibration. COLMAP counts
    from the corner of the first pixel, OpenCV from its middle, hence the half pixel here and in View.
    """
    w, h = lens["width"], lens["height"]
    k = lens.get("intrinsics")
    if k and k[0] > 0:
        gw, gh = lens.get("intrinsics_grid") or (w, h)
        fx, fy, cx, cy = k[0] * w / gw, k[1] * h / gh, k[2] * w / gw, k[3] * h / gh
    else:
        fx = fy = lens["focal_mm"] / lens["sensor_mm"][0] * w
        cx, cy = w / 2, h / 2
    k1 = k2 = p1 = p2 = 0.0
    d = lens.get("distortion")
    if d and any(d) and not corrected:
        # The phone gives three radial terms. Fit two that match over the whole picture.
        r2 = np.linspace(0, ((w / 2) ** 2 + (h / 2) ** 2) / fx ** 2, 60)[1:]
        bend = d[0] * r2 + d[1] * r2 ** 2 + d[2] * r2 ** 3
        k1, k2 = np.linalg.lstsq(np.stack([r2, r2 ** 2], 1), bend, rcond=None)[0]
        p1, p2 = d[3], d[4]
    return [fx, fy, cx + 0.5, cy + 0.5, k1, k2, p1, p2]


def check_settings(scan):
    """What the phone really did, compared with what the app asked for."""
    lines, shots, lock = [], scan["shots"], scan["lock"]

    def values(lens, key):
        return np.array([s[lens][key] for s in shots if s[lens].get(key) is not None], float)

    for lens in ("detail", "wide"):
        name = scan[lens]["name"]
        f = values(lens, "focus_diopters")
        if len(f) and f.min() > 0:
            spread = (f.max() - f.min()) / f.mean()
            state = "stayed fixed" if spread < 0.03 else f"MOVED by {spread * 100:.0f} %"
            lines.append(f"- Focus of {name}: {state}, reported at {100 / np.median(f):.0f} cm")
        t, iso = values(lens, "exposure_ns"), values(lens, "iso")
        if len(t) and len(iso):
            light = t * iso
            state = "stayed fixed" if light.max() / light.min() < 1.05 else f"CHANGED by up to {light.max() / light.min():.1f}x"
            lines.append(f"- Exposure of {name}: {state}, 1/{1e9 / np.median(t):.0f} s at ISO {np.median(iso):.0f}")
        ois = values(lens, "stabiliser_on")
        if len(ois):
            lines.append(f"- Stabiliser of {name}: {'ON in some pictures' if ois.any() else 'off'}")
    lines.append(f"- Locked by: focus {'fixed value' if lock['focus_fixed'] else 'automatic lock'}, "
                 f"exposure {'fixed value' if lock['exposure_fixed'] else 'automatic lock'}; "
                 f"separate settings per lens: {'yes' if lock['per_lens'] else 'no'}; light: {lock['light']}")
    dt = np.array([s["detail"]["timestamp_ns"] - s["wide"]["timestamp_ns"] for s in shots]) / 1e6
    lines.append(f"- Time between the two lenses by the phone's own clock: at most {np.abs(dt).max():.2f} ms")
    return lines


# ---------------------------------------------------------------- Camera positions

def angles(scan):
    """Angle between the viewing directions of all shots, or None without motion data."""
    v = []
    for s in scan["shots"]:
        if s.get("rotation_xyzw") is None:
            return None
        v.append(quat(s["rotation_xyzw"])[:, 2])
    v = np.array(v)
    return np.degrees(np.arccos(np.clip(v @ v.T, -1, 1)))


def write_pairs(scan, path):
    files = [s["file"] for s in scan["shots"]]
    a = angles(scan)
    if a is None:
        a = np.zeros((len(files), len(files)))
    pairs = [(f"detail/{f}", f"wide/{f}") for f in files]
    for i in range(len(files)):
        for j in range(i + 1, len(files)):
            if a[i, j] <= 38:
                pairs += [(f"detail/{files[i]}", f"detail/{files[j]}"), (f"wide/{files[i]}", f"wide/{files[j]}")]
            if a[i, j] <= 20:
                pairs += [(f"detail/{files[i]}", f"wide/{files[j]}"), (f"detail/{files[j]}", f"wide/{files[i]}")]
    path.write_text("\n".join(f"{x} {y}" for x, y in pairs) + "\n")
    return len(pairs)


def zoom_between_lenses(root, scan, detail_f):
    """
    Focal length of the ultrawide measured against the detail lens. Some phones crop one lens to match
    the other when both run, and then the factory calibration no longer fits.
    """
    sift = cv2.SIFT_create(3000)
    found = []
    shots = scan["shots"]
    for s in shots[:: max(1, len(shots) // 8)]:
        d = cv2.imread(str(root / "images/detail" / s["file"]), cv2.IMREAD_GRAYSCALE)
        w = cv2.imread(str(root / "images/wide" / s["file"]), cv2.IMREAD_GRAYSCALE)
        if d is None or w is None:
            continue
        sd, sw = 1200 / d.shape[1], 1600 / w.shape[1]
        d = cv2.resize(d, None, fx=sd, fy=sd, interpolation=cv2.INTER_AREA)
        w = cv2.resize(w, None, fx=sw, fy=sw, interpolation=cv2.INTER_AREA)
        k1, d1 = sift.detectAndCompute(d, None)
        k2, d2 = sift.detectAndCompute(w, None)
        if d1 is None or d2 is None or len(k2) < 2:
            continue
        good = [m for m, n in cv2.BFMatcher().knnMatch(d1, d2, k=2) if m.distance < 0.75 * n.distance]
        if len(good) < 20:
            continue
        p = np.float32([k1[m.queryIdx].pt for m in good])
        q = np.float32([k2[m.trainIdx].pt for m in good])
        m, inl = cv2.estimateAffinePartial2D(p, q, method=cv2.RANSAC, ransacReprojThreshold=6)
        if m is not None and inl.sum() >= 15:
            found.append(np.hypot(m[0, 0], m[1, 0]) * sd / sw * detail_f)
    return float(np.median(found)) if len(found) >= 2 else None


def solve_poses(root, scan, work, notes):
    corrected = scan["lock"]["distortion_correction"] == "on"
    images = root / "images"
    db = work / "features.db"
    db.unlink(missing_ok=True)
    params = {k: camera_params(scan[k], corrected) for k in ("detail", "wide")}
    measured = zoom_between_lenses(root, scan, params["detail"][0])
    if measured:
        off = measured / params["wide"][0]
        if not 0.88 < off < 1.12:
            notes.append(f"- The ultrawide pictures are zoomed {off:.2f}x compared with their calibration, so the phone crops them. Corrected.")
            # A crop around the middle zooms the picture. The distortion counts in angles and stays the same.
            fx, fy, cx, cy, *bend = params["wide"]
            w, h = scan["wide"]["width"] / 2, scan["wide"]["height"] / 2
            params["wide"] = [fx * off, fy * off, (cx - w) * off + w, (cy - h) * off + h, *bend]
    pycolmap.logging.minloglevel = 2
    for lens in ("detail", "wide"):
        reader = pycolmap.ImageReaderOptions(camera_model="OPENCV", camera_params=",".join(f"{v:.8g}" for v in params[lens]))
        ext = pycolmap.FeatureExtractionOptions(max_image_size=2400)
        ext.sift.first_octave = 0  # no enlarging: a quarter of the time and plenty of points
        ext.sift.max_num_features = 5000
        ext.sift.max_num_orientations = 1
        pycolmap.extract_features(db, images, [f"{lens}/{s['file']}" for s in scan["shots"]],
                                  pycolmap.CameraMode.PER_FOLDER, reader, ext)
    n = write_pairs(scan, work / "pairs.txt")
    log(f"Comparing {n} picture pairs")
    pairing = pycolmap.ImportedPairingOptions()
    pairing.match_list_path = str(work / "pairs.txt")
    pycolmap.match_image_pairs(db, pairing_options=pairing)
    log("Working out where each picture was taken")
    out = work / "sparse"
    shutil.rmtree(out, ignore_errors=True)
    out.mkdir()
    opts = pycolmap.IncrementalPipelineOptions(multiple_models=False, extract_colors=False, random_seed=1)
    models = pycolmap.incremental_mapping(db, images, out, opts)
    if not models:
        raise Problem("The pictures could not be fitted together. Usual reasons: too few pictures, blur, or an object and table without any pattern.")
    model = max(models.values(), key=lambda m: m.num_reg_images())
    model.write(out)
    return refine(model, scan, corrected, notes)


def refine(model, scan, corrected, notes):
    """
    Final fit with the full lens model. A simplified one bends the focal length and with it the size of
    the object by more than half a percent. Tries the phone's own calibration first and lets go of it
    only if the pictures clearly disagree, for example because the phone has straightened them already.
    """
    def fit(fixed, centre=False):
        m = pycolmap.Reconstruction(model)
        for cam_id, cam in m.cameras.items():
            lens = next(i.name.split("/")[0] for i in m.images.values() if i.camera_id == cam_id)
            f = [float(v) for v in cam.params]
            d = scan[lens].get("distortion") if fixed else None
            if d:
                f = [*f[:4], d[0], d[1], d[3], d[4], d[2]]
            cam.model = pycolmap.CameraModelId.FULL_OPENCV
            cam.params = [*f, *[0.0] * (12 - len(f))]
        o = pycolmap.BundleAdjustmentOptions(refine_focal_length=True, refine_principal_point=centre, refine_extra_params=not fixed, print_summary=False)
        pycolmap.bundle_adjustment(m, o)
        m.update_point_3d_errors()
        return m, m.compute_mean_reprojection_error()

    log("Fine-tuning positions and lenses")
    free, free_error = fit(False)
    if corrected or not all(scan[k].get("distortion") for k in ("detail", "wide")):
        notes.append("- Lens distortion was measured from the pictures")
        return free
    known, known_error = fit(True)
    # Fitting the optical centre costs some accuracy in size, so do it only if it clearly helps.
    moved, moved_error = fit(True, centre=True)
    if moved_error < min(known_error, free_error) * 0.95:
        notes.append(f"- The optical centre is not where the phone says ({moved_error:.2f} instead of {known_error:.2f} pixels). Refitted")
        return moved
    if known_error < free_error * 1.05:
        notes.append(f"- The phone's lens calibration fits the pictures ({known_error:.2f} against {free_error:.2f} pixels when measured freely), so it was used")
        return known
    notes.append(f"- The phone's lens calibration does NOT fit the pictures ({known_error:.2f} against {free_error:.2f} pixels when measured freely). Used the measured one")
    return free


class View:
    def __init__(self, image, camera, path, scale):
        m = image.cam_from_world().matrix()
        self.R = m[:, :3]
        self.t = m[:, 3] * scale
        self.C = -self.R.T @ self.t
        p = camera.params
        self.K = np.array([[p[0], 0, p[2] - 0.5], [0, p[1], p[3] - 0.5], [0, 0, 1.0]])
        self.dist = np.array(p[4:])
        self.axis = self.R[2]
        self.path = path


def rig_scale(model, scan, notes):
    """
    Millimetres per model unit, from the known distance between the two lenses. Also shows whether the
    lenses really fired together: if not, their distance would change from picture to picture.
    """
    by_name = {i.name: i for i in model.images.values() if i.has_pose}
    dist, turn = [], []
    for s in scan["shots"]:
        d, w = by_name.get(f"detail/{s['file']}"), by_name.get(f"wide/{s['file']}")
        if d is None or w is None:
            continue
        a, b = d.cam_from_world().matrix(), w.cam_from_world().matrix()
        ca, cb = -a[:, :3].T @ a[:, 3], -b[:, :3].T @ b[:, 3]
        dist.append(np.linalg.norm(ca - cb))
        turn.append(b[:, :3] @ a[:, :3].T)
    if len(dist) < 5:
        return None
    dist = np.array(dist)
    med = np.median(dist)
    spread = 1.4826 * np.median(np.abs(dist - med)) / med
    mean = turn[0] if len(turn) == 1 else np.linalg.svd(sum(turn))
    mean = mean[0] @ mean[2]
    wobble = np.median([np.degrees(np.arccos(np.clip((np.trace(r @ mean.T) - 1) / 2, -1, 1))) for r in turn])
    notes.append(f"- Distance between the lenses varies by {spread * 100:.1f} % and their angle by {wobble:.3f} degrees over {len(dist)} pictures"
                 + (" (steady, so the lenses fire together)" if spread < 0.05 and wobble < 0.15 else " (NOT steady: the lenses may not fire together)"))
    if not scan.get("baseline_known"):
        return None
    p, q = scan["detail"]["position_m"], scan["wide"]["position_m"]
    known = np.linalg.norm(np.subtract(p, q)) * 1000
    if known < 1:
        return None
    error = spread / np.sqrt(len(dist))
    notes.append(f"- Size comes from the {known:.2f} mm between the lenses. Random error about {error * 100:.2f} %, plus whatever the phone's own value is off")
    return known / med


# ---------------------------------------------------------------- Object and surface

def object_sphere(views, scan):
    """The point that all pictures look at, and how far the object reaches around it."""
    A, b = np.zeros((3, 3)), np.zeros(3)
    for v in views:
        P = np.eye(3) - np.outer(v.axis, v.axis)
        A += P
        b += P @ v.C
    c = np.linalg.solve(A, b)
    r = []
    for v in views:
        z = v.axis @ (c - v.C)
        r.append(z * scan["ring_fraction"] * min(scan["detail"]["width"], scan["detail"]["height"]) / 2 / v.K[0, 0])
    return c, float(np.median(r)) * 1.12


def table_plane(model, scale, centre, radius, views):
    pts = np.array([p.xyz for p in model.points3D.values() if p.track.length() >= 3]) * scale
    pts = pts[np.linalg.norm(pts - centre, axis=1) < radius * 3]
    if len(pts) < 200:
        return None
    pc = o3d.geometry.PointCloud(o3d.utility.Vector3dVector(pts))
    cams = np.array([v.C for v in views])
    for _ in range(4):
        if len(pc.points) < 100:
            return None
        o3d.utility.random.seed(1)
        (a, b, c, d), idx = pc.segment_plane(radius * 0.012, 3, 3000)
        n = np.array([a, b, c])
        if np.mean(cams @ n + d) < 0:
            n, d = -n, -d
        # A table has every camera above it and lies below the middle of the object.
        if np.all(cams @ n + d > 0) and len(idx) > 0.12 * len(pts) and centre @ n + d > -0.1 * radius:
            return n, d
        pc = pc.select_by_index(idx, invert=True)
    return None


def tighten(model, scale, centre, radius, plane):
    """The circle on the screen is only an upper limit. Take the object's own size from the points above the table."""
    pts = np.array([p.xyz for p in model.points3D.values() if p.track.length() >= 3]) * scale
    pts = pts[(np.linalg.norm(pts - centre, axis=1) < radius) & (pts @ plane[0] + plane[1] > radius * 0.02)]
    if len(pts) < 60:
        return centre, radius
    pc = o3d.geometry.PointCloud(o3d.utility.Vector3dVector(pts))
    label = np.asarray(pc.cluster_dbscan(radius * 0.12, 6))
    if label.max() < 0:
        return centre, radius
    pts = pts[label == np.argmax(np.bincount(label[label >= 0]))]
    lo, hi = np.percentile(pts, 0.5, axis=0), np.percentile(pts, 99.5, axis=0)
    c = (lo + hi) / 2
    foot = c - (c @ plane[0] + plane[1]) * plane[0]  # reach down to the table
    r = max(np.percentile(np.linalg.norm(pts - c, axis=1), 99.5), np.linalg.norm(foot - c)) * 1.25
    return (c, float(r)) if r < radius else (centre, radius)


def partners(views, i, count):
    """Neighbours at a good stereo angle, spread over different directions."""
    out = []
    for j, v in enumerate(views):
        ang = np.degrees(np.arccos(np.clip(v.axis @ views[i].axis, -1, 1)))
        if j != i and 6 <= ang <= 24:
            side = v.C - views[i].C
            out.append((abs(ang - 13), j, side / np.linalg.norm(side)))
    out.sort(key=lambda x: x[0])
    picked = []
    for _, j, side in out:
        if all(side @ s < 0.8 for _, s in picked):
            picked.append((j, side))
        if len(picked) == count:
            break
    return [j for j, _ in picked]


def even_out(g):
    """Same local contrast everywhere, so that faint patterns count as much as strong ones."""
    g = cv2.GaussianBlur(g.astype(np.float32), (0, 0), 0.8)
    mean = cv2.GaussianBlur(g, (0, 0), 12)
    spread = np.sqrt(np.maximum(cv2.GaussianBlur(g * g, (0, 0), 12) - mean * mean, 0))
    return np.clip(128 + (g - mean) / (spread + 1.5) * 42, 0, 255).astype(np.uint8)


def match_rows(left, right, low, high, block):
    """Shift between two pictures that share their rows, and where it can be trusted."""
    lo = int(np.floor(low)) - 2
    n = int(np.ceil((high - lo + 2) / 16)) * 16
    m = cv2.StereoSGBM_create(lo, n, block, 8 * block * block, 40 * block * block, 1, 63, 5, 150, 2, cv2.STEREO_SGBM_MODE_SGBM)
    # The matcher can't use the first columns, so give it a margin.
    pad = max(0, lo + n)
    a, b = (cv2.copyMakeBorder(even_out(g), 0, 0, pad, 0, cv2.BORDER_REPLICATE) for g in (left, right))
    d = m.compute(a, b)[:, pad:].astype(np.float32) / 16
    return d, d > lo - 0.5


def stereo(a, b, img_a, img_b, centre, radius, size):
    """Depth picture for view a from the pair a, b, in a camera turned so that both share their rows."""
    base = b.C - a.C
    B = np.linalg.norm(base)
    x = base / B
    look = centre - (a.C + b.C) / 2
    z = look - (look @ x) * x
    Z = np.linalg.norm(z)
    z /= Z
    R = np.stack([x, np.cross(z, x), z])
    f = size / 2 / (radius / Z) * 0.94

    def new_k(v):
        p = R @ (centre - v.C)
        return np.array([[f, 0, size / 2 - f * p[0] / p[2]], [0, f, size / 2 - f * p[1] / p[2]], [0, 0, 1.0]])

    ka, kb = new_k(a), new_k(b)
    out = []
    for v, k, img in ((a, ka, img_a), (b, kb, img_b)):
        m1, m2 = cv2.initUndistortRectifyMap(v.K, v.dist, R @ v.R.T, k, (size, size), cv2.CV_16SC2)
        out.append(cv2.remap(img, m1, m2, cv2.INTER_LANCZOS4 if f > v.K[0, 0] * 0.6 else cv2.INTER_AREA))
    left, right = out
    ga, gb = cv2.cvtColor(left, cv2.COLOR_BGR2GRAY), cv2.cvtColor(right, cv2.COLOR_BGR2GRAY)
    shift = ka[0, 2] - kb[0, 2]
    near, far = f * B / (Z - radius) + shift, f * B / (Z + radius) + shift
    d, ok = match_rows(ga, gb, far, near, 5)
    # Plain areas often match only at half size, where noise is lower and a block covers more.
    half = [cv2.resize(g, None, fx=0.5, fy=0.5, interpolation=cv2.INTER_AREA) for g in (ga, gb)]
    d2, ok2 = match_rows(*half, far / 2, near / 2, 7)
    d2 = cv2.resize(d2 * 2, (size, size), interpolation=cv2.INTER_LINEAR)
    ok2 = cv2.resize(ok2.astype(np.float32), (size, size), interpolation=cv2.INTER_LINEAR) > 0.99
    d, ok = np.where(ok, d, d2), ok | ok2
    depth = np.where(ok, f * B / np.maximum(d - shift, 1e-3), 0).astype(np.float32)
    depth[(depth < Z - radius) | (depth > Z + radius)] = 0
    T = np.eye(4)
    T[:3, :3] = R
    T[:3, 3] = -R @ a.C
    return left, depth, ka, T


def drop_edges(depth, step):
    """Stereo smears over the outline of an object. Remove depths right next to a jump."""
    filled = np.where(depth > 0, depth, 1e6).astype(np.float32)
    k = np.ones((5, 5), np.uint8)
    jump = cv2.dilate(np.where(depth > 0, depth, 0).astype(np.float32), k) - cv2.erode(filled, k) > step
    return np.where(cv2.dilate(jump.astype(np.uint8), k) > 0, 0, depth)


def surface(views, root, centre, radius, plane, quality):
    size, count, voxels = QUALITY[quality]
    voxel = 2 * radius / voxels
    # Not ScalableTSDFVolume: it returns an empty surface in Open3D 0.20.
    grid = o3d.t.geometry.VoxelBlockGrid(("tsdf", "weight", "color"), (o3c.float32,) * 3, ((1), (1), (3)), voxel, 16, 6000, o3c.Device("CPU:0"))
    cache = {}

    def load(i):
        if i not in cache:
            if len(cache) > 14:
                cache.pop(next(iter(cache)))
            cache[i] = cv2.imread(str(views[i].path))
        return cache[i]

    used = 0
    for i, v in enumerate(views):
        for j in partners(views, i, count):
            img, depth, K, T = stereo(v, views[j], load(i), load(j), centre, radius, size)
            depth = drop_edges(depth, radius * 0.06)
            if (depth > 0).mean() < 0.02:
                continue
            d = o3d.t.geometry.Image(np.ascontiguousarray(depth[:, :, None], np.float32))
            c = o3d.t.geometry.Image(np.ascontiguousarray(img[:, :, ::-1], np.float32) / 255)
            k, e = o3c.Tensor(K), o3c.Tensor(T)
            far = float(depth.max()) + voxel
            blocks = grid.compute_unique_block_coordinates(d, k, e, 1.0, far, 5.0)
            grid.integrate(blocks, d, c, k, k, e, 1.0, far, 5.0)
            used += 1
        if i % 10 == 9:
            log(f"  {i + 1} of {len(views)} views")
    if not used:
        raise Problem("No depth could be measured. The pictures are probably too far apart or the object has no pattern.")
    # A point counts only if several stereo pairs agree on it.
    mesh = grid.extract_triangle_mesh(3.0).to_legacy()
    p = np.asarray(mesh.vertices)
    keep = np.linalg.norm(p - centre, axis=1) < radius
    if plane:
        keep &= p @ plane[0] + plane[1] > max(voxel * 2.5, radius * 0.012)
    mesh.remove_vertices_by_mask(~keep)
    groups, sizes, _ = mesh.cluster_connected_triangles()
    if not len(sizes):
        raise Problem("Nothing was left of the object after removing the table.")
    sizes = np.asarray(sizes)
    mesh.remove_triangles_by_mask(sizes[np.asarray(groups)] < sizes.max() * 0.05)
    mesh.remove_unreferenced_vertices()
    mesh = mesh.filter_smooth_taubin(8)
    mesh.compute_vertex_normals()
    return mesh, used, voxel


def upright(mesh, plane, centre):
    """Table at height zero, z up."""
    T = np.eye(4)
    if plane:
        n, d = plane
        x = np.cross([0, 1, 0] if abs(n[1]) < 0.9 else [1, 0, 0], n)
        x /= np.linalg.norm(x)
        R = np.stack([x, np.cross(n, x), n])
        T[:3, :3] = R
        T[:3, 3] = -R @ (centre - (centre @ n + d) * n)
    else:
        T[:3, 3] = -centre
    mesh.transform(T)
    return T


def preview(mesh, path, size=520):
    scene = o3d.t.geometry.RaycastingScene()
    scene.add_triangles(o3d.t.geometry.TriangleMesh.from_legacy(mesh))
    tri, col, nor = np.asarray(mesh.triangles), np.asarray(mesh.vertex_colors), np.asarray(mesh.vertex_normals)
    box = mesh.get_axis_aligned_bounding_box()
    c, r = box.get_center(), np.linalg.norm(box.get_extent()) / 2
    tiles = []
    for coloured in (True, False):
        row = []
        for az in (20, 110, 200, 290):
            a, e = np.radians(az), np.radians(28)
            eye = c + 3.2 * r * np.array([np.cos(a) * np.cos(e), np.sin(a) * np.cos(e), np.sin(e)])
            rays = scene.create_rays_pinhole(38, c, eye, [0, 0, 1], size, size)
            hit = scene.cast_rays(rays)
            t, uv = hit["primitive_ids"].numpy(), hit["primitive_uvs"].numpy()
            ok = t != o3d.t.geometry.RaycastingScene.INVALID_ID
            img = np.full((size, size, 3), 0.94)
            w = np.stack([1 - uv[ok].sum(1), uv[ok][:, 0], uv[ok][:, 1]], 1)[:, :, None]
            n = (nor[tri[t[ok]]] * w).sum(1)
            d = rays.numpy()[ok][:, 3:]
            shade = np.clip(-(n * d).sum(1) / np.linalg.norm(d, axis=1) / np.maximum(np.linalg.norm(n, axis=1), 1e-9), 0, 1)
            img[ok] = (col[tri[t[ok]]] * w).sum(1) if coloured else (0.15 + 0.75 * shade)[:, None] * np.array([0.86, 0.88, 0.92])
            row.append(img)
        tiles.append(np.hstack(row))
    cv2.imwrite(str(path), (np.clip(np.vstack(tiles), 0, 1) * 255).astype(np.uint8)[:, :, ::-1])


# ---------------------------------------------------------------- All together

def run(source, out, quality, longest):
    out.mkdir(parents=True, exist_ok=True)
    work = out / "work"
    work.mkdir(exist_ok=True)
    root = unpack(source, work)
    scan = json.loads((root / "scan.json").read_text(encoding="utf-8"))
    if scan.get("format") != 1:
        raise Problem(f"This script knows scan format 1, but the file says {scan.get('format')}. Update the script.")
    scan["shots"] = [s for s in scan["shots"] if all((root / "images" / k / s["file"]).exists() for k in ("detail", "wide"))]
    shots = scan["shots"]
    if len(shots) < 8:
        raise Problem(f"Only {len(shots)} pictures. A scan needs at least 8, better 40.")
    log(f"{scan['name']}: {len(shots)} pictures with {scan['detail']['name']} and {scan['wide']['name']}")
    settings = check_settings(scan)
    sharp = np.array([s["sharpness"] for s in shots])
    soft = [s["file"] for s, v in zip(shots, sharp) if v < 0.6 * np.median(sharp)]

    notes = []
    model = solve_poses(root, scan, work, notes)
    names = {i.name for i in model.images.values() if i.has_pose}
    placed = sum(n.startswith("detail/") for n in names)
    notes.insert(0, f"- {placed} of {len(shots)} pictures of the detail lens fitted together, {len(names) - placed} of the ultrawide. "
                    f"Typical error {model.compute_mean_reprojection_error():.2f} pixels")
    log(f"{placed} of {len(shots)} pictures placed")
    if placed < 8:
        raise Problem(f"Only {placed} of {len(shots)} pictures could be placed. More pattern around the object or more pictures would help.")

    scale = rig_scale(model, scan, notes)
    views = [View(i, model.cameras[i.camera_id], root / "images" / i.name, scale or 1.0)
             for i in sorted(model.images.values(), key=lambda i: i.name) if i.has_pose and i.name.startswith("detail/")]
    centre, radius = object_sphere(views, scan)
    plane = table_plane(model, scale or 1.0, centre, radius, views)
    if plane:
        centre, radius = tighten(model, scale or 1.0, centre, radius, plane)
    else:
        notes.append("- No table was found, so its surface may still be part of the model")
    log("Measuring the surface")
    mesh, used, voxel = surface(views, root, centre, radius, plane, quality)
    upright(mesh, plane, centre)

    # Length of all open edges above the table, compared with once around the object
    v = np.asarray(mesh.vertices)
    e = np.asarray(mesh.get_non_manifold_edges(allow_boundary_edges=False))
    if len(e):
        e = e[(v[e].min(1)[:, 2] > radius * 0.08) if plane else np.ones(len(e), bool)]
        gaps = np.linalg.norm(v[e[:, 0]] - v[e[:, 1]], axis=1).sum() / (2 * np.pi * radius)
        if gaps > 2.5:
            notes.append("- PATCHY SURFACE: large parts have too little pattern to measure. A matt spray, some chalk dust or more light helps")
    box = mesh.get_minimal_oriented_bounding_box()
    dims = np.sort(box.extent)[::-1]
    if longest:
        k = longest / dims[0]
        mesh.scale(k, np.zeros(3))
        if scale:
            notes.append(f"- Scaled by {k:.4f} to the length you measured. The lenses alone were {abs(1 / k - 1) * 100:.1f} % off")
        dims, voxel = dims * k, voxel * k
    elif not scale:
        notes.append("- NO REAL SIZE: the distance between the lenses is not known here. Measure the longest side and run again with --longest-mm")
    mesh.compute_vertex_normals()
    o3d.io.write_triangle_mesh(str(out / "model.ply"), mesh)
    o3d.io.write_triangle_mesh(str(out / "model.stl"), mesh)
    preview(mesh, out / "preview.png")

    unit = "mm" if scale or longest else "units"
    report = [
        f"# {scan['name']}", "",
        f"Object: **{dims[0]:.1f} x {dims[1]:.1f} x {dims[2]:.1f} {unit}**, {len(mesh.triangles):,} triangles, {voxel:.2f} {unit} grid", "",
        "## Pictures", "", *notes,
        f"- Surface from {used} stereo pairs",
        f"- {len(soft)} of {len(shots)} pictures are clearly softer than the rest" + (f": {', '.join(soft[:12])}" if soft else ""), "",
        "## What the phone did", "", f"{scan['device']}, Object Scan {scan['app']}", "", *settings, "",
    ]
    (out / "report.md").write_text("\n".join(report), encoding="utf-8")
    log(f"Done: {out / 'model.ply'}")
    print("\n" + "\n".join(report))


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("scan", type=Path, help="ZIP from the app, or its unpacked folder")
    p.add_argument("--out", type=Path, help="folder for the results (default: next to the ZIP)")
    p.add_argument("--quality", choices=QUALITY, default="normal")
    p.add_argument("--longest-mm", type=float, help="longest side of the object, measured by hand, for an exact size")
    a = p.parse_args()
    if not a.scan.exists():
        sys.exit(f"Not found: {a.scan}")
    try:
        run(a.scan, a.out or a.scan.with_name(a.scan.stem + "-model"), a.quality, a.longest_mm)
    except Problem as e:
        sys.exit(f"Stopped: {e}")


if __name__ == "__main__":
    main()
