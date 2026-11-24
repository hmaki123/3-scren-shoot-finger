# 3-Finger Shot

Fast, flagship Android screenshot, long-scroll capture, Smart Screen Lens, and region screen recorder powered by a low-overhead Accessibility Service.

## Key Features

- **3-Finger Swipe Down Screenshot** with authentic **OPPO ColorOS** capture animation: crisp white edge/shutter flash, pure-white Polaroid frame lift, fluid curved shrink-and-glide into the side preview thumbnail, and smooth action dock reveal.
- **Zero-Copy GPU Fast Path & Startup Prewarm**: renders captured `HardwareBuffer` bitmaps directly on the GPU with pre-compiled shaders and SurfaceFlinger capture warmup so Shot #1 matches Shot #2+ speed.
- **Press & Hold to Copy Screenshot**: long-press (`380ms`) on the floating preview thumbnail to copy the lossless PNG screenshot directly to the system clipboard via `FileProvider`, with haptic confirmation and an Obsidian Glass `"Screenshot copied"` popup pill.
- **Floating Studio Dock**: instant Share, Crop/Draw/Privacy Blur editor, Long Scrolling Screenshot, and Region/Full Screen Recorder.
- **3-Finger Swipe Up — Smart Screen Lens**: on-screen OCR translation (EN -> AR) and smart extraction for phone numbers, WhatsApp, links, and EGP currency conversion.
- **Bank Mode Guardian (InstaPay Safe)**: auto-pauses accessibility when banking apps open and auto-resumes when closed.
- **Full English & Arabic (`values-ar`) Localization**.

## Build & Run

```bash
# Run unit tests
./gradlew :threefingershot:testDebugUnitTest

# Build debug APK
./gradlew :threefingershot:assembleDebug

# Install directly on a connected Android device
adb install -r threefingershot/build/outputs/apk/debug/threefingershot-debug.apk
```
