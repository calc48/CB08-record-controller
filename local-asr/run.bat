@echo off
rem ============================================================
rem  local-asr  offline speech-to-text service (SenseVoiceSmall)
rem  Double-click to start. First run downloads ~231MB models.
rem  Python auto-detect: ASR_PYTHON env > <project>\.venv > .\venv > py -3.11 > python
rem  Optional env:  ASR_TOKEN  = access token (X-ASR-Token)
rem ============================================================
setlocal enabledelayedexpansion
chcp 65001 >nul
cd /d "%~dp0"

set "PY="
if defined ASR_PYTHON if exist "%ASR_PYTHON%" set "PY=%ASR_PYTHON%"
if not defined PY if exist "..\.venv\Scripts\python.exe" set "PY=..\.venv\Scripts\python.exe"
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
  echo [local-asr] [ERROR] No usable Python found. Install Python 3.10-3.12 first.
  pause
  exit /b 1
)

set "ARGS="
if defined ASR_TOKEN set "ARGS=--token %ASR_TOKEN%"

echo [local-asr] Python : %PY%
echo [local-asr] Dir    : %CD%
"%PY%" -c "import fastapi,uvicorn,funasr_onnx,onnxruntime" >nul 2>nul
if errorlevel 1 (
  echo [local-asr] [ERROR] Dependencies missing in this Python. Run:
  echo              "%PY%" -m pip install -r requirements.txt
  pause
  exit /b 1
)
echo [local-asr] Loading model, about 3-10s (first run downloads ~231MB)...
echo.

"%PY%" server.py %ARGS% %*
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" (
  echo.
  echo [local-asr] exited with code %RC% - press any key to close
  pause >nul
)
endlocal
