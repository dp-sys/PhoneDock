param([string]$SdkRoot = $env:ANDROID_HOME)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
if (-not $SdkRoot) {
    $SdkRoot = $env:ANDROID_SDK_ROOT
}
if (-not $SdkRoot) {
    $defaultSdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
    if (Test-Path -LiteralPath (Join-Path $defaultSdk 'cmdline-tools\latest\bin\sdkmanager.bat')) {
        $SdkRoot = $defaultSdk
    } else {
        $SdkRoot = 'C:\Android'
    }
}
$sdk = [IO.Path]::GetFullPath($SdkRoot)
$sdkmanager = Join-Path $sdk 'cmdline-tools\latest\bin\sdkmanager.bat'

function Invoke-Checked {
    param([string]$Program, [string[]]$Arguments)
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$Program failed (exit $LASTEXITCODE)."
    }
}

if (-not $env:JAVA_HOME) {
    $java = (Get-Command java.exe -ErrorAction Stop).Source
    $env:JAVA_HOME = Split-Path (Split-Path $java -Parent) -Parent
}
$java = Join-Path $env:JAVA_HOME 'bin\java.exe'
$javac = Join-Path $env:JAVA_HOME 'bin\javac.exe'
if (-not (Test-Path -LiteralPath $java) -or -not (Test-Path -LiteralPath $javac)) {
    throw 'JAVA_HOME must point to an installed JDK 17 or newer.'
}
$previousPreference = $ErrorActionPreference
try {
    $ErrorActionPreference = 'Continue'
    $versionOutput = & $java -version 2>&1 | ForEach-Object { "$_" }
    $versionExitCode = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $previousPreference
}
if ($versionExitCode -ne 0) { throw 'java -version failed.' }
$versionText = $versionOutput -join "`n"
Write-Host $versionText
if ($versionText -notmatch 'version\s+"(\d+)' -or [int]$Matches[1] -lt 17) {
    throw 'JDK 17 or newer is required.'
}
$env:Path = "$(Join-Path $env:JAVA_HOME 'bin');$env:Path"
$env:ANDROID_HOME = $sdk
if ($env:ANDROID_SDK_ROOT) {
    $env:ANDROID_SDK_ROOT = $sdk
}
if (-not (Test-Path -LiteralPath $sdkmanager)) {
    throw "Extract the Android command line tools so $sdkmanager exists."
}

Invoke-Checked $sdkmanager @("--sdk_root=$sdk", '--licenses')
Invoke-Checked $sdkmanager @("--sdk_root=$sdk", 'platform-tools', 'platforms;android-36', 'build-tools;36.0.0')

$android = Join-Path $root 'android'
# Java properties files use ASCII escapes for non-ASCII paths.
$escapedSdk = ($sdk.Replace('\', '/').ToCharArray() | ForEach-Object {
    if ([int]$_ -gt 127) { '\u{0:x4}' -f [int]$_ } else { $_ }
}) -join ''
Set-Content -LiteralPath (Join-Path $android 'local.properties') -Value "sdk.dir=$escapedSdk" -Encoding Ascii

Invoke-Checked 'py.exe' @('-3.12', '-m', 'pip', 'install', '-r', (Join-Path $root 'windows\requirements.txt'))
Invoke-Checked (Join-Path $android 'gradlew.bat') @('-p', $android, 'assembleRelease')
$release = Join-Path $root 'release'
New-Item -ItemType Directory -Force $release | Out-Null
$apk = Join-Path $release 'PhoneDock.apk'
Copy-Item -LiteralPath (Join-Path $android 'app\build\outputs\apk\release\app-release.apk') -Destination $apk -Force
Write-Host "Release APK: $apk"
