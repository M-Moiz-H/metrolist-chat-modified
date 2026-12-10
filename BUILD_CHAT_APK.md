# Building the Metrolist Chat Android APK

This source tree is an Android/Kotlin Multiplatform project. Editing Kotlin files alone does not produce an APK; the Android Gradle toolchain is required.

## Required build toolchain

Use the versions declared by this source tree:

- JDK 25 (Adoptium/Temurin; the Gradle toolchain requests Adoptium)
- Gradle Wrapper 9.9.3 (`gradle/wrapper/gradle-wrapper.properties`)
- Android Gradle Plugin 9.5.3
- Android SDK Platform 37.2 (compile SDK)
- Android NDK 30.0.16248370
- Internet access for the first build so Gradle can download dependencies, including the WebRTC Android AAR

The project targets Android API 37 and supports minSdk 24.

## Build a debug APK

From the repository root, run:

```bash
bash gradlew :androidApp:assembleDebug --no-daemon
```

On a desktop shell where `gradlew` is executable, this also works:

```bash
./gradlew :androidApp:assembleDebug --no-daemon
```

The debug APK is normally written under:

```text
androidApp/build/outputs/apk/debug/
```

Use the APK file produced in that directory; the exact filename may vary with the project configuration.

## Android-only editors / file managers

An editor or file manager can edit, extract, and move this source ZIP, but it must have access to a compatible JDK 25, Android SDK/NDK, Gradle 9.9.3, and Maven Central to compile the project. If the editor does not provide that toolchain, use Android Studio or a compatible Android build environment. A normal file manager cannot compile Kotlin source by itself.

## Supabase client configuration

The Android app contains only the Supabase project URL and publishable client key. Never replace the publishable key with a `service_role` key or any secret key. Anonymous sign-ins must be enabled in the Supabase Auth dashboard.

## Voice-call network note

Group voice calling uses LiveKit Cloud (SFU) and its managed WebRTC connectivity. Create a LiveKit Cloud project and add `LIVEKIT_URL`, `LIVEKIT_API_KEY`, and `LIVEKIT_API_SECRET` to Supabase Edge Function secrets before testing calls. The API secret must never be embedded in the Android app.

## Build verification status

This source package has not been successfully compiled or installed on a physical Android device in the authoring environment. Complete a Gradle build and test room creation, chat, attachments, voice notes, call signaling, and cleanup on two Android devices before distributing the APK.
