param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$Jdk = $env:JAVA_HOME,
    [string]$DebugStore = "$HOME/.android/debug.keystore"
)
$ErrorActionPreference = "Stop"
$bin = (Resolve-Path "$Sdk/build-tools/35.0.0").Path
$platform = (Resolve-Path "$Sdk/platforms/android-35/android.jar").Path
$out = Join-Path (Resolve-Path "$PSScriptRoot/../..").Path "build/viewer-qa"
$env:JAVA_HOME = $Jdk
function Assert-ViewerTestBuild {
    if ($LASTEXITCODE -ne 0) { throw "Viewer test build failed with exit $LASTEXITCODE" }
}
New-Item -ItemType Directory -Force -Path "$out/classes","$out/dex" | Out-Null
& "$bin/aapt2.exe" link -o "$out/qa-res.apk" -I $platform --manifest "$PSScriptRoot/AndroidManifest.xml" --min-sdk-version 29 --target-sdk-version 35
Assert-ViewerTestBuild
& "$Jdk/bin/javac.exe" -encoding UTF-8 -source 17 -target 17 -classpath $platform -d "$out/classes" "$PSScriptRoot/ViewerVerification.java"
Assert-ViewerTestBuild
& "$Jdk/bin/jar.exe" --create --file "$out/compiled.jar" -C "$out/classes" .
Assert-ViewerTestBuild
& "$Jdk/bin/java.exe" -cp "$bin/lib/d8.jar" com.android.tools.r8.D8 --lib $platform --min-api 29 --output "$out/dex" "$out/compiled.jar"
Assert-ViewerTestBuild
Copy-Item -LiteralPath "$out/qa-res.apk" -Destination "$out/qa-raw.apk" -Force
& "$Jdk/bin/jar.exe" --update --file "$out/qa-raw.apk" -C "$out/dex" classes.dex
Assert-ViewerTestBuild
& "$bin/zipalign.exe" -p -f 4 "$out/qa-raw.apk" "$out/qa-aligned.apk"
Assert-ViewerTestBuild
& "$Jdk/bin/java.exe" -jar "$bin/lib/apksigner.jar" sign --ks $DebugStore --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android --out "$out/qa.apk" "$out/qa-aligned.apk"
Assert-ViewerTestBuild
& "$Jdk/bin/java.exe" -jar "$bin/lib/apksigner.jar" verify --print-certs "$out/qa.apk"
Assert-ViewerTestBuild
Write-Output "$out/qa.apk"
