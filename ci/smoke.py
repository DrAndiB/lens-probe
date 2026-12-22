"""Drives Object Scan in an Android emulator the way a person would, and takes pictures of the screen."""
import base64
import os
import re
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

import cv2

SCAN, OUT = Path(sys.argv[1]), Path(sys.argv[2])
APP = "lu.andreasbraun.objectscan.debug"
SDK = Path(os.environ["ANDROID_HOME"])
IMAGE = "system-images;android-35;google_apis;x86_64"
ADB = str(SDK / "platform-tools/adb")
OUT.mkdir(exist_ok=True)
# Both tools must look for the virtual phone in the same place
home = Path(tempfile.gettempdir()) / "avd"
home.mkdir(exist_ok=True)
os.environ["ANDROID_AVD_HOME"] = str(home)


def adb(*args, check=True, **kw):
    return subprocess.run([ADB, *args], check=check, capture_output=True, text=kw.pop("text", True), timeout=kw.pop("timeout", 120), **kw).stdout


def shot(name):
    (OUT / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", text=False))
    # A small copy goes into the log, for anyone who can read the log but not the stored files
    img = cv2.imread(str(OUT / f"{name}.png"))
    small = cv2.imencode(".jpg", cv2.resize(img, None, fx=0.5, fy=0.5, interpolation=cv2.INTER_AREA), [cv2.IMWRITE_JPEG_QUALITY, 70])[1]
    text = base64.b64encode(small.tobytes()).decode()
    for i in range(0, len(text), 4000):
        print(f"SHOT {name} {text[i:i + 4000]}")
    print("screenshot", name, flush=True)


def texts():
    adb("shell", "rm", "-f", "/sdcard/ui.xml", check=False)
    for _ in range(5):
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml", check=False)
        try:
            root = ET.fromstring(adb("exec-out", "cat", "/sdcard/ui.xml", check=False))
            return [(n.get("text") or n.get("content-desc"), n.get("bounds")) for n in root.iter("node") if n.get("text") or n.get("content-desc")]
        except ET.ParseError:
            time.sleep(1)
    return []


def find(wanted):
    return next((b for t, b in texts() if wanted in t), None)


def tap(wanted, scroll=True):
    for _ in range(4):
        b = find(wanted)
        if b:
            x0, y0, x1, y1 = map(int, re.findall(r"\d+", b))
            adb("shell", "input", "tap", str((x0 + x1) // 2), str((y0 + y1) // 2))
            time.sleep(1.5)
            return
        if scroll:
            adb("shell", "input", "swipe", "500", "1900", "500", "1100", "300")
            time.sleep(1)
    fail(f"'{wanted}' is not on the screen: {[t for t, _ in texts()]}")


def fail(why):
    shot("failed")
    print(adb("logcat", "-d", "-b", "crash", check=False)[-6000:])
    print(adb("logcat", "-d", "-t", "3000", "--pid", adb("shell", "pidof", APP, check=False).strip() or "0", check=False)[-9000:])
    sys.exit("FAILED: " + why)


tools = SDK / "cmdline-tools/latest/bin"
for attempt in range(4):  # the download of the system image breaks now and then
    if subprocess.run([str(tools / "sdkmanager"), "--install", IMAGE, "emulator", "platform-tools"], input="y\n" * 20, text=True, stdout=subprocess.DEVNULL).returncode == 0:
        break
    time.sleep(10)
subprocess.run([str(tools / "avdmanager"), "create", "avd", "-n", "try", "-k", IMAGE, "-d", "pixel_6", "--force"], input="no\n", text=True, check=True, stdout=subprocess.DEVNULL)
emulator = subprocess.Popen([str(SDK / "emulator/emulator"), "-avd", "try", "-no-window", "-no-audio", "-no-boot-anim", "-no-snapshot", "-gpu", "swiftshader_indirect",
                             "-memory", "6144", "-cores", "4", "-partition-size", "4096"], stdout=open(OUT / "emulator.log", "w"), stderr=subprocess.STDOUT)
start = time.time()
while subprocess.run([ADB, "shell", "getprop", "sys.boot_completed"], capture_output=True, text=True).stdout.strip() != "1":
    if emulator.poll() is not None or time.time() - start > 420:
        sys.exit("FAILED: the emulator did not start\n" + (OUT / "emulator.log").read_text()[-4000:])
    time.sleep(3)
time.sleep(8)
print(f"emulator is up after {time.time() - start:.0f} s", flush=True)
adb("install", "-r", "scanner/build/outputs/apk/debug/scanner-debug.apk")

adb("shell", "am", "start", "-W", "-n", f"{APP}/lu.andreasbraun.objectscan.MainActivity")
time.sleep(4)
shot("1-first-start")
adb("shell", "am", "force-stop", APP)
adb("shell", "pm", "grant", APP, "android.permission.CAMERA")

def start_app():
    adb("shell", "am", "start", "-W", "-n", f"{APP}/lu.andreasbraun.objectscan.MainActivity")
    time.sleep(4)


# The sound setting must survive a restart
start_app()
tap("Shutter sound")
if not find("only vibrates"):
    fail("the sound can't be switched off")
adb("shell", "am", "force-stop", APP)
start_app()
shot("1b-sound-off")
if not find("only vibrates"):
    fail("the sound setting was forgotten")


def crash_and_report(name, making=False):
    """Kills the app the way an error in the C++ part would, and checks that it can tell what happened."""
    pid = adb("shell", "pidof", APP).strip()
    adb("shell", f"run-as {APP} kill -11 {pid}")
    time.sleep(8)
    if adb("shell", "pidof", APP, check=False).strip() == pid:
        fail("the app survived the crash test")
    start_app()
    shot(name)
    if not find("closed unexpectedly"):
        fail(f"the crash was not noticed: {[t for t, _ in texts()]}")
    tap("Share report")
    time.sleep(3)
    adb("shell", "input", "keyevent", "4")
    time.sleep(2)
    text = adb("shell", "cat /sdcard/Download/ObjectScan/object-scan-report*.txt")
    print(text[:2500], "\n[...]\n", text[text.index("WHY THE APP CLOSED") - 700:][:2500])
    if making and "searches and" not in text:
        fail("the report does not show the interrupted model run")
    adb("shell", "rm /sdcard/Download/ObjectScan/object-scan-report*.txt", check=False)
    tap("Dismiss")
    if find("closed unexpectedly"):
        fail("the notice does not go away")


crash_and_report("1c-after-crash")
adb("shell", "am", "force-stop", APP)
if not SCAN.exists():
    print("ALL STEPS DONE (quick, without making a model)")
    sys.exit()

with tempfile.TemporaryDirectory() as t:
    zipfile.ZipFile(SCAN).extractall(t)
    adb("push", f"{t}/{SCAN.stem}", "/data/local/tmp/")
adb("shell", f"run-as {APP} mkdir -p files/scans && run-as {APP} cp -r /data/local/tmp/{SCAN.stem} files/scans/")
adb("logcat", "-c", check=False)
adb("shell", "am", "start", "-W", "-n", f"{APP}/lu.andreasbraun.objectscan.MainActivity")
time.sleep(4)
shot("2-home")
tap("22.12.2026")
shot("3-scan")

# A crash in the middle of the work
tap("Make the model")
time.sleep(12)
crash_and_report("3b-crash-while-making", making=True)
tap("22.12.2026")

# Stopping must work, and a second start as well. While the progress bar moves, the screen can't be
# searched for the Stop button, but it always sits in the same place: below the bar.
stop_button = (180, 751)
tap("Make the model")
time.sleep(6)
x, y = stop_button
adb("shell", "input", "tap", str(x), str(y))
time.sleep(6)
if not find("Make the model"):
    fail("Stop did not bring the button back")
tap("Make the model")
start = time.time()
while True:
    if adb("shell", f"run-as {APP} ls files/scans/{SCAN.stem}/model.json", check=False).strip().endswith("model.json"):
        break
    if adb("shell", "pidof", APP, check=False).strip() == "":
        fail("the app crashed")
    if int(time.time() - start) % 60 > 55 and find("Make the model"):
        fail(f"no model: {[t for t, _ in texts()]}")
    if time.time() - start > 1200:
        fail("too slow")
    if 20 < time.time() - start < 24:
        shot("4-making")
    time.sleep(3)
print(f"model made in {time.time() - start:.0f} s", flush=True)
time.sleep(2)
shot("5-model")
adb("shell", "input", "swipe", "300", "700", "800", "850", "400")
time.sleep(1)
tap("Shape only")
adb("shell", "input", "swipe", "500", "900", "500", "1500", "300")
time.sleep(1)
shot("6-turned-shape-only")
tap("Details")
adb("shell", "input", "swipe", "500", "1900", "500", "700", "300")
time.sleep(1)
shot("7-details")
print("\n".join(t for t, _ in texts()))
tap("Share for printing")
time.sleep(3)
shot("8-share")
adb("shell", "input", "keyevent", "4")
print(adb("shell", "ls", "-la", "/sdcard/Download/ObjectScan"))
for f in ("model.stl", "model.ply", "model.json"):
    data = adb("exec-out", "run-as", APP, "cat", f"files/scans/{SCAN.stem}/{f}", text=False)
    (OUT / f).write_bytes(data)
print(adb("logcat", "-d", "-b", "crash", check=False)[-3000:])
print("ALL STEPS DONE")
