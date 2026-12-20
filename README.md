# HDR Booster — Android source project

Native Kotlin + Jetpack Compose project for the RET black-and-gold HDR Booster app.

## Implemented in the current source
- Opens Android's system picker restricted to videos.
- Video first-frame preview and duration reading.
- Brightness adjustment is applied as a Media3 video-frame effect during export.
- 4K / 1080p target sizing, HEVC encoding request, bitrate selection and estimated file size.
- Requests 60 fps output (does not interpolate lower-frame-rate sources).
- Media3 Transformer export and saves completed MP4 files to Movies/HDR Booster.
- Export completion and error feedback.

## Important limitations — not yet a finished HDR10 conversion app
- The brightness control is a general brightness lift, not a calibrated HDR peak-luminance control.
- SDR-to-HDR10 conversion / HDR10 tone mapping is not implemented. HEVC encoding alone does not make an SDR video HDR10.
- HDR input preservation depends on Media3, Android version, source format, and device encoder support; final HDR10 metadata is not verified.
- Device encoders may adjust requested bitrate and frame rate.
- No physical-device runtime test has been completed. A successful CI build only confirms compilation.

## Build
Android Studio with Android SDK 35 and JDK 17 is required.
