@echo off
rem Builds dist\DropLine.exe (portable, no Python needed) and dist\DropLine-Setup.exe
rem (per-user IExpress installer). Needs Python 3.9+ on the BUILD machine only.
rem Usage: desktop\build-windows.bat
setlocal EnableExtensions
for %%I in ("%~dp0..") do set "ROOT=%%~fI"
set "DESK=%ROOT%\desktop"
set "VENV=%ROOT%\.build-venv"
set "PY=%VENV%\Scripts\python.exe"
set "BUILD=%ROOT%\build"
set "STAGE=%BUILD%\stage"
set "INST=%BUILD%\installer"
set "DIST=%ROOT%\dist"
cd /d "%ROOT%" || goto :fail

echo === [1/6] build venv
if not exist "%PY%" (
  python -m venv "%VENV%" || goto :fail
)
"%PY%" -m pip install --quiet --disable-pip-version-check --upgrade pip || goto :fail
"%PY%" -m pip install --quiet --disable-pip-version-check --upgrade pyinstaller yt-dlp pillow || goto :fail

echo === [2/6] stage web\ (without *test.html / e2e.html test pages), yt-dlp version stamp, icon
if exist "%STAGE%" rd /s /q "%STAGE%"
mkdir "%STAGE%" || goto :fail
robocopy "%ROOT%\web" "%STAGE%\web" /E /XF *test.html e2e.html /NFL /NDL /NJH /NJS /NP >nul
if errorlevel 8 goto :fail
"%PY%" -c "import importlib.metadata as m; print(m.version('yt-dlp'))" > "%STAGE%\ytdlp_version.txt" || goto :fail
set /p YTDLP_VER=<"%STAGE%\ytdlp_version.txt"
echo     bundling yt-dlp %YTDLP_VER%
"%PY%" "%DESK%\make_icon.py" "%STAGE%\dropline.ico" || goto :fail

echo === [3/6] PyInstaller (onefile)
"%PY%" -m PyInstaller --noconfirm --clean --onefile --console --name DropLine ^
  --icon "%STAGE%\dropline.ico" ^
  --version-file "%DESK%\version_info.txt" ^
  --paths "%ROOT%" ^
  --add-data "%STAGE%\web;web" ^
  --add-data "%STAGE%\ytdlp_version.txt;." ^
  --collect-all yt_dlp ^
  --distpath "%DIST%" --workpath "%BUILD%\pyinstaller" --specpath "%BUILD%" ^
  "%DESK%\dropline_app.py" || goto :fail
if not exist "%DIST%\DropLine.exe" goto :fail

echo === [4/6] stage installer payload
if exist "%INST%" rd /s /q "%INST%"
mkdir "%INST%" || goto :fail
copy /Y "%DIST%\DropLine.exe" "%INST%\" >nul || goto :fail
copy /Y "%DESK%\installer\install.cmd" "%INST%\" >nul || goto :fail
copy /Y "%DESK%\installer\uninstall.cmd" "%INST%\" >nul || goto :fail

echo === [5/6] IExpress -^> dist\DropLine-Setup.exe
if exist "%DIST%\DropLine-Setup.exe" del /f /q "%DIST%\DropLine-Setup.exe"
powershell -NoProfile -ExecutionPolicy Bypass -Command "(Get-Content -Raw '%DESK%\installer\DropLine.sed.in').Replace('@TARGET@','%DIST%\DropLine-Setup.exe').Replace('@STAGE@','%INST%') | Set-Content -Encoding ASCII '%BUILD%\DropLine.sed'" || goto :fail
rem iexpress fails silently on a quoted SED path, so run it from the build dir with a bare file name.
rem (The SED launches ".\install.cmd", not "install.cmd": with NoDefaultCurrentDirectoryInExePath set,
rem  cmd would not find a bare script name in the extraction dir.)
pushd "%BUILD%" || goto :fail
start "" /wait "%SystemRoot%\System32\iexpress.exe" /N /Q DropLine.sed
popd
if not exist "%DIST%\DropLine-Setup.exe" (
  echo IExpress did not produce DropLine-Setup.exe
  goto :fail
)

echo === [6/6] done
for %%F in ("%DIST%\DropLine.exe" "%DIST%\DropLine-Setup.exe") do echo     %%~nxF  %%~zF bytes
exit /b 0

:fail
echo.
echo BUILD FAILED
exit /b 1
