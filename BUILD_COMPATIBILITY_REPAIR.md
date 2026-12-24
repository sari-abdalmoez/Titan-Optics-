Titan Optics v26.3.12 — Build compatibility repair

Changes:
- Updated the GitHub Actions Gradle installation from 8.7 to 8.14.4. The root build already pins Android Gradle Plugin 8.6.1 and Kotlin Gradle Plugin 2.4.21; those versions are kept unchanged.
- Kept LiteRT 2.3.0, Java/JVM 17, compileSdk 35, NDK 27.2.12479018, and CMake 3.22.1 unchanged.
- No camera preview, camera lifecycle, or video source files were modified by this compatibility patch.

Verification evidence:
- GitHub Actions run #80 for the v26.3.12 RAW HDR Kotlin compilation commit completed Unit tests, Build debug APK, Verify APK, and Upload APK successfully using Gradle 8.14.4.
- The ZIP archive was re-opened and passed zipfile.testzip() after modification.
- This environment does not contain Gradle or the Android SDK, so a fresh APK was not built from this exact modified ZIP. The successful run #80 verifies the matching v26.3.12 repository build configuration, not this exact photo-processing-patched archive.
