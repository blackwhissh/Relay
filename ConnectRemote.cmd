@echo off
setlocal EnableExtensions
cd /d "%~dp0" || exit /b 1

set "SSH_HOST=relay-gcp"
set "REPLACE=0"
set "DO_CODEX=1"
set "DO_CURSOR=1"

:parse
if "%~1"=="" goto ready
if /i "%~1"=="--replace" (set "REPLACE=1" & shift & goto parse)
if /i "%~1"=="--codex" (set "DO_CURSOR=0" & shift & goto parse)
if /i "%~1"=="--cursor" (set "DO_CODEX=0" & shift & goto parse)
set "SSH_HOST=%~1"
shift
goto parse

:ready
ssh -o ConnectTimeout=15 -o BatchMode=yes "%SSH_HOST%" "test -f /opt/relay/relay.jar" || (
  echo Host %SSH_HOST% is missing /opt/relay/relay.jar. Deploy the jar first.
  goto fail
)

if "%DO_CODEX%"=="1" (
  call :codex
  if errorlevel 1 goto fail
)
if "%DO_CURSOR%"=="1" (
  call :cursor
  if errorlevel 1 goto fail
)
echo MCP points at the hosted board via ssh %SSH_HOST%. Open a new chat and ask it to list Relay projects.
pause
exit /b 0

:codex
if not defined CODEX_EXE for %%I in (codex.exe) do set "CODEX_EXE=%%~$PATH:I"
if not defined CODEX_EXE for /d %%D in ("%ProgramFiles%\WindowsApps\OpenAI.Codex_*") do if exist "%%D\app\resources\codex.exe" set "CODEX_EXE=%%D\app\resources\codex.exe"
if not exist "%CODEX_EXE%" (
  echo Skipping Codex: set CODEX_EXE or install Codex.
  exit /b 0
)
if "%REPLACE%"=="0" (
  "%CODEX_EXE%" mcp get relay >nul 2>nul
  if not errorlevel 1 (
    echo Codex already has a relay server. Re-run with --replace to switch to the hosted bridge.
    exit /b 0
  )
)
"%CODEX_EXE%" mcp add relay -- ssh -T "%SSH_HOST%" "RELAY_DATA=/opt/relay/data /opt/jdk/bin/java -jar /opt/relay/relay.jar bridge" || exit /b 1
"%CODEX_EXE%" mcp get relay || exit /b 1
echo Registered Codex MCP relay -^> ssh %SSH_HOST% bridge
exit /b 0

:cursor
set "MCP=%USERPROFILE%\.cursor\mcp.json"
set "FLAGS="
if "%REPLACE%"=="1" set "FLAGS=-Replace"
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\register-cursor-remote-mcp.ps1" -McpPath "%MCP%" -SshHost "%SSH_HOST%" %FLAGS% || exit /b 1
exit /b 0

:fail
pause
exit /b 1
