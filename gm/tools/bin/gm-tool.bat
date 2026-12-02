@echo off
rem ============================================================================
rem GM deployment tool (Windows). bin/gm-tool.sh is the Linux counterpart;
rem keep the two in step -- they differ only in shell syntax.
rem
rem ASCII only (see gm.bat). The tool itself lives in Java
rem (com.zyd.game.gm.tools.GmDeploy, with unit tests); this script only locates
rem the deploy root and hands the arguments over.
rem
rem Usage:
rem   bin\gm-tool.bat init --password=PLAINTEXT
rem   bin\gm-tool.bat init --password-hash="{bcrypt}..." --operator=ops
rem   bin\gm-tool.bat hash PLAINTEXT
rem   bin\gm-tool.bat check
rem
rem init   writes conf\application.yml (refuses to overwrite without --force)
rem hash   prints a {bcrypt} digest for gm.security.operators[*].password
rem check  verifies the layout (gm.jar / conf\application.yml / web) and prints a checklist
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

"%JAVA%" -Dloader.main=com.zyd.game.gm.tools.GmDeploy ^
 -cp "gm.jar" org.springframework.boot.loader.launch.PropertiesLauncher %*

exit /b %ERRORLEVEL%
