@echo off
setlocal
cd /d "%~dp0" || exit /b 1
if not exist "target\relay.jar" (
  call mvn -q -DskipTests package
  if errorlevel 1 goto fail
)
java -jar target\relay.jar server --open %* || goto fail
exit /b 0
:fail
echo Check the error above. Relay requires JDK 21 and Maven to build.
pause
exit /b 1
