@echo off
setlocal
cd /d "%~dp0" || exit /b 1
if not exist "target\relay.jar" (
  call mvn -q -DskipTests package
  if errorlevel 1 goto fail
)
for %%I in (java.exe) do set "JAVA=%%~$PATH:I"
if not defined JAVA (
  echo java.exe was not found on PATH.
  goto fail
)
set "MCP=%USERPROFILE%\.cursor\mcp.json"
set "FLAGS="
if /i "%~1"=="--replace" set "FLAGS=-Replace"
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\register-cursor-mcp.ps1" -McpPath "%MCP%" -Java "%JAVA%" -Root "%CD%" %FLAGS%
if errorlevel 1 goto fail
echo Open a new Cursor chat and ask it to list your Relay projects.
pause
exit /b 0
:fail
echo Check the error above. Relay requires JDK 21 and Maven to build.
pause
exit /b 1
