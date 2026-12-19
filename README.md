# CinéCam

CinéCam is an offline-first Android camera app with cinematic looks and on-device AI super-resolution. The camera, image processing, and ESRGAN model run on the phone; photos are not sent to a server.

## Android

- Minimum version: Android 8.0 (API 26).
- The app requests camera access only when the camera is opened. Gallery imports use Android's image picker.
- After taking or importing a photo, the bundled ESRGAN model automatically enhances it locally by up to 4×.
- To keep processing practical on phones, the model input is capped at 960 pixels on its longest edge. Output dimensions are up to 3840 pixels on the longest edge.
- This is a super-resolution model, not a generative retouching tool. AI upscaling can synthesize details that were not present in the original.

## Build the APK

The GitHub Actions workflow builds a debug APK on pushes and pull requests to `main`. Download the `CineCam-debug-apk` artifact from the completed workflow run, install `app-debug.apk`, and allow installation from that source on the phone.

To build locally, install JDK 17, Android SDK Platform 35, and Gradle 8.9, then run:

```sh
gradle -p android :app:assembleDebug
```

The output is `android/app/build/outputs/apk/debug/app-debug.apk`. The debug APK is signed with Android's debug key; a release APK signed with a distribution key is not produced by this workflow.

## AI model

The app bundles the distilled ESRGAN TensorFlow Lite model from captain-pool/GSOC. Model attribution and license are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
