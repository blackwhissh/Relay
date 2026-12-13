@echo off
setlocal
cd /d "%~dp0"
set "PYTHON=python.exe"
if exist ".venv\Scripts\python.exe" set "PYTHON=%~dp0.venv\Scripts\python.exe"
if not defined CODEX_EXE set "CODEX_EXE=codex.exe"
if not exist "%CODEX_EXE%" for /d %%D in ("%ProgramFiles%\WindowsApps\OpenAI.Codex_*") do if exist "%%D\app\resources\codex.exe" set "CODEX_EXE=%%D\app\resources\codex.exe"
if not exist "%CODEX_EXE%" (
  echo Could not find Codex. Set CODEX_EXE to the full path of codex.exe and run this again.
  goto fail
)
"%PYTHON%" -B -c "import board" || goto fail
"%CODEX_EXE%" mcp get relay >nul 2>nul
if not errorlevel 1 (
  echo A server named relay already exists. No settings were changed.
  pause
  exit /b 0
)
"%CODEX_EXE%" mcp add relay -- "%PYTHON%" -B "%~dp0bridge.py" || goto fail
"%CODEX_EXE%" mcp get relay || goto fail
echo Open a new Codex chat and ask it to list your Relay projects.
pause
exit /b 0
:fail
echo Start Relay first and ensure a current codex.exe is on your PATH or set CODEX_EXE.
pause
