@echo off
setlocal enabledelayedexpansion
REM ==========================================================================
REM  Stop every service started by run.bat.
REM
REM  Kills by port, not by process name, so leftover java.exe from IDEA or a
REM  debugger is caught too. Ports are grouped the same way as run.bat:
REM    808x platform / business
REM    818x study labs
REM    919x raw TCP (netty)
REM ==========================================================================

cd /d "%~dp0"

echo Stopping services on 8081 8082 8088 8181 8182 8183 8184 8185 8186 8187 8188 8189 9198 9199 ...
echo.

for %%P in (8081 8082 8088 8181 8182 8183 8184 8185 8186 8187 8188 8189 9198 9199) do (
    for /f "tokens=5" %%A in ('netstat -ano ^| findstr /r /c:":%%P .*LISTENING"') do (
        echo   killing pid %%A on port %%P
        taskkill /F /PID %%A >nul 2>&1
    )
)

echo.
echo Waiting for ports to be released...
ping -n 4 127.0.0.1 >nul

echo Remaining listeners on our ports (should be empty):
set "_any=0"
for %%P in (8081 8082 8088 8181 8182 8183 8184 8185 8186 8187 8188 8189 9198 9199) do (
    netstat -ano | findstr /r /c:":%%P .*LISTENING" >nul 2>&1
    if not errorlevel 1 (
        echo   still listening: %%P
        set "_any=1"
    )
)
if "!_any!"=="0" echo   none
echo.
echo Middleware (MySQL / Redis / Nacos) is NOT stopped by this script.
endlocal
