@echo off
rem windowbench 启动脚本（Windows）。与 windowbench.sh 一一对应，只做三件事：
rem   定位发行根 -> 拼 classpath -> 把参数原样转给入口类。
rem 参数解析/默认值全在 Java 里（有用法说明、有单测），脚本里不重复一份。
rem
rem 用法：
rem   windowbench.bat fleet --script=sworn-ready --players=10 --duration=20 --host=10.0.0.5 --port=9100 --zone=1
rem   windowbench.bat fleet --dry-run
rem   windowbench.bat advise --targets=targets\example-modules.xml

setlocal
set "ROOT=%~dp0"
cd /d "%ROOT%"

if "%~1"=="" (
    echo 用法: %~nx0 ^<fleet^|single^|scenario^> [参数...]
    echo 例：  %~nx0 fleet --script=sworn-ready --players=10 --duration=20 --host=10.0.0.5 --port=9100 --zone=1
    exit /b 2
)

set "MODE=%~1"
shift

if /i "%MODE%"=="fleet"    set "MAIN=com.zyd.game.windowbench.cli.FleetMain"
if /i "%MODE%"=="single"   set "MAIN=com.zyd.game.windowbench.cli.SingleRunMain"
if /i "%MODE%"=="scenario" set "MAIN=com.zyd.game.windowbench.cli.ScenarioMain"
if not defined MAIN (
    echo 未知模式 '%MODE%'（只支持 fleet / single / scenario） 1>&2
    exit /b 2
)

if defined JAVA_HOME (
    set "JAVA=%JAVA_HOME%\bin\java.exe"
) else (
    set "JAVA=java"
)

"%JAVA%" -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Duser.language=en -Duser.country=US -cp "bin;lib/*" %MAIN% %*
exit /b %ERRORLEVEL%
