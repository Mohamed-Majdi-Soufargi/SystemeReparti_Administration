@echo off
setlocal
rem Coordinator restart under load: a running task must survive it (needs the startup grace period).
rem Run from the repo root:  deploy\examples\test-coordinator-restart.cmd
set ID=
for /f "tokens=2 delims=:,}" %%a in ('curl.exe -s -X POST -H "Content-Type: application/json" -d "@deploy/examples/stress-long.json" http://localhost:8080/api/tasks') do (
  if not defined ID set ID=%%a
)
if not defined ID (
  echo Could not submit the task. Is the coordinator up?
  exit /b 1
)
echo Submitted task %ID%
echo Waiting 10 s, then restarting the coordinator...
timeout /t 10 /nobreak >nul
docker restart coordinator1
echo Waiting 90 s for the task to finish...
timeout /t 90 /nobreak >nul
echo.
curl.exe -s http://localhost:8080/api/tasks/%ID%
echo.
echo --- events of task %ID% that mention LOST (none expected):
curl.exe -s http://localhost:8080/api/tasks/%ID%/events | findstr /c:"LOST" && echo RESULT: the task was LOST during the restart || echo RESULT: none, the task survived the restart
