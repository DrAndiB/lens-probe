# Lens Probe

A small Android app that finds out what a phone's rear cameras offer to other apps. It was written to decide how a 3D object scanner could be built for the Galaxy S26 Ultra, but runs on any phone with Android 12 or newer.

No internet permission. It saves no pictures; results leave the phone only through the Share or Copy button.

## What it answers

- **Which lenses can an app use?** It reads every camera ID, including lenses inside a logical camera and IDs that are missing from the official list, and merges IDs that lead to the same lens.
- **Is there factory calibration?** Intrinsics, distortion and lens positions, and whether the values look measured or are just textbook values.
- **Does RAW work?** Tested by taking RAW frames, not by trusting the phone's promise.
- **Which pairs can stream together?** Each pair runs at preview size, at full size and in RAW. The app checks that the frames come from the right lens and how far apart in time they are.
- **Can focus, exposure and the stabiliser be locked?**

## How the pair test works

For each pair, it tries these ways until one works:

1. both lenses as physical streams inside one logical camera (`OutputConfiguration.setPhysicalCameraId`)
2. two cameras opened side by side
3. unlisted camera IDs

## Build

GitHub Actions runs the unit tests, builds a signed release APK on every push to `main` and publishes it under **Releases** (the five newest builds are kept).

Local build: `./gradlew assembleRelease` (Android SDK required).

The signing setup is the same as in the Moderator Timer: optional repository secrets `SIGNING_KEYSTORE_B64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`; without them the committed CI key is used so updates install over each other.
