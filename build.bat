@echo off
setlocal EnableDelayedExpansion
if not exist out mkdir out
(for /r src %%F in (*.java) do (
    set "P=%%F"
    echo "!P:\=/!"
)) > sources.txt
if errorlevel 1 (
    del /q sources.txt 2>nul
    exit /b 1
)
javac --limit-modules java.base,java.desktop -encoding UTF-8 -d out @sources.txt
set "RC=%ERRORLEVEL%"
del /q sources.txt 2>nul
exit /b %RC%
