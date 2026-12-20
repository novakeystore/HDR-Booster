# HDR Booster — Android source project

Native Kotlin + Jetpack Compose project for the RET black-and-gold HDR Booster app.

## Current source capabilities
- Opens Android's system picker restricted to videos.
- Video first-frame preview and duration reading.
- 4K / 1080p target sizing, HEVC encoding request, bitrate selection and estimated file size.
- Requests 60 fps output ceiling (does not interpolate lower-frame-rate sources).
- Media3 Transformer export and saves completed MP4 files to Movies/HDR Booster.
- Export progress and error feedback.

## Important limitations
- HDR_MODE_KEEP_HDR preserves HDR from HDR input only when the Android version, source format, and device encoder support HDR editing. It can fall back to SDR.
- SDR-to-HDR10 conversion and HDR-safe peak-brightness processing are not implemented.
- The app does not verify final HDR10 metadata before marking an export complete.
- Device encoders may adjust requested bitrate and frame rate.
- Source has not yet been built or tested on a physical Android device. Do not treat this as a verified HDR10 mastering app or finished APK.

## Build
Android Studio with Android SDK 35 and JDK 17 is required.