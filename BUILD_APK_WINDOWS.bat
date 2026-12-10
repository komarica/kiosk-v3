@echo off
echo ===============================================================
echo   KIOSK POS MASUNG v2.0 - Kompajliranje Android .APK aplikacije
echo ===============================================================
cd /d "%~dp0android-kiosk-app"
where gradle >nul 2>nul
if %ERRORLEVEL% NEQ 0 (
    echo [INFO] Lokalni Gradle nije u PATH-u.
    echo Otvorite folder "android-kiosk-app" u Android Studio-u i kliknite:
    echo Build -^> Build Bundle^(s^) / APK^(s^) -^> Build APK^(s^)
    echo ILI otpremite ovaj paket na GitHub za automatski build u oblaku!
    pause
    exit /b 1
)
call gradle assembleRelease
echo.
echo Gotov APK fajl se nalazi u:
echo android-kiosk-app\app\build\outputs\apk\release\app-release.apk
pause
