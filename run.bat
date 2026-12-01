@echo off
setlocal enabledelayedexpansion
REM ==========================================================================
REM  Microservice lab launcher (group based).
REM
REM  WHY GROUPS: this machine has 16 GB RAM and only about 2 GB free. Every
REM  Spring Boot service takes 150-300 MB, so all 13 services CANNOT run at
REM  once. Start only the group you are studying. Every group also starts the
REM  gateway (8088), because both pages and APIs are reached through it.
REM
REM  Usage:
REM    run.bat app     gateway + app-yqt + app-masterdata     business demo
REM    run.bat auth    gateway + lab-auth                     RBAC console
REM    run.bat netty   gateway + lab-netty                    Netty console
REM    run.bat ai      gateway + app-masterdata + lab-ai      AI assistant
REM    run.bat data    gateway + lab-redis + lab-mq + lab-distributed
REM    run.bat http    gateway + lab-web + lab-spring + lab-ops
REM    run.bat lab     gateway + all 6 study labs  (7 services, heavy)
REM    run.bat all     everything                  (13 services, too heavy)
REM    run.bat         defaults to "app"
REM
REM  Middleware must be running first (see start-middleware.bat):
REM    MySQL 8.0 127.0.0.1:3306  integrated / Integrated@2026
REM    Redis     127.0.0.1:6379  no password
REM    Nacos     127.0.0.1:8848  standalone
REM    Ollama    127.0.0.1:11434 optional, only when AI_PROVIDER=local
REM
REM  Port plan:
REM    808x platform / business : 8081 yqt, 8082 masterdata, 8088 gateway
REM    818x study labs          : 8181 auth, 8182 ai, 8183 netty,
REM                               8184 redis, 8185 mq, 8186 distributed,
REM                               8187 web, 8188 spring, 8189 ops
REM    919x raw TCP (no HTTP)   : 9199 netty blocking, 9198 netty offloaded
REM ==========================================================================

cd /d "%~dp0"

set JAVA_HOME=D:\Jdk\jdk1.8
set MVN=D:\env\apache-maven-3.6.3\bin\mvn.cmd
set LOGDIR=%~dp0logs\runtime
if not exist "%LOGDIR%" mkdir "%LOGDIR%"

REM Heap cap. Do not remove: 13 services x default heap will swap this box.
set JVM_OPTS=-Dfile.encoding=UTF-8 -Xmx256m -XX:+UseSerialGC

REM AI model source: mock / local / cloud
set AI_PROVIDER=mock

REM ----- which group ------------------------------------------------------
set GROUP=%~1
if "%GROUP%"=="" set GROUP=app
echo Group: %GROUP%
echo.

REM ----- build once -------------------------------------------------------
REM lab-ops is the last module in the reactor, so its jar is the best sentinel.
if not exist "lab\lab-ops\target\lab-ops.jar" (
    echo First run: building all modules, please wait...
    call "%MVN%" -B -o -DskipTests package
    if errorlevel 1 (
        echo BUILD FAILED. Check the Maven output above.
        echo Hint: this box has no access to Maven Central, the build must stay
        echo       offline ^(-o^) and use the local repository plus the Aliyun mirror.
        pause
        exit /b 1
    )
)

REM ----- gateway is the entry point, always start it first -----------------
call :start_one platform-gateway 8088 "platform\platform-gateway\target\platform-gateway-2.0.0.jar"

if /i "%GROUP%"=="app"   goto grp_app
if /i "%GROUP%"=="auth"  goto grp_auth
if /i "%GROUP%"=="netty" goto grp_netty
if /i "%GROUP%"=="ai"    goto grp_ai
if /i "%GROUP%"=="data"  goto grp_data
if /i "%GROUP%"=="http"  goto grp_http
if /i "%GROUP%"=="lab"   goto grp_lab
if /i "%GROUP%"=="all"   goto grp_all

echo Unknown group: %GROUP%
echo Known groups: app auth netty ai data http lab all
goto finish

:grp_app
call :start_one app-masterdata 8082 "app\app-masterdata\target\app-masterdata.jar"
call :start_one app-yqt 8081 "app\app-yqt\target\app-yqt.jar"
goto finish

:grp_auth
call :start_one lab-auth 8181 "lab\lab-auth\target\lab-auth.jar"
goto finish

:grp_netty
call :start_one lab-netty 8183 "lab\lab-netty\target\lab-netty.jar"
goto finish

