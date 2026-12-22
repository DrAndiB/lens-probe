# Object Scan and Lens Probe

A 3D scanner for small objects, built for the Galaxy S26 Ultra. The phone takes the pictures and makes the model itself, or hands the pictures to a PC.

```mermaid
flowchart LR
    A[Object Scan app<br/>main lens or 3x + ultrawide] --> P[On the phone<br/>core/ in C++]
    A -->|one ZIP| B[Shared folder<br/>or cable]
    B --> C[On a PC<br/>scan3d.py]
    P --> D[model.stl, model.ply<br/>with real size]
    C --> D
```

## Object Scan (`scanner/`)

- Runs the main lens (or the 3x) and the ultrawide at the same time, both at full size. The first gives the shape, the second helps with orientation and gives the real size.
- Fixes focus, exposure and white balance, then checks in the phone's own report that they really stay fixed.
- Guides the person around the object and takes each picture by itself as soon as the view is new, the phone is still and the picture is sharp.
- Saves a description of every picture: angles, focus, exposure, time stamps and the lens calibration.

Tips: bright, even light; the object on a printed page or newspaper; walk around the object instead of turning it. Shiny, transparent or plain surfaces need a matt spray.

## The model on the phone (`core/`)

Open a saved scan and tap **Make the model**. The app then shows it in 3D and shares it as STL (closed, for printing) or PLY (with colours).

Plain C++ without outside libraries: SIFT points, matching guided by the motion sensors, one joint solution for all camera positions followed by bundle adjustment, scale from the known distance between the two lenses, semi-global stereo matching, and a signed distance volume for the surface.

## The model on a PC (`pc/`)

```powershell
py -3 -m venv .venv
.venv\Scripts\python -m pip install -r pc\requirements.txt
.venv\Scripts\python pc\scan3d.py "C:\path\to\scan-20261222-134501.zip"
```

Or open this folder in Claude Code and say "process my latest scan": [CLAUDE.md](CLAUDE.md) holds the instructions.

It finds the position of every picture (COLMAP), takes the scale from the known distance between the two lenses, measures the surface with stereo pairs and merges them (Open3D). No graphics card is needed.

## Lens Probe (`app/`)

Finds out what a phone's rear cameras offer to other apps: which lenses can be used, whether there is factory calibration, whether RAW works, and which pairs can stream together. It tests with real pictures instead of trusting the phone's promises.

## Privacy

Neither app has internet access. Pictures leave the phone only through the share menu.

## Build

**Try the app in an emulator** (Actions tab, or a push to a `try/...` branch) installs Object Scan in an emulator, makes a model from a simulated scan and keeps screenshots.

GitHub Actions runs the unit tests, builds signed release APKs on every push to `main` and publishes them under **Releases** (the five newest builds are kept).

The signing setup is the same as in the Moderator Timer: optional repository secrets `SIGNING_KEYSTORE_B64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`; without them the committed CI key is used so updates install over each other.
