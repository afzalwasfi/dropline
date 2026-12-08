@echo off
rem Builds the DropLine debug APK and copies it to ..\DropLine.apk
setlocal
set "JAVA_HOME=C:\Users\FreshUser\android-tools\jdk"
set "ANDROID_HOME=C:\Users\FreshUser\android-tools\sdk"
set "ANDROID_SDK_ROOT=%ANDROID_HOME%"
set "PATH=%JAVA_HOME%\bin;%PATH%"

cd /d "%~dp0"
call "C:\Users\FreshUser\android-tools\gradle\bin\gradle.bat" --no-daemon --console=plain assembleDebug
if errorlevel 1 (
    echo.
    echo BUILD FAILED
    exit /b 1
)

copy /y "%~dp0app\build\outputs\apk\debug\app-debug.apk" "C:\Users\FreshUser\DropLine\DropLine.apk" >nul
if errorlevel 1 (
    echo Could not copy the APK.
    exit /b 1
)
echo.
echo APK ready: C:\Users\FreshUser\DropLine\DropLine.apk
endlocal
