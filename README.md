# Subtitle Burner (Android)

Burns subtitles into a video on your phone. Choose video + subtitle, set font size / quality /
speed / output name, press Start. Output goes to Movies/SubtitleBurner. Runs as a foreground
service, so it keeps working with the screen off.

## Build the APK without installing anything (GitHub Actions)
1. Create a new GitHub repository and upload everything in this folder (keep the `.github` folder).
2. Open the repo > Actions tab > "Build APK" > Run workflow (or just push).
3. When it finishes (about 5 minutes), open the run and download the artifact `SubtitleBurner-apk`.
4. Unzip it, copy `app-debug.apk` to the phone, and install it (allow "install unknown apps").

## Or build with Android Studio
Open this folder in Android Studio, let it sync, then Build > Build APK(s).

## If the build or FFmpeg fails
The only fragile part is the FFmpeg library in `app/build.gradle.kts` (FFmpegKit was retired,
so the library is a community fork). When the app opens, the second line on screen shows
which FFmpeg features were found: subtitles / x264 / x265 / hardware.

- Build error "Could not resolve ...": the dependency line is wrong or unavailable. Search GitHub
  for a maintained FFmpegKit fork with a "full-gpl" Android .aar, put the .aar in `app/libs/`, and
  use the alternative lines in `app/build.gradle.kts`.
- "subtitles MISSING": that library build has no libass. Use a "full-gpl" build.
- "x265 MISSING": H.265 will not work; use H.264 or a "full-gpl" build.
Send me the exact error text and I will adjust the project.

## Fonts
The app bundles the Tajawal font (SIL Open Font License, see `app/src/main/assets/fonts/Tajawal-OFL.txt`)
because Android has no usable font configuration for FFmpeg's subtitle renderer. It covers Arabic and Latin text.

## Convert only
Tick "Convert only (no subtitles)" to use the app as a plain video converter
(codec, quality, speed, resolution, hardware encoding all still apply; audio becomes AAC stereo).
