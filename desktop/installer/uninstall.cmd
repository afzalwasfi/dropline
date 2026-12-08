@echo off
rem DropLine uninstaller: removes the app, its shortcuts, its Apps & features entry
rem and its per-user data (%LOCALAPPDATA%\DropLine: audio cache + yt-dlp updates).
setlocal
set "DL_DEST=%LOCALAPPDATA%\Programs\DropLine"
set "DL_DATA=%LOCALAPPDATA%\DropLine"
set "UKEY=HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\DropLine"

rem A script cannot delete the folder it runs from: relaunch a copy from %TEMP%.
if /i not "%~1"=="/run" (
  copy /Y "%~f0" "%TEMP%\DropLine-uninstall.cmd" >nul
  start "DropLine uninstall" /D "%TEMP%" /MIN "%SystemRoot%\System32\cmd.exe" /c ""%TEMP%\DropLine-uninstall.cmd" /run"
  exit /b 0
)
cd /d "%TEMP%"

rem stop DropLine if it is running from the install dir, remove shortcuts
powershell -NoProfile -ExecutionPolicy Bypass -Command "Get-Process DropLine -ErrorAction SilentlyContinue | Where-Object { $_.Path -and $_.Path.StartsWith($env:DL_DEST, 'OrdinalIgnoreCase') } | Stop-Process -Force -ErrorAction SilentlyContinue; foreach($f in @([Environment]::GetFolderPath('Programs'), [Environment]::GetFolderPath('Desktop'))){ if($f){ Remove-Item -LiteralPath (Join-Path $f 'DropLine.lnk') -Force -ErrorAction SilentlyContinue } }" >nul 2>&1

reg delete "%UKEY%" /f >nul 2>&1

for /l %%i in (1,1,5) do (
  if exist "%DL_DEST%" (
    rd /s /q "%DL_DEST%" >nul 2>&1
    if exist "%DL_DEST%" ping -n 2 127.0.0.1 >nul
  )
)
if exist "%DL_DATA%" rd /s /q "%DL_DATA%" >nul 2>&1

rem delete this temp copy as the very last step
(goto) 2>nul & del "%~f0"
