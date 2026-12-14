@echo off
setlocal
cd /d "%~dp0" || exit /b 1
if "%~2"=="" (
  echo Usage: StartGitHelper.cmd PROJECT_KEY LOCAL_CHECKOUT [SSH_HOST]
  echo Example: StartGitHelper.cmd RL D:\Java\Relay relay-gcp
  exit /b 1
)
if not exist "target\relay.jar" (
  call mvn -q verify
  if errorlevel 1 exit /b 1
)
if "%~3"=="" (
  java -jar "target\relay.jar" gitlink "%~1" "%~2"
) else (
  java -jar "target\relay.jar" gitlink "%~1" "%~2" "%~3"
)
