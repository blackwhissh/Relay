@echo off
setlocal
cd /d "%~dp0"
set "PYTHON=python.exe"
if exist ".venv\Scripts\python.exe" set "PYTHON=%~dp0.venv\Scripts\python.exe"
"%PYTHON%" -B -c "import board" || goto fail
codex.exe mcp get relay >nul 2>nul
if not errorlevel 1 (
  echo A server named relay already exists. No settings were changed.
  pause
  exit /b 0
)
codex.exe mcp add relay -- "%PYTHON%" -B "%~dp0bridge.py" || goto fail
codex.exe mcp get relay || goto fail
echo Open a new Codex chat and ask it to list your Relay projects.
pause
exit /b 0
:fail
echo Start Relay first and ensure a current codex.exe is on your PATH.
pause
