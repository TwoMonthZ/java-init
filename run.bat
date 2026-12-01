@echo off
REM ==========================================================================
REM  Microservice launcher: start 6 services, then open the demo page.
REM
REM  Middleware required (must be running first):
REM    - MySQL 8.0  127.0.0.1:3306   user integrated / Integrated@2026
REM    - Redis      127.0.0.1:6379   no password
REM    - Nacos      127.0.0.1:8848   standalone mode
REM    - Ollama     127.0.0.1:11434  optional, only when AI_PROVIDER=local
REM  See README chapter 2 for how to start them (start-middleware.bat).
REM
REM  Ports:
REM    8081 yqt-service       9098 netty offloaded TCP   (not HTTP)
REM    8082 masterdata-svc    9099 netty blocking TCP    (not HTTP)
REM    8083 ai-service        8085 netty HTTP control plane
REM    8084 auth-service      8088 gateway (the only entry point)
REM ==========================================================================

cd /d "%~dp0"

set JAVA_HOME=D:\Jdk\jdk1.8
set MVN=D:\env\apache-maven-3.6.3\bin\mvn.cmd
set LOGDIR=%~dp0logs\runtime
if not exist "%LOGDIR%" mkdir "%LOGDIR%"

REM AI model source: mock / local / cloud
REM   mock  - fake model, offline, default (works in any environment)
REM   local - local Ollama, requires "ollama serve" + pulled model
REM   cloud - OpenAI-compatible cloud, requires INTEGRATED_AI_CLOUD_API_KEY
set AI_PROVIDER=mock

REM Build if any jar is missing (netty is last in the reactor, so it is a good sentinel).
REM Building with -DskipTests: unit tests run in "mvn clean package", not on every launch.
if not exist integrated-netty-service\target\integrated-netty-service.jar (
    echo First run: building all modules...
    call "%MVN%" -B -DskipTests package
    if errorlevel 1 (
        echo Build failed. Check Maven and the local repository.
        pause
        exit /b 1
    )
)

echo Starting integrated-masterdata-service (8082)...
start "masterdata-8082" /min cmd /c ""%JAVA_HOME%\bin\java.exe" -Dfile.encoding=UTF-8 -jar "%~dp0integrated-masterdata-service\target\integrated-masterdata-service.jar" > "%LOGDIR%\masterdata.out.log" 2>&1"

echo Starting integrated-yqt-service (8081)...
start "yqt-8081" /min cmd /c ""%JAVA_HOME%\bin\java.exe" -Dfile.encoding=UTF-8 -jar "%~dp0integrated-yqt-service\target\integrated-yqt-service.jar" > "%LOGDIR%\yqt.out.log" 2>&1"

echo Starting integrated-ai-service (8083, provider=%AI_PROVIDER%)...
start "ai-8083" /min cmd /c ""%JAVA_HOME%\bin\java.exe" -Dfile.encoding=UTF-8 -jar "%~dp0integrated-ai-service\target\integrated-ai-service.jar" --integrated.ai.provider=%AI_PROVIDER% > "%LOGDIR%\ai.out.log" 2>&1"

echo Starting integrated-auth-service (8084)...
start "auth-8084" /min cmd /c ""%JAVA_HOME%\bin\java.exe" -Dfile.encoding=UTF-8 -jar "%~dp0integrated-auth-service\target\integrated-auth-service.jar" > "%LOGDIR%\auth.out.log" 2>&1"

echo Starting integrated-netty-service (8085 + TCP 9098/9099)...
start "netty-8085" /min cmd /c ""%JAVA_HOME%\bin\java.exe" -Dfile.encoding=UTF-8 -jar "%~dp0integrated-netty-service\target\integrated-netty-service.jar" > "%LOGDIR%\netty.out.log" 2>&1"

echo Starting integrated-gateway (8088)...
start "gateway-8088" /min cmd /c ""%JAVA_HOME%\bin\java.exe" -Dfile.encoding=UTF-8 -jar "%~dp0integrated-gateway\target\integrated-gateway-2.0.0.jar" > "%LOGDIR%\gateway.out.log" 2>&1"

echo Waiting for services to become ready (about 45 seconds)...
ping -n 46 127.0.0.1 >nul

start "" http://localhost:8088/rbac

echo.
echo Endpoints:
echo   http://localhost:8088/rbac                        RBAC admin console (admin / Admin@2026)
echo   http://localhost:8088/netty                       Netty learning console
echo   http://localhost:8088/demo                        demo console
echo   http://localhost:8088/rest/services/masterdata    master data receiver
echo   http://localhost:8088/api/masterdata/orgs         debug: persisted orgs
echo   http://localhost:8088/demo/api/cache              two-level cache stats
echo   http://localhost:8088/ai/state                    AI provider state
echo   http://localhost:8088/auth/state                  auth service state (no login)
echo   http://localhost:8088/netty/state                 netty state (no login)
echo   http://localhost:8848/nacos                       service registry
echo.
echo Raw TCP (netty, NOT reachable through the gateway):
echo   9099 blocking    (business runs on the EventLoop)
echo   9098 offloaded   (business runs on a 4-thread pool)
echo   try: telnet 127.0.0.1 9099    then type PING / TIME / SLOW 500 / WHO / BYE
echo.
echo Accounts: admin/Admin@2026  hequn/Invest@2026  zhangsan/Tech@2026
echo           zhaoliu/Finance@2026  lisi/Finance@2026  wangwu/Audit@2026
echo AI provider = %AI_PROVIDER%  (edit AI_PROVIDER at the top of this file)
echo Logs: %LOGDIR%
pause
