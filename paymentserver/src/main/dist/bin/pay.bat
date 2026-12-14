@echo off
setlocal
rem 支付回调入口启动脚本：默认读取 conf\application.yml，所有密钥由环境变量提供。
set "PAY_HOME=%~dp0.."
if not defined JAVA_HOME set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java.exe"
"%JAVA%" -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar "%PAY_HOME%\payment.jar" --spring.config.additional-location="file:%PAY_HOME%\conf\application.yml" %*
exit /b %ERRORLEVEL%
