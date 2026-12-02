@echo off
rem ============================================================================
rem GM backend launcher (Windows). bin/gm.sh is the Linux counterpart;
rem keep the two in step -- they differ only in shell syntax.
rem
rem Both do three things and nothing else: locate the deploy root, assemble the
rem JVM options, hand everything to the packaged Spring Boot jar. Parameter
rem parsing and defaults live in Java / application.yml (they have tests);
rem a script that rewrites text is a script that can silently corrupt a file.
rem
rem ASCII only on purpose: cmd reads a .bat in the OEM codepage, and non-ASCII
rem bytes inside scripts have corrupted this repo's tooling before. The Chinese
rem explanation lives in the README next to this kit.
rem
rem Usage:
rem   bin\gm.bat                          start with conf\application.yml
rem   bin\gm.bat --server.port=18000      command line overrides the file
rem
rem Environment (all optional):
rem   JAVA_HOME      JDK 25 (the jar is compiled for release 25)
rem   GM_JAVA_OPTS   extra JVM options, default -Xms256m -Xmx1g
rem ============================================================================
setlocal

set "ROOT=%~dp0.."
for %%I in ("%ROOT%") do set "ROOT=%%~fI"
cd /d "%ROOT%"

if defined JAVA_HOME (
    set "JAVA=%JAVA_HOME%\bin\java.exe"
) else (
    set "JAVA=java"
)

if not exist "gm.jar" (
    echo Error: gm.jar not found in "%ROOT%".
    echo Run this script from the unzipped deployment kit.
    exit /b 3
)
if not exist "conf\application.yml" (
    echo Error: conf\application.yml not found.
    echo Initialize first: bin\gm-tool.bat init --password=CHANGE_ME
    exit /b 4
)

set "JAVA_OPTS=%GM_JAVA_OPTS%"
if not defined JAVA_OPTS set "JAVA_OPTS=-Xms256m -Xmx1g"

rem file:conf/ uses forward slashes on purpose: a quoted value that ends with a
rem backslash makes the backslash escape the closing quote in the C runtime
rem argument parser, and java then receives one mangled argument.
"%JAVA%" %JAVA_OPTS% ^
 -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 ^
 -jar "gm.jar" --spring.config.additional-location=file:conf/ %*

exit /b %ERRORLEVEL%
