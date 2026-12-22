@echo off
REM CB08 desktop console - launch the local Web UI
REM Python is auto-detected: DESKTOP_PYTHON env > <project>\.venv > .\venv > py -3.11 > python
setlocal enabledelayedexpansion
cd /d "%~dp0"

set "PY="
if defined DESKTOP_PYTHON if exist "%DESKTOP_PYTHON%" set "PY=%DESKTOP_PYTHON%"
if not defined PY if exist "..\..\.venv\Scripts\python.exe" set "PY=..\..\.venv\Scripts\python.exe"
if not defined PY if exist ".venv\Scripts\python.exe" set "PY=.venv\Scripts\python.exe"
if not defined PY (
  where py >nul 2>nul
  if not errorlevel 1 (
    for /f "delims=" %%i in ('py -3.11 -c "import sys;print(sys.executable)" 2^>nul') do set "PY=%%i"
  )
)
if not defined PY (
  where python >nul 2>nul
  if not errorlevel 1 set "PY=python"
)
if not defined PY (
  echo [ERROR] No usable Python found. Install Python 3.10-3.12, then run:
  echo         pip install -r requirements.txt -r requirements-web.txt
  pause
  exit /b 1
)

echo [desktop] Python: %PY%
"%PY%" -c "import fastapi,uvicorn" >nul 2>nul
if errorlevel 1 (
  echo [ERROR] Web dependencies missing in this Python. Run:
  echo         "%PY%" -m pip install -r requirements-web.txt
  echo         "%PY%" -m pip install -r requirements.txt
  pause
  exit /b 1
)

echo Starting CB08 Web UI at http://127.0.0.1:8000/  (Ctrl+C to stop)
"%PY%" main.py --web --host 127.0.0.1 --port 8000
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" (
  echo.
  echo [desktop] exited with code %RC% - press any key to close
  pause >nul
)
endlocal
