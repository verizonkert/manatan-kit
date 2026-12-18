# Build manatan_runtime_jni.dll for local Windows JVM testing
$ErrorActionPreference = "Stop"
cargo build --release
$dll = Join-Path $PSScriptRoot "target\release\manatan_runtime_jni.dll"
Write-Host "Built desktop JNI library: $dll"
Write-Host "Pass -Djava.library.path=$(Split-Path $dll) when running JVM tests."
