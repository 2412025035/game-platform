@echo off
rem ============================================================================
rem dev-run.bat - start a service / process from the source tree (Windows).
rem The .sh next to it does the same with shell syntax; keep the two in step.
rem
rem It does three things and nothing else:
rem   1. mvn compile <module>            (upstream modules come from target\classes)
rem   2. mvn dependency:build-classpath  (cached under target\dev-run\)
rem   3. java -cp "<module classes + deps>" <main class> <args...>
rem
rem Module target\classes directories are put BEFORE the dependency jars so a
rem stale jar in the local repository cannot shadow the code being edited.
rem
rem Targets (run with no second argument to see the list):
rem   mainserver        com.zyd.game.gameserver.ServerLauncher
rem   crossserver       com.zyd.game.crossserver.CrossServerBootstrap
rem   loginserver       com.zyd.game.loginserver.LoginApplication
rem   gm                com.zyd.game.gm.GmApplication
rem   warzone-publish   com.zyd.game.rpc.warzone.publish.WarZonePublishProcess
rem   rpc-crossserver   com.zyd.game.rpc.crossserver.CrossServerProcess
rem   engine-demo       com.zyd.game.engine.demo.RunEngine
rem   windowbench       com.zyd.game.windowbench.tools.RunSingle
rem   config-studio     com.zyd.game.config.export.ConfigStudioMain
rem   proto-gen-web     com.zyd.game.tools.protogen.ProtoGenWebMain
rem   sql-console       com.zyd.game.sql.console.SqlConsoleMain
rem
rem Usage:
rem   scripts\dev-run.bat mainserver
rem   scripts\dev-run.bat crossserver --config=config\crossserver.properties
rem   scripts\dev-run.bat gm "--gm.security.operators[0].username=ops" ...
rem
rem Environment (all optional): JAVA_HOME (preferred over PATH - PATH may be an
rem older JDK; the classes target release 25).
rem ============================================================================

setlocal EnableDelayedExpansion

rem Capture the script directory BEFORE shift: %~dp0 tracks %0, and shift
rem moves %0 onto the next argument ("pushd %~dp0.." then leaves the repo).
set "SCRIPT_DIR=%~dp0"

rem The JVM prints UTF-8 (-Dstdout.encoding below); a default cmd console is
rem OEM (GBK on zh-CN) and would garble it. Switch to UTF-8 only around the
rem java call (Maven prints in the OEM code page and must stay readable), and
rem restore the original code page on exit.
set "OLD_CP="
for /f "tokens=2 delims=:" %%C in ('chcp') do set "OLD_CP=%%C"
set "OLD_CP=%OLD_CP: =%"

set "APP=%~1"
if "%APP%"=="" goto usage
if /i "%APP%"=="mainserver" (
    set "MODULE=mainserver"
    set "MAIN=com.zyd.game.gameserver.ServerLauncher"
    goto targetReady
)
if /i "%APP%"=="crossserver" (
    set "MODULE=crossserver"
    set "MAIN=com.zyd.game.crossserver.CrossServerBootstrap"
    goto targetReady
)
if /i "%APP%"=="loginserver" (
    set "MODULE=loginserver"
    set "MAIN=com.zyd.game.loginserver.LoginApplication"
    goto targetReady
)
if /i "%APP%"=="gm" (
    set "MODULE=gm"
    set "MAIN=com.zyd.game.gm.GmApplication"
    goto targetReady
)
if /i "%APP%"=="warzone-publish" (
    set "MODULE=server-rpc"
    set "MAIN=com.zyd.game.rpc.warzone.publish.WarZonePublishProcess"
    goto targetReady
)
if /i "%APP%"=="rpc-crossserver" (
    set "MODULE=server-rpc"
    set "MAIN=com.zyd.game.rpc.crossserver.CrossServerProcess"
    goto targetReady
)
if /i "%APP%"=="engine-demo" (
    set "MODULE=engine-demo"
    set "MAIN=com.zyd.game.engine.demo.RunEngine"
    goto targetReady
)
if /i "%APP%"=="windowbench" (
    set "MODULE=windowbench"
    set "MAIN=com.zyd.game.windowbench.tools.RunSingle"
    goto targetReady
)
if /i "%APP%"=="config-studio" (
    set "MODULE=tools\config-export"
    set "MAIN=com.zyd.game.config.export.ConfigStudioMain"
    goto targetReady
)
if /i "%APP%"=="proto-gen-web" (
    set "MODULE=tools\proto-gen"
    set "MAIN=com.zyd.game.tools.protogen.ProtoGenWebMain"
    goto targetReady
)
if /i "%APP%"=="sql-console" (
    set "MODULE=tools\sql-console"
    set "MAIN=com.zyd.game.sql.console.SqlConsoleMain"
    goto targetReady
)
goto usage

