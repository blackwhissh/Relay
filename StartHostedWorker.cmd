@echo off
setlocal
cd /d "%~dp0" || exit /b 1

if not exist "target\relay.jar" (
  call mvn -q -DskipTests package
  if errorlevel 1 goto fail
)

if not defined CODEX_EXE for %%I in (codex.exe) do set "CODEX_EXE=%%~$PATH:I"
if not defined CODEX_EXE for /d %%D in ("%ProgramFiles%\WindowsApps\OpenAI.Codex_*") do if exist "%%D\app\resources\codex.exe" set "CODEX_EXE=%%D\app\resources\codex.exe"
if not defined CURSOR_EXE for %%I in (agent.cmd) do set "CURSOR_EXE=%%~$PATH:I"
if not defined CURSOR_EXE for %%I in (agent.exe) do set "CURSOR_EXE=%%~$PATH:I"

java -jar "target\relay.jar" hosted-worker RL "%CD%" relay-gcp --watch
if errorlevel 1 goto fail
exit /b 0

:fail
echo Hosted worker stopped with an error. Check the message above.
pause
exit /b 1
