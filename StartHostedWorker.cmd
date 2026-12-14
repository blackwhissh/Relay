@echo off
setlocal
cd /d "%~dp0" || exit /b 1

if not exist "target\relay.jar" (
  call mvn -q -DskipTests package
  if errorlevel 1 goto fail
)

java -jar "target\relay.jar" hosted-worker RL "%CD%" relay-gcp --watch
if errorlevel 1 goto fail
exit /b 0

:fail
echo Hosted worker stopped with an error. Check the message above.
pause
exit /b 1
