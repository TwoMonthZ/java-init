@echo off
cd /d "%~dp0"
echo Stopping services on 8081 / 8082 / 8083 / 8084 / 8085 / 8088 / 9098 / 9099 ...
for %%P in (8081 8082 8083 8084 8085 8088 9098 9099) do (
    for /f "tokens=5" %%A in ('netstat -ano ^| findstr /r /c:":%%P .*LISTENING"') do (
        echo   kill pid=%%A port=%%P
        taskkill /F /PID %%A >nul 2>&1
    )
)
echo Done.
ping -n 3 127.0.0.1 >nul
