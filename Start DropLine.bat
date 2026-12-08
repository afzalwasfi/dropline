@echo off
title DropLine - auto DJ
cd /d "%~dp0"
where python >nul 2>nul
if errorlevel 1 (
  echo Python 3 is required. Install it from https://www.python.org/downloads/ and tick "Add python to PATH".
  pause
  exit /b 1
)
echo Updating yt-dlp (keeps YouTube working)...
python -m pip install -U --quiet --disable-pip-version-check yt-dlp
python server.py %*
pause