:grp_ai
REM lab-ai calls app-masterdata through Nacos (lb://app-masterdata), so the
REM masterdata service must be up as well, otherwise the tools return errors.
call :start_one app-masterdata 8082 "app\app-masterdata\target\app-masterdata.jar"
call :start_one lab-ai 8182 "lab\lab-ai\target\lab-ai.jar" "--integrated.ai.provider=%AI_PROVIDER%"
goto finish

:grp_data
call :start_one lab-redis 8184 "lab\lab-redis\target\lab-redis.jar"
call :start_one lab-mq 8185 "lab\lab-mq\target\lab-mq.jar"
call :start_one lab-distributed 8186 "lab\lab-distributed\target\lab-distributed.jar"
goto finish

:grp_http
call :start_one lab-web 8187 "lab\lab-web\target\lab-web.jar"
call :start_one lab-spring 8188 "lab\lab-spring\target\lab-spring.jar"
call :start_one lab-ops 8189 "lab\lab-ops\target\lab-ops.jar"
goto finish

:grp_lab
call :start_one lab-auth 8181 "lab\lab-auth\target\lab-auth.jar"
call :start_one lab-netty 8183 "lab\lab-netty\target\lab-netty.jar"
call :start_one lab-redis 8184 "lab\lab-redis\target\lab-redis.jar"
call :start_one lab-mq 8185 "lab\lab-mq\target\lab-mq.jar"
call :start_one lab-distributed 8186 "lab\lab-distributed\target\lab-distributed.jar"
call :start_one lab-web 8187 "lab\lab-web\target\lab-web.jar"
goto finish

:grp_all
call :start_one app-masterdata 8082 "app\app-masterdata\target\app-masterdata.jar"
call :start_one app-yqt 8081 "app\app-yqt\target\app-yqt.jar"
call :start_one lab-auth 8181 "lab\lab-auth\target\lab-auth.jar"
call :start_one lab-ai 8182 "lab\lab-ai\target\lab-ai.jar" "--integrated.ai.provider=%AI_PROVIDER%"
call :start_one lab-netty 8183 "lab\lab-netty\target\lab-netty.jar"
call :start_one lab-redis 8184 "lab\lab-redis\target\lab-redis.jar"
call :start_one lab-mq 8185 "lab\lab-mq\target\lab-mq.jar"
call :start_one lab-distributed 8186 "lab\lab-distributed\target\lab-distributed.jar"
call :start_one lab-web 8187 "lab\lab-web\target\lab-web.jar"
call :start_one lab-spring 8188 "lab\lab-spring\target\lab-spring.jar"
call :start_one lab-ops 8189 "lab\lab-ops\target\lab-ops.jar"
goto finish

:finish
echo.
echo Waiting for the started services to become ready (about 45 seconds)...
ping -n 46 127.0.0.1 >nul

start "" http://localhost:8088/

echo.
echo Home page (module navigation + live status):  http://localhost:8088/
echo Short paths:  /demo  /rbac  /netty  /redis  /mq  /dist  /web  /spring  /ops
echo Nacos console: http://localhost:8848/nacos
echo.
echo Study labs and their ports:
echo   8184 lab-redis        key design, Lua atomicity, pipeline, delay queue
echo   8185 lab-mq           Redis Stream, consumer group, retry, dead letter
echo   8186 lab-distributed  idempotency, lease, eventual consistency, retry, ID
echo   8187 lab-web          SSE, backpressure, timeout chain, thread pool
echo   8188 lab-spring       lifecycle, DI, autoconfig, AOP, transaction traps
echo   8189 lab-ops          metrics, tracing, health, structured logs, deploy
echo   8181 lab-auth         RBAC login service
echo   8182 lab-ai           langchain4j assistant (provider=%AI_PROVIDER%)
echo   8183 lab-netty        Netty console, raw TCP on 9199/9198
echo.
echo Raw TCP (netty, not reachable through the gateway):
echo   telnet 127.0.0.1 9199   then PING / TIME / SLOW 500 / WHO / BYE
echo.
echo Logs: %LOGDIR%
echo Stop everything: stop.bat
pause
endlocal
exit /b 0

REM ------------------------------------------------------------------------
REM  start_one <logname> <port> <jar relative to this script> [extra args...]
REM  Skips the service when its port is already listening, so running this
REM  script twice does not spawn duplicate JVMs.
REM ------------------------------------------------------------------------
:start_one
setlocal
set "_name=%~1"
set "_port=%~2"
set "_jar=%~3"
set "_extra=%~4"

netstat -ano | findstr /r /c:":%_port% .*LISTENING" >nul 2>&1
if not errorlevel 1 (
    echo [skip] %_name% : port %_port% already listening
    endlocal
    exit /b 0
)

echo [start] %_name% : port %_port%
if "%_extra%"=="" (
    start "%_name%-%_port%" /min cmd /c ""%JAVA_HOME%\bin\java.exe" %JVM_OPTS% -jar "%~dp0%_jar%" > "%LOGDIR%\%_name%.out.log" 2>&1"
) else (
    start "%_name%-%_port%" /min cmd /c ""%JAVA_HOME%\bin\java.exe" %JVM_OPTS% -jar "%~dp0%_jar%" %_extra% > "%LOGDIR%\%_name%.out.log" 2>&1"
)
endlocal
exit /b 0
