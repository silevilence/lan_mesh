param(
    [Parameter(Mandatory)][string]$Version,
    [Parameter(Mandatory)][string]$KeystorePath,
    [Parameter(Mandatory)][string]$OutputDirectory
)
$ErrorActionPreference = 'Stop'

$android = Split-Path -Parent $PSScriptRoot
$unsigned = Join-Path $android 'app/build/outputs/apk/release/app-release-unsigned.apk'
$tools = Join-Path $env:ANDROID_HOME 'build-tools/35.0.0'
$signer = Join-Path $tools 'apksigner.bat'
$aapt = Join-Path $tools 'aapt.exe'
$fingerprint = '396d3601fc1733fd57f183b4b982de34dc5189339a2f500e9f568919a74a8347'
if (!$env:ANDROID_RELEASE_STORE_PASSWORD) { throw 'Missing Android signing password.' }
if ($Version -notmatch '^(\d+)\.(\d{1,3})\.(\d{1,3})$') { throw 'Invalid release version.' }
$versionCode = [long]$Matches[1] * 1000000 + [long]$Matches[2] * 1000 + [long]$Matches[3]

$manifest = & $aapt dump badging $unsigned
if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect the release APK.' }
$expected = "package: name='org.lanmesh.android' versionCode='$versionCode' versionName='$Version'"
if (!$manifest[0].StartsWith($expected) -or $manifest -match '^application-debuggable') {
    throw 'APK application ID, version or release build type does not match.'
}
$archive = [IO.Compression.ZipFile]::OpenRead($unsigned)
try {
    foreach ($abi in 'arm64-v8a', 'x86_64') {
        if (!$archive.GetEntry("lib/$abi/libmesh_android.so")) {
            throw "APK is missing the LAN Mesh native library for $abi."
        }
    }
} finally {
    $archive.Dispose()
}
& (Join-Path $tools 'zipalign.exe') -c -P 16 4 $unsigned
if ($LASTEXITCODE -ne 0) { throw 'APK native library alignment check failed.' }

$null = [IO.Directory]::CreateDirectory($OutputDirectory)
$output = Join-Path $OutputDirectory "LAN.Mesh_${Version}_android.apk"
$temporary = Join-Path $OutputDirectory ("lan-mesh-" + [guid]::NewGuid() + ".apk")
try {
    & $signer sign --ks $KeystorePath --ks-key-alias lan-mesh --ks-pass env:ANDROID_RELEASE_STORE_PASSWORD --v4-signing-enabled false --out $temporary $unsigned
    if ($LASTEXITCODE -ne 0) { throw 'Android release signing failed.' }
    $verification = & $signer verify --verbose --print-certs $temporary
    if ($LASTEXITCODE -ne 0 -or $verification -notcontains "Signer #1 certificate SHA-256 digest: $fingerprint") {
        throw 'APK signature or release certificate verification failed.'
    }
    [IO.File]::Move($temporary, $output, $true)
    Write-Output $output
} finally {
    if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -ErrorAction Stop }
}
