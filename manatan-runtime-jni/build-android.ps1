# Build libmanatan_runtime_jni.so for Android ABIs using cargo-ndk
# Prerequisites:
#   rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
#   cargo install cargo-ndk
#   ANDROID_NDK_HOME set

$ErrorActionPreference = "Stop"
$outDir = Join-Path $PSScriptRoot "..\manatan-core\src\main\jniLibs"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o $outDir build --release
Write-Host "Built Android JNI libraries into $outDir"
