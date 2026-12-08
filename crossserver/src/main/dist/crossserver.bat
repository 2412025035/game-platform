@echo off
rem =============================================================================
rem crossserver 启动脚本（Windows）。与 crossserver.sh 一一对应，只有语法不同。
rem
rem 只做三件事：定位部署根 -> 选出配置 -> 把参数原样交给
rem com.zyd.game.crossserver.CrossServerBootstrap。脚本里不做文本改写。
rem
rem 用法：
rem   crossserver.bat                     用 config\crossserver.properties 启动
rem   crossserver.bat --seconds=30        冒烟：跑 30 秒自行关闭
rem
rem 环境变量（都可选）：JAVA_HOME / CROSS_HOME / CROSS_CONFIG / CROSS_JAVA_OPTS
rem 目录布局与配置键：crossserver\README.md
rem =============================================================================

setlocal

if "%CROSS_HOME%"=="" set "CROSS_HOME=%~dp0"
cd /d "%CROSS_HOME%" || exit /b 3

if not "%JAVA_HOME%"=="" (
    set "JAVA=%JAVA_HOME%\bin\java.exe"
) else (
    set "JAVA=java"
)

if not exist "bin" if not exist "crossserver.jar" (
    echo Error: %CROSS_HOME% 下没有 bin\ 或 crossserver.jar。部署根必须有可执行类与 lib\（依赖）。 1>&2
    exit /b 3
)
if not exist "lib" (
    echo Error: %CROSS_HOME%\lib 不存在。依赖 jar 必须随包发出。 1>&2
    exit /b 3
)

if "%CROSS_CONFIG%"=="" set "CROSS_CONFIG=%CROSS_HOME%\config\crossserver.properties"
if not exist "%CROSS_CONFIG%" (
    echo Error: 找不到配置文件 %CROSS_CONFIG%（见 crossserver\README.md 的键表）。 1>&2
    exit /b 3
)

if "%CROSS_JAVA_OPTS%"=="" set "CROSS_JAVA_OPTS=-Xms512m -Xmx1g"
set "CP=%CROSS_HOME%\bin;%CROSS_HOME%\lib\*"

"%JAVA%" %CROSS_JAVA_OPTS% -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%CP%" com.zyd.game.crossserver.CrossServerBootstrap --config="%CROSS_CONFIG%" %*
exit /b %ERRORLEVEL%