:targetReady
rem Collect the remaining arguments, re-quoted one by one (shift does not
rem change %*, so the original command line cannot be reused after shift).
set "ARGS="
shift
:collect
if "%~1"=="" goto collected
set "ARGS=!ARGS! "%~1""
shift
goto collect
:collected

pushd "%SCRIPT_DIR%.." || goto fail3
set "REPO=%CD%"

if defined JAVA_HOME (
    set "JAVA=%JAVA_HOME%\bin\java.exe"
) else (
    set "JAVA=java"
)

echo [dev-run] mvn compile %MODULE% ...
rem Try -am first so uncommitted upstream changes are compiled from source
rem (reactor resolves sibling modules to target\classes, not installed jars).
rem Fall back to the module alone: -am also builds modules that are only TEST
rem dependencies (crossserver's tests use mainserver), and one broken sibling
rem must not block starting the target. Intermediate attempts go to a log so
rem their errors do not scroll by when a later attempt succeeds.
set "MVN_LOG=%TEMP%\dev-run-mvn-%RANDOM%.log"
call mvn -q -o -pl %MODULE% -am compile -DskipTests > "%MVN_LOG%" 2>&1
if errorlevel 1 call mvn -q -o -pl %MODULE% compile -DskipTests >> "%MVN_LOG%" 2>&1
if errorlevel 1 call mvn -q -pl %MODULE% -am compile -DskipTests >> "%MVN_LOG%" 2>&1
if errorlevel 1 (
    call mvn -q -pl %MODULE% compile -DskipTests
    if errorlevel 1 (
        echo [dev-run] 编译失败，前几次尝试的输出：
        type "%MVN_LOG%"
        del "%MVN_LOG%" >nul 2>&1
        popd & goto fail1
    )
)
del "%MVN_LOG%" >nul 2>&1

if not exist "target\dev-run" mkdir "target\dev-run"
rem Absolute path on purpose: Maven resolves -Dmdep.outputFile relative to the
rem MODULE basedir, not to the current directory.
set "CP_FILE=%CD%\target\dev-run\%APP%-classpath.txt"
call mvn -q -o -pl %MODULE% dependency:build-classpath "-Dmdep.outputFile=%CP_FILE%" "-Dmdep.pathSeparator=;"
if errorlevel 1 (
    call mvn -q -pl %MODULE% dependency:build-classpath "-Dmdep.outputFile=%CP_FILE%" "-Dmdep.pathSeparator=;"
    if errorlevel 1 (popd & goto fail1)
)

rem Own module first, then every other compiled module (depth 2 covers
rem top-level modules and tools\*), so edited classes win over installed jars.
set "MODULE_CP=%MODULE%\target\classes"
for /d %%D in (*) do (
    if /i not "%%D"=="%MODULE%" if exist "%%D\target\classes" set "MODULE_CP=!MODULE_CP!;%%D\target\classes"
    for /d %%E in ("%%D\*") do (
        if /i not "%%E"=="%MODULE%" if exist "%%E\target\classes" set "MODULE_CP=!MODULE_CP!;%%E\target\classes"
    )
)
rem set /p truncates at 1023 characters, and the dependency list is longer
rem (mainserver's is several KB), so splice the file in with for /f instead:
rem it reads line by line, and a classpath file is a single line.
set "DEPS="
for /f "usebackq delims=" %%L in ("%CP_FILE%") do set "DEPS=!DEPS!%%L"
set "CP=!MODULE_CP!;!DEPS!"

echo [dev-run] java -cp ^<module classes + deps^> %MAIN% !ARGS!
chcp 65001 >nul
"%JAVA%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "!CP!" %MAIN% !ARGS!
set "CODE=%ERRORLEVEL%"
if defined OLD_CP chcp %OLD_CP% >nul
popd
exit /b %CODE%

:fail1
set "CODE=1"
goto restore

:fail3
set "CODE=3"
goto restore

:restore
if defined OLD_CP chcp %OLD_CP% >nul
exit /b %CODE%

:usage
echo Usage: %~nx0 ^<target^> [args passed to the process...]
echo Targets: mainserver crossserver loginserver gm warzone-publish rpc-crossserver
echo          engine-demo windowbench config-studio proto-gen-web sql-console
echo   scripts\dev-run.bat mainserver
echo   scripts\dev-run.bat crossserver --config=config\crossserver.properties
exit /b 2
