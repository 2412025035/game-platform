@echo off
rem ============================================================================
rem mainserver launcher (Windows). mainserver.sh is the Linux counterpart;
rem keep the two in step -- they differ only in shell syntax.
rem
rem Both do three things and nothing else: locate the deploy root, assemble the
rem -D list, hand everything to com.zyd.game.gameserver.ServerLauncher.
rem No text rewriting in here: parameter parsing and defaults live in Java
rem (they have tests), and a script that rewrites text is a script that can
rem silently corrupt a file.
rem
rem ASCII only on purpose: cmd reads a .bat in the OEM codepage, and non-ASCII
rem bytes inside scripts have corrupted this repo's tooling before. The Chinese
rem explanation of every variable is in mainserver/docs/own-engine-deployment.md.
rem
rem Usage:
rem   mainserver.bat [args passed to ServerLauncher...]
rem
rem   Example:
rem     mainserver.bat                        start (there is only one engine)
rem
rem   Everything on the command line is forwarded to ServerLauncher and
rem   ignored there. Rolling back means running the OLD DEPLOY (old jar +
rem   msadmin.bat, untouched), not adding a flag; see
rem   mainserver/docs/own-engine-deployment.md section 6.
rem
rem Environment (all optional):
rem   JAVA_HOME         JDK 25. The build targets release 25; JDK 11 cannot load
rem                     the classes and fails with an unhelpful bytecode error.
rem   MS_HOME           deploy root, default = the directory of this script.
rem   MS_WORKSPACE      workspace folder under config\, default = empty -> config\
rem   MS_ENGINE_CONFIG  own-engine yaml directory, default = the business
rem                     config directory (they usually live together).
rem   MS_PROTO_ROOT     holds proto_desc_set\ and proto_mapping\, default =
rem                     <root>\proto
rem   MS_JAVA_OPTS      extra JVM options, default = -Xms512m -Xmx2g
rem ============================================================================

setlocal

set "ROOT=%~dp0"
rem %~dp0 always ends with a backslash; MS_HOME usually does not. Normalise it so
rem the "%ROOT%bin" style below does not produce "...rootbin". A doubled
rem backslash (when MS_HOME does end with one) is tolerated by every Windows API
rem this script touches, and cmd has no cheap endsWith.
if defined MS_HOME set "ROOT=%MS_HOME%\"
cd /d "%ROOT%"

if defined JAVA_HOME (
    set "JAVA=%JAVA_HOME%\bin\java.exe"
) else (
    set "JAVA=java"
)

if not exist "bin" (
    echo Error: "%ROOT%bin" not found. The deploy root must contain bin\ ^(the mainserver jar or classes^) and lib\ ^(its dependencies^).
    exit /b 3
)
if not exist "lib" (
    echo Error: "%ROOT%lib" not found. See mainserver/docs/own-engine-deployment.md for the layout.
    exit /b 3
)

rem Business config: msConfig.xml + msWorkspaceConfig.xml (+ log4j2.xml).
rem No trailing backslash on purpose: a quoted path that ends with one, such as
rem "-Dfoo=C:\cfg\", makes the backslash escape the closing quote in the C
rem runtime's argument parser -- java then receives one long mangled argument
rem and just prints its usage page (measured 2026-11-16). Append the separator
rem where the value needs it instead.
set "CFG=%ROOT%config"
if defined MS_WORKSPACE set "CFG=%ROOT%config\%MS_WORKSPACE%"

rem Engine config: the yaml set. Defaults to the business directory because a
rem deploy that uses the own engine keeps both in one place.
set "ECFG=%CFG%"
if defined MS_ENGINE_CONFIG set "ECFG=%MS_ENGINE_CONFIG%"

set "PROTO=%ROOT%proto"
if defined MS_PROTO_ROOT set "PROTO=%MS_PROTO_ROOT%"

set "JAVA_OPTS=%MS_JAVA_OPTS%"
if not defined JAVA_OPTS set "JAVA_OPTS=-Xms512m -Xmx2g"

rem Two groups of properties, deliberately separate: com.zyd.game.mainserver.*
rem is read by the business config loader, com.zyd.game.engine.* by the engine.
rem Setting only one group starts the engine but leaves the business side without
rem configuration (or the other way round), and the error shows up in the other
rem module. Details: mainserver/docs/own-engine-deployment.md section 4.
"%JAVA%" %JAVA_OPTS% ^
 -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 ^
 -Dlog4j.configurationFile="%CFG%\log4j2.xml" ^
 -Dcom.zyd.game.mainserver.configPath="%CFG%" ^
 -Dcom.zyd.game.mainserver.workspaceConfigPath="%CFG%" ^
 -Dcom.zyd.game.engine.configPath="%ECFG%" ^
 -Dcom.zyd.game.engine.workspaceConfigPath="%ECFG%\workspace.yaml" ^
 -Dcom.zyd.game.engine.protoDescSetPath="%PROTO%\proto_desc_set" ^
 -Dcom.zyd.game.engine.protoMappingPath="%PROTO%\proto_mapping" ^
 -Djava.library.path="%ROOT%native_library" ^
 -cp "bin;lib\*" ^
 com.zyd.game.gameserver.ServerLauncher %*

exit /b %ERRORLEVEL%
