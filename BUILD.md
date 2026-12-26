# Building PhoneDock

## Build requirements

- Windows 11 x64, Python 3.12 and the Python launcher.
- JDK 17 or newer (JDK 21 recommended).
- [Android SDK command-line tools](https://developer.android.com/studio#command-line-tools-only), extracted to `C:\Android\cmdline-tools\latest` or an existing Android SDK.
- Internet access for initial dependency and SDK downloads.

The Android project targets API 36 with a minimum SDK of 33. The checked-in Gradle wrapper uses Gradle 9.6.0.

## Build the Android APK

From PowerShell in the repository root, run:

```powershell
powershell -ExecutionPolicy Bypass -File .\setup.ps1
```

The script installs the required Android SDK packages after license acceptance, installs the Windows Python dependencies and builds the APK using the checked-in Gradle wrapper. It reuses an existing SDK when available. To select a different SDK explicitly:

```powershell
powershell -ExecutionPolicy Bypass -File .\setup.ps1 -SdkRoot "C:\Android"
```

The APK is copied to `release/PhoneDock.apk`. The original Gradle output is in `android/app/build/outputs/apk/release/app-release.apk`.

## Run the Windows application from source

```powershell
py -3.12 -m pip install -r windows/requirements.txt
.\windows\run.bat
```

## Package the Windows EXE

```powershell
py -3.12 -m pip install pyinstaller
py -3.12 -m PyInstaller --noconfirm --windowed --onefile --name PhoneDock --distpath release --workpath windows/build --specpath windows windows/main.py
```

The executable is written to `release/PhoneDock.exe`. PyInstaller is a packaging-only tool.

## Project layout

```text
PhoneDock/
├── android/          Kotlin Android app and Gradle wrapper
├── windows/          Python/Tkinter Windows app
├── setup.ps1        SDK setup and APK build
└── release/         Generated APK and EXE (ignored by Git)
```

The Android release build uses R8 and the local debug signing configuration. For public distribution and consistent updates, use a dedicated release signing key stored outside the repository.

Generated build outputs, machine-specific SDK settings, caches, signing keys and packaged binaries are excluded by `.gitignore`. APK and EXE files can be published as GitHub Release assets.
