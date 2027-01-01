# RawCam

A camera app that uses only Android's Camera2 API. The only added library is Google ML Kit (code and text scanning), from Google's Maven repository. Needs Android 13 or newer.
- Photo: JPEG, plus DNG (RAW) where the lens offers it.
- MAX MP: the biggest JPEG size the phone offers to apps (no RAW in this mode).
- Lens buttons, zoom slider, macro focus, flash (off, auto, on, torch).
- Video: MP4 up to 4K, 30 fps, with sound if the microphone is allowed.

- Output format: JPEG, HEIF, JPEG+RAW or RAW.
- Tap to focus, pinch to zoom, swipe for photo/video, volume keys as shutter.
- Timer, grid, exposure, camera flip and last-shot preview.

- QR and barcode scanner and text reader: copy, share, open link or search Google.
- Basic panorama (turn left to right; preview resolution).
- Settings: colour looks, processing, JPEG quality, white balance, video size,
  stabilisation, shutter sound, level line.

- Phone report: camera details, app messages and last crash, saved to Download/RawCam.

- Grouped controls: capture, exposure and focus, tools.
- Pro: manual ISO, shutter speed and focus. Long press the preview to lock focus and exposure.

- Detail mode: merges 6 frames to reduce noise (hold still; JPEG only).
- Text and code results: read aloud, dial, email, open link.

- Settings > Detail mode output > 2x upscale: multi-frame super-resolution of the centre.

- Video modes: 4K 30, 1440p 30, 1080p 60/30, 720p 30, where the camera supports them.
- Battery: the camera switches off after 60 seconds without a touch.

- Swipe up or down on the preview to change brightness.

Files go to DCIM/RawCam.

## Build with Android Studio
1. Install Android Studio from https://developer.android.com/studio
2. Unzip this folder, then File > Open and choose it.
3. Turn on USB debugging on the phone, connect it, press Run.

## Build without a PC toolchain
1. Create a GitHub repository and upload these files, keeping the folders
   (including the hidden .github folder).
2. Open Actions > Build APK and wait for it to finish.
3. Download the RawCam-apk artifact, unzip it, and install the APK.

## What to expect
- The top of the screen shows the camera ID, hardware level and sizes your phone offers.
- DNG has no tone mapping or sharpening applied by the app's pipeline. Open it in a RAW editor.
  It can look flat, dark or noisy next to the stock camera app.
- The JPEG still passes through the phone's image processor. The app switches off
  noise reduction, edge sharpening and effects where the phone allows it.
- Some makers give other apps fewer pixels or fewer lenses than their own camera app.
