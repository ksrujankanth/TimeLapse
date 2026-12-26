# TimeLapse

TimeLapse turns a video or a folder of photos into a smoother timelapse, a long exposure, a cleaner still, or a larger image. Everything runs on the phone.

Most timelapse apps simply speed a video up. TimeLapse works on the frames themselves. An effect reads a group of frames at once instead of one frame at a time. That is how it smooths moving water, removes sensor noise, makes light trails, and gives a long-exposure look without a slow shutter.

## What you can do

- Open a video, an image sequence, a folder, or camera RAW files. Shared photos and videos from other apps open here too.
- Crop, rotate, stabilize, and mask a moving subject so it stays still while the rest of the frame is aligned.
- Blend a window of frames with average, median, HDR, light trails, motion blur, long exposure, Clean Stack, Star Stack, or Super Resolution.
- Export the rendered video, save a still, or export any frame or every frame as an image.

## The four tabs

**Media.** Load a video, an image sequence, or a folder. The last source reopens when you come back. You can also share photos, videos, or RAW files into TimeLapse from any other app.

**Adjust.** Trim the clip, crop, rotate, and stabilize. Stabilization tracks the scene for handheld clips or the stars for night sky. Pick Crop to fill, Fixed frame, or Expand canvas for the output. The mask editor lets you paint over a moving subject so it does not pull the alignment around. It has undo and redo.

**Effects.** An effect blends several frames into each output frame. Average, motion blur, lighten average, and sum smooth water and create long exposures. Median and darken cut noise and remove moving people. Clean Stack blends 8 to 30 photos or video frames into one cleaner still. Star Stack combines a night burst into one deep-sky still. Light trails, HDR, motion extraction, and transition add creative looks. Super Resolution combines a burst into a larger image.

**Save.** Export the video with FPS, bitrate, and H.265 when the phone supports it. Save the current frame as a still, or export all rendered frames as separate images. Stills can be JPEG, PNG, 16-bit TIFF, or a 16-bit linear DNG.

## Files and formats

Input: MP4 and other common video files, JPEG/PNG/TIFF image sequences, folders, and camera RAW (DNG, CR2/CR3, NEF, ARW, ORF, RW2, RAF, and more). 16-bit TIFF and PNG keep their precision through Super Resolution.

Output: MP4 video (H.264, or H.265 when supported), JPEG, PNG, 16-bit TIFF, and 16-bit linear RGB DNG. A DNG saved from a camera RAW file keeps the camera make, model, and capture EXIF. It is processed RGB, not the original sensor data.

## Screenshots

![Original frame compared with an average stack](screenshots/before-after.gif)

The GIF shows an original frame and the same clip after an average stack. The moving water smooths out and the noise drops.

<p>
  <img src="screenshots/03-effects.jpg" width="49%" alt="Effect picker">
  <img src="screenshots/05-save-export.jpg" width="49%" alt="Save screen">
</p>

<p align="center">
  <img src="screenshots/04-mask-editor.jpg" width="49%" alt="Mask editor">
</p>

## Download

The APK is on the [releases page](https://github.com/ksrujankanth/TimeLapse/releases/latest). Download it on the phone and open it. Android will ask you to allow installing from your browser or file manager.

Requirements: Android 10 (API 29) or newer, arm64 or armeabi-v7a.

The same page has the source archive as a zip or tar.gz. Build it with Android Studio if you want to compile it yourself.

## Build

Open the project in Android Studio, or run:

    gradlew.bat assembleDebug

Android SDK 34 and NDK 27.1 are required. The OpenCV module is included in the repo.

## License and credits

MIT License. Credit is appreciated but not required. If you fork this or ship a modified build, a link back to [this repository](https://github.com/ksrujankanth/TimeLapse) is enough.

TimeLapse up to 1.5 was written by dan, who started the project. Versions 2.0 and later were written by [ksrujankanth](https://github.com/ksrujankanth).

The OpenCV module bundled in `opencv/` is Apache 2.0, not MIT. See [LICENSE](LICENSE) for the full text, the attribution request, and the third-party notices.
