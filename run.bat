@echo off
setlocal
if not exist "out\proton\Main.class" (
    call "%~dp0build.bat"
    if errorlevel 1 exit /b %ERRORLEVEL%
)
java -cp out proton.Main %*
exit /b %ERRORLEVEL%
