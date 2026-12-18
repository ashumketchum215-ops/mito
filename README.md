# MobileVideoEditor-Android

A modular, hardware-accelerated Android video editor built with Kotlin, Jetpack Compose, OpenGL ES 3.0, and `MediaCodec`/`MediaMuxer`.

## Project Architecture & Modules

- `:app` — Application entry point (`MainActivity.kt`, `AndroidManifest.xml`), Compose theme, and project bootstrap
- `:core:storage` — Atomic `project.json` manifest persistence, media asset workspace management, and reusable color grade / motion template export (`ProjectStorageManager.kt`, `LutAndPresetExportManager.kt`)
- `:core:render` — OpenGL ES 3.0 multi-layer compositor, custom GLSL 300 es shader effects, Adobe `.cube` 3D LUT texture sampling, AI color matching, and kinetic motion graphics (`GlRenderEngine.kt`, `GlRenderEngineLutExtension.kt`, `LutAndColorMatchEngine.kt`, `MotionGraphicsEngine.kt`)
- `:core:media` — Multi-track 48 kHz stereo float32 PCM audio decoder/mixer, H.264/AAC hardware MP4 export pipeline, background proxy generation & scene-cut detection, multi-cam audio waveform sync, on-device speech-to-text captions, and collaborative proxy review (`MultiTrackAudioMixer.kt`, `VideoExportPipeline.kt`, `IntelligentBackgroundProcessor.kt`, `MultiCamSyncAndSpeechCaptions.kt`, `CollabReviewProxyManager.kt`)
- `:feature:editor` — Gesture-driven multi-track timeline canvas, context-sensitive quick-action toolbar, and dual-pane studio inspector (`VideoEditorScreen.kt`, `StudioInspectorAndToolbar.kt`, `EditorStudioIntegration.kt`)

---

## Prerequisites

- **JDK 17** (`java -version` should report 17.x)
- **Android SDK** with **Compile SDK 35** (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`) and Build-Tools 35.0.0+
- **Android Gradle Plugin (AGP) 8.7.2** & **Kotlin 2.0.21**
- **Git** and **zip** CLI utilities

---

## 1. Cloning the Repository

Clone an existing remote repository and inspect its directory structure:

```bash
# Clone via HTTPS (replace <your-org-or-username> with your repository URL)
git clone https://github.com/<your-org-or-username>/MobileVideoEditor-Android.git

# Enter the project directory
cd MobileVideoEditor-Android

# Verify modules and Gradle wrapper files
ls -la
```

If the source files were downloaded from Google Drive into a local directory rather than cloned from an existing remote:

```bash
mkdir -p MobileVideoEditor-Android
cd MobileVideoEditor-Android
# Place the downloaded module files into:
#   app/src/main/java/com/videoeditor/app/
#   core/storage/src/main/java/com/videoeditor/core/storage/
#   core/render/src/main/java/com/videoeditor/core/render/
#   core/media/src/main/java/com/videoeditor/core/media/
#   feature/editor/src/main/java/com/videoeditor/feature/editor/
```

---

## 2. Initializing Git

Initialize a fresh Git repository, configure a standard Android `.gitignore`, and create your initial commit:

```bash
# Initialize the local Git repository on the main branch
git init -b main

# Create a standard Android / Gradle .gitignore
cat << 'EOF' > .gitignore
*.iml
.gradle/
/local.properties
/.idea/
.DS_Store
/build/
*/build/
/captures/
.externalNativeBuild/
.cxx/
*.apk
*.aab
*.ap_
*.dex
EOF

# Stage all project files and create the initial commit
git add .
git commit -m "Initial commit: MobileVideoEditor-Android modular studio architecture"

# Optional: Link a remote repository and push
git remote add origin https://github.com/<your-org-or-username>/MobileVideoEditor-Android.git
git push -u origin main
```

---

## 3. Zipping the Project

Create a clean source archive excluding build outputs, Gradle caches, and Git metadata:

```bash
# Navigate to the parent directory of the project
cd ..

# Create a clean ZIP archive excluding build artifacts and caches
zip -r MobileVideoEditor-Android.zip MobileVideoEditor-Android \
  -x "MobileVideoEditor-Android/.git/*" \
  -x "MobileVideoEditor-Android/.gradle/*" \
  -x "MobileVideoEditor-Android/.idea/*" \
  -x "MobileVideoEditor-Android/**/build/*" \
  -x "MobileVideoEditor-Android/local.properties"

# Verify the created archive
ls -lh MobileVideoEditor-Android.zip
```

Alternatively, if Git is initialized, generate a clean repository archive directly from `HEAD`:

```bash
cd MobileVideoEditor-Android
git archive --format=zip --prefix=MobileVideoEditor-Android/ HEAD -o ../MobileVideoEditor-Android.zip
```

---

## 4. Compiling the Android APK

Ensure `ANDROID_HOME` (or `local.properties` with `sdk.dir=/path/to/Android/Sdk`) is configured, then build the APK from the terminal:

```bash
cd MobileVideoEditor-Android

# Make the Gradle wrapper executable (macOS / Linux)
chmod +x gradlew

# Configure Android SDK path if ANDROID_HOME is not set in your shell
echo "sdk.dir=${ANDROID_HOME:-$HOME/Android/Sdk}" > local.properties

# Clean and compile the Debug APK
./gradlew clean assembleDebug

# Locate the generated Debug APK
ls -lh app/build/outputs/apk/debug/app-debug.apk
```

### Installing on a Connected Device or Emulator (Optional)

```bash
# Verify device connection via ADB
adb devices

# Install the compiled Debug APK
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Building a Release APK (Optional)

```bash
# Compile an unsigned Release APK (or configure signingConfigs in app/build.gradle.kts)
./gradlew assembleRelease

# Locate the generated Release APK
ls -lh app/build/outputs/apk/release/
```
