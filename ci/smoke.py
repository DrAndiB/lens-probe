"""Drives Object Scan in an Android emulator the way a person would, and takes pictures of the screen."""
import os
import re
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

SCAN, OUT = Path(sys.argv[1]), Path(sys.argv[2])
APP = "lu.andreasbraun.objectscan.debug"
SDK = Path(os.environ["ANDROID_HOME"])
IMAGE = "system-images;android-35;google_apis;x86_64"
ADB = str(SDK / "platform-tools/adb")
OUT.mkdir(exist_ok=True)


def adb(*args, check=True, **kw):
    return subprocess.run([ADB, *args], check=check, capture_output=True, text=kw.pop("text", True), **kw).stdout


def shot(name):
    (OUT / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", text=False))
    print("screenshot", name, flush=True)


def texts():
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
    print(adb("logcat", "-d", "-t", "150", check=False)[-9000:])
    sys.exit("FAILED: " + why)


tools = SDK / "cmdline-tools/latest/bin"
subprocess.run([str(tools / "sdkmanager"), "--install", IMAGE, "emulator", "platform-tools"], input="y\n" * 20, text=True, check=True, stdout=subprocess.DEVNULL)
subprocess.run([str(tools / "avdmanager"), "create", "avd", "-n", "try", "-k", IMAGE, "-d", "pixel_6", "--force"], input="no\n", text=True, check=True, stdout=subprocess.DEVNULL)
subprocess.Popen([str(SDK / "emulator/emulator"), "-avd", "try", "-no-window", "-no-audio", "-no-boot-anim", "-no-snapshot", "-gpu", "swiftshader_indirect", "-memory", "6144", "-cores", "4"],
                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
adb("wait-for-device")
for _ in range(150):
    if adb("shell", "getprop", "sys.boot_completed", check=False).strip() == "1":
        break
    time.sleep(2)
time.sleep(8)
print("emulator is up", flush=True)
adb("install", "-r", "scanner/build/outputs/apk/debug/scanner-debug.apk")

adb("shell", "am", "start", "-W", "-n", f"{APP}/lu.andreasbraun.objectscan.MainActivity")
time.sleep(4)
shot("1-first-start")
adb("shell", "am", "force-stop", APP)
adb("shell", "pm", "grant", APP, "android.permission.CAMERA")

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

# Stopping must work, and a second start as well
tap("Make the model")
time.sleep(6)
tap("Stop")
time.sleep(5)
if not find("Make the model"):
    fail("Stop did not bring the button back")
tap("Make the model")
start = time.time()
while True:
    seen = [t for t, _ in texts()]
    if any("Length, width and height" in t for t in seen):
        break
    if adb("shell", "pidof", APP, check=False).strip() == "":
        fail("the app crashed")
    if any("Make the model" == t for t in seen):
        fail(f"no model: {seen}")
    if time.time() - start > 1200:
        fail(f"too slow: {seen}")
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
