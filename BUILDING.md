# Build from source

## Android companion

Install JDK 17 and Android SDK Platform 36. Set `ANDROID_HOME` to your SDK directory or open `android-companion` in Android Studio to configure it.

```sh
cd android-companion
./gradlew :app:assembleDebug :app:lintDebug
```

On Windows, run `gradlew.bat` in the same directory. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Android accepts an in-place update when the signatures match. If you reinstall because of a signature mismatch, Android clears the app's saved settings, API key, and chat history.

## Watch app

Install Git, Python 3.12 or later, uv, and Rust via rustup. Run these commands from the repository root. [Install uv](https://docs.astral.sh/uv/)

```sh
rustup target add thumbv7em-none-eabi
rustup component add llvm-tools-preview
cargo install cargo-binutils --locked
python watch/build.py
```

The script checks out the pinned FMC SDK in `.build/` and produces `dist/cmf-ai-chat-v7-en.wp2app`. The watch art is under `watch/ai-chat/`.
