# Air Boosty

An unofficial Boosty client for Android and Android TV. The interface is in Russian.

[Download APK](https://github.com/mkukuruza/air-boosty/releases/latest) · [Русский README](README.md)

## Install

Choose the APK for your Android system (7.0 or newer). Install updates over your existing copy of Air Boosty to keep your session.

| Download signed APK | Intended devices |
| --- | --- |
| [**arm64-v8a** · 1.18 MiB](https://github.com/mkukuruza/air-boosty/releases/latest/download/air-boosty-arm64-v8a.apk) | 64-bit ARM TVs and phones |
| [**armeabi-v7a** · 1.06 MiB](https://github.com/mkukuruza/air-boosty/releases/latest/download/air-boosty-armeabi-v7a.apk) | 32-bit ARM systems |
| [**x86_64** · 1.23 MiB](https://github.com/mkukuruza/air-boosty/releases/latest/download/air-boosty-x86_64.apk) | Android systems and emulators on 64-bit x86 |

## Sign in

Choose «По номеру телефона» and enter the phone number linked to your Boosty account, including + and your country code. To transfer a session by QR code, you need a second Android device already signed into Air Boosty on the same local network.

## Remote controls

| Action | Key |
| --- | --- |
| Select a row | ↑ / ↓ |
| Feed → subscriptions → live streams | → |
| Reach the top bar | ↑ from the first row |
| Open a post, photo or channel | OK |
| Start a video directly from a row | Play |
| Change photos or seek in a recording | ← / →, five seconds per press in video |
| Pause or resume | OK in the player |
| Open playback settings | ↑ or Menu |
| Show playback time | ↓ |
| Return to the previous selection | Back |

The quality menu offers Auto and the available resolutions. The check mark shows the current selection.

Live chat is experimental and available only in the built-in player when the stream has a chat. Press → to open chat and → again to move focus to messages. Press ← to return to the video or Back to close chat.

## Build

Use Linux, JDK 17, Android SDK 35, Build Tools 35.0.1, NDK 28.2.13676358 and Rust stable with Cargo. Set `ANDROID_HOME` to your SDK directory.

```sh
sdkmanager "platforms;android-35" "build-tools;35.0.1" "ndk;28.2.13676358"
rustup target add armv7-linux-androideabi aarch64-linux-android x86_64-linux-android
cargo test --locked --manifest-path feed-core/Cargo.toml
./gradlew :app:testReleaseUnitTest :app:assembleRelease
```

Release APKs in `app/build/outputs/apk/release/` are unsigned. For a locally installable debug build run `./gradlew :app:assembleDebug -Pabis=arm64-v8a` with your target ABI and look under `app/build/outputs/apk/debug/`. Debug installs have their own app ID.

## Acknowledgements

Thanks to Artem Slinkin for [BoostBuddy](https://github.com/slartus/boostbuddy).
