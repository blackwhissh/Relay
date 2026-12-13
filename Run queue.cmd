@echo off
setlocal
cd /d "%~dp0"
set "PYTHON=python.exe"
if exist ".venv\Scripts\python.exe" set "PYTHON=%~dp0.venv\Scripts\python.exe"
"%PYTHON%" -B run_queue.py
pause
