# Object Scan and Lens Probe

Two Android apps (Kotlin + Compose) and a PC script that together form a 3D object scanner for the Galaxy S26 Ultra.

- `scanner/`: **Object Scan**, the capture app. Exports `scan-YYYYMMDD-HHMMSS.zip` to Downloads/ObjectScan on the phone.
- `app/`: **Lens Probe**, reports what the phone's cameras offer to apps.
- `cameras/`: code that both share.
- `core/`: C++ that makes the model on the phone (C interface in `scan3d.h`, bridge in `scanner/src/main/cpp/jni.cpp`, steps in `ModelMaker.kt`).
- `pc/scan3d.py`: turns a scan ZIP into a model with real dimensions on a PC. A separate implementation with COLMAP and Open3D, useful for a second opinion.
- `pc/phone_core.py`: runs `core/` on a PC with the pictures of a scan ZIP.

## Processing a scan

The person usually says something like "process my latest scan". The PC runs Windows, so use PowerShell.

1. Find the newest `scan-*.zip` in the folder they name. If they name none, look in their OneDrive folder and in Downloads, and say which file you took. Don't copy scans into this repository: it is public.
2. Set up once, from the repository folder (Python 3.10 to 3.13):

   ```powershell
   py -3 -m venv .venv
   .venv\Scripts\python -m pip install -r pc\requirements.txt
   ```

3. Run it. No graphics card is needed.

   ```powershell
   .venv\Scripts\python pc\scan3d.py "C:\path\to\scan-20261222-134501.zip"
   ```

   Options: `--quality fast|normal|fine`, `--longest-mm 96.5` (the longest side measured by hand, which makes the size exact), `--out FOLDER`.
4. Results are in `scan-...-model` next to the ZIP: `model.ply` (colours), `model.stl` (3D printing), `preview.png`, `report.md`.
5. Look at `preview.png` and read `report.md` before answering. Tell the person the size of the object, how it looks, and anything in the report that is in capitals.

`work/` inside the result folder holds the unpacked pictures and can be deleted afterwards.

## Reading the report

| In the report | Meaning | What to do |
| --- | --- | --- |
| Focus MOVED | The phone ignored the focus lock | Check the `lock` part of `scan.json`; the app needs another way to lock (`ScanCamera.freeze`) |
| Exposure CHANGED | Same for the light | As above |
| Distance between the lenses NOT steady | The lenses don't fire at the same moment | Use `--longest-mm` for the size and don't rely on the ultrawide |
| Calibration does NOT fit | The phone straightens or crops the pictures | Nothing, the script measures it instead |
| PATCHY SURFACE | The object is too plain or shiny in places | Matt spray, chalk dust, more light |
| Few pictures fitted | Blur, too little pattern, or gaps between pictures | Look at the pictures, then advise: more light, a printed page under the object, a matt spray for shiny or plain surfaces |

## Testing changes to the script

`pc/simulate_scan.py` renders a scan of an object whose exact shape is known (`--hard` for bad conditions). It needs gcc, so run it on Linux or WSL. Always check a change against it, because a plausible-looking model can still have the wrong size.

Reference, December 2026, `--quality normal`, simulated pictures at half the phone's resolution: typical surface error 0.04 mm and size within 0.1 % for the ordinary object; with `--hard --quality fast` 0.3 mm, about 80 % of the visible surface within 1 mm, and the note about a patchy surface.

`core/` has its own check, with the same simulated scans:

```bash
python pc/phone_core.py test-scan.zip out --reduce 2 --drift 5
```

`--reduce 2` searches half-size pictures as the app does, `--drift` makes the simulated motion sensor drift. Reference, December 2026, same scans as above: 0.05 mm and size within 0.1 % for the ordinary object; 0.2 mm, size within 0.5 % and the patchy note with `--hard`. After changes to `core/`, also build it once with `-fsanitize=address,undefined`: a memory error there closes the whole app.

## Building the apps

GitHub Actions builds both APKs on every push to `main` and publishes them under Releases. Pushing to another branch and starting the workflow by hand builds without publishing. `Try the app in an emulator` (push to a `try/...` branch) drives the app without its camera part and keeps screenshots. Logic without Android types is covered by unit tests in `app/src/test` and `scanner/src/test`.
