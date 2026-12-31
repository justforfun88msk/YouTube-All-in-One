# YouTube All-in-One

An independent Kotlin media client for Android head units. The first-run wizard walks through connectivity, appearance, audio language, video quality and optional sign-in. Use video only while parked.

**Source snapshot 2.27.5** · Android 8.0+ (API 26) · ARM64 and ARMv7 · [Changes in Russian](README-2.27.5.md)

This project is independent of Google and YouTube. Online features depend on external services and may change or stop working. This repository contains no signed app release.

## What to try

- Start in guest mode to explore search and playback without an account. Some content requires sign-in.
- Select an audio language independently of Android's system language.
- Choose 360p, 480p, 720p or 1080p. The default is 720p. Actual playback depends on available formats and audio tracks.
- Configure an existing network connection or build the optional native networking components.

## Build from source

Use JDK 21, Android SDK 36 and Build Tools 36.0.0. Set ANDROID_HOME or specify sdk.dir in local.properties. The wrapper requests Gradle 9.9.4. The Android Gradle plugin version is 9.5.3.

On Linux, from the project root, run

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Look in `app/build/outputs/apk/debug/` for the split APKs. A debug build has its own signature. Do not uninstall a previous installation without backing up your settings.

### Credentials and limitations

The public source omits embedded credentials and automatic extraction of third-party OAuth client credentials. With no configuration, device sign-in is disabled and some playback requests may fail. Only use credentials you are authorized to use. Ordinary Google API credentials may not work with these endpoints.

Optional build properties go in the untracked root file `local.properties`.

```properties
DEVICE_CLIENT_ID=
DEVICE_CLIENT_SECRET=
MEDIA_API_KEY=
```

These values are compiled into the APK and can be recovered. Never put confidential server credentials in a client app. Do not distribute builds containing private keys or share cookies, QR codes, device codes, network profiles or raw logs.

### Native components

Prebuilt standalone JNI libraries are omitted. For the full ARM build on Linux, set ANDROID_NDK_HOME to the NDK r27d directory, install Go compatible with the module files and run these steps before Gradle.

```sh
bash native/quickjs/build.sh
bash native/awg/build.sh
bash native/xray/build-armv7.sh
bash native/xray/build-arm64.sh
```

See [AWG](native/awg/README.md), [Xray](native/xray/README.md) and [QuickJS](native/quickjs/README.md) for dependency details and historical build notes. The offline QuickJS host test needs a C compiler and runs with `bash native/quickjs/test-host.sh`.

## Reporting a problem

Include Android version, CPU architecture, app version, steps, expected behavior and actual behavior. Use a test account and redact identifying information. For playback issues, mention whether you used guest mode and which quality and audio language you selected.

## Third-party code

Third-party components retain their own licenses. See [packaged notices](app/src/main/assets/third_party), [AWG licenses](native/awg/licenses), [Xray licenses](native/xray/licenses) and [QuickJS license](native/quickjs/LICENSE). The bundled HEV AAR provides the Android tunnel bridge from [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel). Gradle wrapper files retain their upstream notices.

The original project code is available under the [MIT License](LICENSE). Third-party licenses remain in effect.
