@echo off
setlocal
cd /d "%~dp0"
python -B -c "import fastapi,uvicorn,pydantic,board" >nul 2>nul
if errorlevel 1 (
  if not exist ".venv\Scripts\python.exe" python -m venv .venv
  if errorlevel 1 goto fail
  ".venv\Scripts\python.exe" -m pip install -r requirements.txt
  if errorlevel 1 goto fail
  ".venv\Scripts\python.exe" -B server.py --open
) else (
  python -B server.py --open
)
if not errorlevel 1 exit /b 0
:fail
echo Check the message above. Relay requires Python 3.11 or newer.
pause
