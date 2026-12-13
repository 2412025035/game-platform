@echo off
setlocal
rem 登录网关启动脚本：默认读取 conf\application.yml，所有密钥由环境变量提供。
set "LOGIN_HOME=%~dp0.."
if not defined JAVA_HOME set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java.exe"
"%JAVA%" -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar "%LOGIN_HOME%\login.jar" --spring.config.additional-location="file:%LOGIN_HOME%\conf\application.yml" %*
exit /b %ERRORLEVEL%
