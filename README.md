# TimeLapse

Create high-quality timelapse videos from existing videos or a series of photos. The app blends frames over time, stabilizes shaky footage, and exports the result as a video or a still image.

In plain terms: an effect is applied across a span of N frames at once, not to each frame on its own. That is what smooths moving water, cuts noise, and gives the long-exposure look.

Version 3.1 adds camera RAW input, more save formats, frame export, and new ways to get media in. The app has four tabs: Media, Adjust, Effects and Save.

## What's new in 3.1.0

**RAW input.**
DNG and other camera raw files open now. (Output stays RGB, not raw. The pixels are already changed, so the original sensor data can't be rebuilt.)

**Supports multiple output formats: DNG, TIFF, PNG, JPEG.**

**Share from any app: photos, videos or RAW files, straight into TimeLapse.**

**Now you can save any selected frame, or all frames, as individual images.**
Effects already applied.

**MP4s render fully.**
Some MP4 and fMP4 clips used to stop early. Fixed.

**Hold to compare.**
Press and hold for the original, release for the result. Works on image sequences now. Stabilization got a smoothing slider too.

**Undo/redo added in mask editor.**

**Pick up where you left off.**
Your last selection comes back on reopen. A missing file no longer fails the whole batch.

**Bug fixes and stability improvements.**

## Download

The APK is on the [releases page](https://github.com/ksrujankanth/TimeLapse/releases/latest). Download it on the phone and open it. Android will ask you to allow installing from your browser or file manager.

Requirements: Android 10 (API 29) or newer, arm64 or armeabi-v7a.

![Original frame compared with an average stack](screenshots/before-after.gif)

The GIF shows an original frame and the same clip after an average stack. The moving water smooths out and the noise drops.

<p>
  <img src="screenshots/03-effects.jpg" width="49%" alt="Effect picker">
  <img src="screenshots/05-save-export.jpg" width="49%" alt="Save screen">
</p>

**Media.** Load a video, an image sequence, or a folder. The last source can be reopened from the same screen. You can also share photos or videos into TimeLapse from any other app, including RAW files.

**Camera RAW.** Load DNG, CR2/CR3, NEF, ARW, ORF, RW2, RAF and other camera RAW files. LibRaw demosaics them with the camera white balance and orientation, and Super Resolution uses the full 16-bit samples. Saved stills are processed RGB, not camera raw.

**Effects.** Average stack, motion blur, light trails, lighten average, long exposure (sum), HDR, median cleanup, motion extraction, transition, super resolution and Clean Stack. Clean Stack blends 8 to 30 photos into one cleaner image. Each effect is previewed as a live animation in the picker. Pick one, set the stack length, and apply it.

**Save.** Export the rendered video, save the current frame, or export all rendered frames as individual images. Frames are saved with the effect, transform, stabilization, trim and input speed already applied. Stills can be written as JPEG, PNG, 16-bit TIFF or a 16-bit linear RGB DNG.

**Adjust.** Stabilization has a smoothing slider. The mask editor keeps a subject still while the rest of the frame is aligned, and now has undo and redo.

<p>
  <img src="screenshots/07-rendering.jpg" width="49%" alt="Rendering progress">
  <img src="screenshots/06-empty-state.jpg" width="49%" alt="Media screen">
</p>

**Rendering.** Live progress with frame counts, cancellable at any time.

<p align="center">
  <img src="screenshots/04-mask-editor.jpg" width="49%" alt="Mask editor">
</p>

## Build

Open the project in Android Studio, or run:

    gradlew.bat assembleDebug

Android SDK 34 and NDK 27.1 are required. The OpenCV module is included in the repo.

## License and credits

MIT License. Credit is appreciated but not required. If you fork this or ship a modified build, a link back to [this repository](https://github.com/ksrujankanth/TimeLapse) is enough.

TimeLapse up to 1.5 was written by dan, who started the project. Versions 2.0 and later were written by [ksrujankanth](https://github.com/ksrujankanth).

The OpenCV module bundled in `opencv/` is Apache 2.0, not MIT. See [LICENSE](LICENSE) for the full text, the attribution request, and the third-party notices.
