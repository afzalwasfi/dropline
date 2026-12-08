@echo off
rem DropLine per-user installer (run by DropLine-Setup.exe from its extraction dir).
rem Installs to %LOCALAPPDATA%\Programs\DropLine, no admin rights needed.
setlocal
set "SRC=%~dp0"
set "DL_DEST=%LOCALAPPDATA%\Programs\DropLine"
set "UKEY=HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\DropLine"

if not exist "%DL_DEST%" mkdir "%DL_DEST%" || exit /b 1

rem an older copy may still be running from the install dir: stop it so it can be replaced
powershell -NoProfile -ExecutionPolicy Bypass -Command "Get-Process DropLine -ErrorAction SilentlyContinue | Where-Object { $_.Path -and $_.Path.StartsWith($env:DL_DEST, 'OrdinalIgnoreCase') } | Stop-Process -Force -ErrorAction SilentlyContinue" >nul 2>&1

copy /Y "%SRC%DropLine.exe" "%DL_DEST%\DropLine.exe" >nul || exit /b 2
copy /Y "%SRC%uninstall.cmd" "%DL_DEST%\uninstall.cmd" >nul || exit /b 3

rem Start Menu + Desktop shortcuts (real folder paths, so OneDrive-redirected desktops work)
powershell -NoProfile -ExecutionPolicy Bypass -Command "$d=$env:DL_DEST; $exe=Join-Path $d 'DropLine.exe'; $w=New-Object -ComObject WScript.Shell; foreach($f in @([Environment]::GetFolderPath('Programs'), [Environment]::GetFolderPath('Desktop'))){ if($f){ $s=$w.CreateShortcut((Join-Path $f 'DropLine.lnk')); $s.TargetPath=$exe; $s.WorkingDirectory=$d; $s.IconLocation=$exe+',0'; $s.Description='DropLine auto-DJ'; $s.Save() } }"

rem Apps & features entry
for %%A in ("%DL_DEST%\DropLine.exe") do set /a SIZEKB=%%~zA/1024
reg add "%UKEY%" /v DisplayName /t REG_SZ /d "DropLine" /f >nul
reg add "%UKEY%" /v Publisher /t REG_SZ /d "DropLine" /f >nul
reg add "%UKEY%" /v DisplayIcon /t REG_SZ /d "%DL_DEST%\DropLine.exe,0" /f >nul
reg add "%UKEY%" /v InstallLocation /t REG_SZ /d "%DL_DEST%" /f >nul
reg add "%UKEY%" /v UninstallString /t REG_SZ /d "\"%SystemRoot%\System32\cmd.exe\" /c \"%DL_DEST%\uninstall.cmd\"" /f >nul
reg add "%UKEY%" /v QuietUninstallString /t REG_SZ /d "\"%SystemRoot%\System32\cmd.exe\" /c \"%DL_DEST%\uninstall.cmd\"" /f >nul
reg add "%UKEY%" /v EstimatedSize /t REG_DWORD /d %SIZEKB% /f >nul
reg add "%UKEY%" /v NoModify /t REG_DWORD /d 1 /f >nul
reg add "%UKEY%" /v NoRepair /t REG_DWORD /d 1 /f >nul
exit /b 0
