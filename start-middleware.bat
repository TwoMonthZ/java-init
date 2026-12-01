@echo off
REM ==========================================================================
REM  Start the middleware that the 5 services depend on.
REM  Run this BEFORE clicking Run in IDEA, otherwise every service exits with
REM  "NacosException: Client not connected, current status:STARTING".
REM
REM    MySQL 8.0  127.0.0.1:3306   Windows service "MySQL8"
REM    Redis      127.0.0.1:6379   D:\env\redis\redis-server.exe
REM    Nacos      127.0.0.1:8848   D:\env\nacos\bin\startup.cmd -m standalone
REM    Ollama     127.0.0.1:11434  optional, only when AI provider = local
REM
REM  Usage:
REM    start-middleware.bat              MySQL + Redis + Nacos
REM    start-middleware.bat with-ollama  ... and Ollama too
REM ==========================================================================

setlocal
cd /d "%~dp0"

set JAVA_HOME=D:\Jdk\jdk1.8
set REDIS_EXE=D:\env\redis\redis-server.exe
set NACOS_HOME=D:\env\nacos
set NACOS_BAT=D:\env\nacos\bin\startup.cmd
set OLLAMA_EXE=D:\env\ollama\ollama.exe
set LOGDIR=%~dp0logs\runtime
if not exist "%LOGDIR%" mkdir "%LOGDIR%"

REM ---------------------------------------------------------------- MySQL 8.0
sc query MySQL8 | findstr /c:"RUNNING" >nul 2>&1
if errorlevel 1 (
    echo [1/3] Starting MySQL 8.0 ...
    net start MySQL8 >nul 2>&1
    if errorlevel 1 (
        echo       FAILED. Run this script as Administrator, or start the
        echo       "MySQL8" service manually from services.msc
    ) else (
        echo       started
    )
) else (
    echo [1/3] MySQL 8.0 already running
)

REM -------------------------------------------------------------------- Redis
call :portcheck 6379
if errorlevel 1 (
    echo [2/3] Redis already running
) else (
    echo [2/3] Starting Redis ...
    if not exist "%REDIS_EXE%" (
        echo       FAILED. Not found: %REDIS_EXE%
    ) else (
        start "redis-6379" /min "%REDIS_EXE%" > "%LOGDIR%\redis.out.log" 2>&1
        call :waitport 6379 15
    )
)

REM -------------------------------------------------------------------- Nacos
call :portcheck 8848
if errorlevel 1 (
    echo [3/3] Nacos already running
) else (
    echo [3/3] Starting Nacos in standalone mode ...
    if not exist "%NACOS_BAT%" (
        echo       FAILED. Not found: %NACOS_BAT%
    ) else (
        REM /D sets the working directory: Derby (Nacos embedded storage) writes
        REM derby.log and work\ into the CURRENT directory, which would otherwise
        REM litter the project root.
        start "nacos-8848" /D "%NACOS_HOME%" /min cmd /c ""%NACOS_BAT%" -m standalone < NUL > "%LOGDIR%\nacos.out.log" 2>&1"
        call :waitport 8848 60
    )
)

REM ------------------------------------------------------------------- Ollama
if /i "%~1"=="with-ollama" (
    call :portcheck 11434
    if errorlevel 1 (
        echo [opt] Ollama already running
    ) else (
        echo [opt] Starting Ollama ...
        if exist "%OLLAMA_EXE%" (
            start "ollama-11434" /min "%OLLAMA_EXE%" serve > "%LOGDIR%\ollama.out.log" 2>&1
            call :waitport 11434 20
        ) else (
            echo       skipped, not found: %OLLAMA_EXE%
        )
    )
)

echo.
echo ---------------------------------------------------------------
call :portstate 3306  "MySQL 8.0"
call :portstate 6379  "Redis"
call :portstate 8848  "Nacos HTTP"
call :portstate 9848  "Nacos gRPC"
if /i "%~1"=="with-ollama" call :portstate 11434 "Ollama"
echo ---------------------------------------------------------------
echo Nacos console: http://localhost:8848/nacos  (nacos / nacos)
echo Now go back to IDEA and click Run on any service.
echo.
REM "silent" may be given as the 1st or 2nd argument (e.g. "with-ollama silent"),
REM so scan every argument before deciding whether to pause.
set _pause=1
for %%A in (%*) do if /i "%%A"=="silent" set _pause=0
if "%_pause%"=="1" pause
exit /b 0

REM --------------------------------------------------------------------------
REM  :portcheck  - exit code 1 when the port is already LISTENING, 0 otherwise
REM --------------------------------------------------------------------------
:portcheck
netstat -ano | findstr /r /c:":%~1 .*LISTENING" >nul 2>&1
if errorlevel 1 ( exit /b 0 ) else ( exit /b 1 )

REM --------------------------------------------------------------------------
REM  :waitport port seconds  - poll until listening, then print "ready"
REM --------------------------------------------------------------------------
:waitport
setlocal enabledelayedexpansion
set /a _total=%~2
set /a _left=%~2
:waitloop
call :portcheck %~1
if errorlevel 1 (
    set /a _used=_total-_left
    echo       ready after !_used! second^(s^)
    endlocal & exit /b 0
)
set /a _left-=1
if !_left! leq 0 (
    echo       TIMEOUT. The port never opened, check %LOGDIR%
    endlocal & exit /b 1
)
ping -n 2 127.0.0.1 >nul
goto waitloop

REM --------------------------------------------------------------------------
REM  :portstate port "label"
REM --------------------------------------------------------------------------
:portstate
call :portcheck %~1
if errorlevel 1 (
    echo   %~1  %~2 : LISTEN
) else (
    echo   %~1  %~2 : down
)
exit /b 0