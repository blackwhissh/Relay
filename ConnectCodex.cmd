@echo off
setlocal
cd /d "%~dp0" || exit /b 1
if not exist "target\relay.jar" (
  call mvn -q -DskipTests package
  if errorlevel 1 goto fail
)
if not defined CODEX_EXE for %%I in (codex.exe) do set "CODEX_EXE=%%~$PATH:I"
if not defined CODEX_EXE for /d %%D in ("%ProgramFiles%\WindowsApps\OpenAI.Codex_*") do if exist "%%D\app\resources\codex.exe" set "CODEX_EXE=%%D\app\resources\codex.exe"
if not exist "%CODEX_EXE%" (
  echo Set CODEX_EXE to the full path of codex.exe and retry.
  goto fail
)
for %%I in (java.exe) do set "JAVA=%%~$PATH:I"
if not defined JAVA goto fail
if /i "%~1"=="--replace" goto register
"%CODEX_EXE%" mcp get relay >nul 2>nul
if not errorlevel 1 (
  echo A relay server already exists. Run ConnectCodex.cmd --replace to switch to this Java build.
  pause
  exit /b 0
)
:register
"%CODEX_EXE%" mcp add relay -- "%JAVA%" "-Drelay.root=%CD%" -jar "%CD%\target\relay.jar" bridge || goto fail
"%CODEX_EXE%" mcp get relay || goto fail
echo Open a new Codex chat and ask it to list your Relay projects.
pause
exit /b 0
:fail
echo Check the error above. Relay requires JDK 21 and Maven to build.
pause
exit /b 1
