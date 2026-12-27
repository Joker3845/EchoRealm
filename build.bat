@echo off
setlocal enabledelayedexpansion
rem =====================================================================
rem  build.bat - LingJing 4.x clean build / deploy
rem
rem  build.bat                 clean build  -> dist\MusicPlayer_<ver>.jar
rem  build.bat deploy          clean build + copy to 4.0exe\...\app
rem  build.bat deploy 4.0.3    same, with an explicit version tag
rem
rem  Why clean every time:
rem    Old builds left stale nested classes in classes\ and they were
rem    packed into the jar. Wiping the output first keeps the jar honest.
rem  Note: this file must stay GBK-encoded (Chinese paths below).
rem =====================================================================
cd /d "%~dp0"

set "JAVAC=%JAVA_HOME%\bin\javac.exe"
set "JAREXE=%JAVA_HOME%\bin\jar.exe"
if not exist "%JAVAC%" set "JAVAC=javac"
if not exist "%JAREXE%" set "JAREXE=jar"

set "VER=%~2"
if "%VER%"=="" (
  for /f %%i in ('powershell -NoProfile -Command "Get-Date -Format yyyyMMdd_HHmm"') do set "VER=%%i"
)

echo [1/4] clean output
if exist classes rd /s /q classes
mkdir classes
if not exist dist mkdir dist

echo [2/4] compile (javac)
rem relative paths in the argfile: project dir name has CJK, absolute paths break
if exist "%TEMP%\lj_sources.txt" del "%TEMP%\lj_sources.txt" >nul
for %%f in (src\java\audio\player\*.java) do echo %%f>>"%TEMP%\lj_sources.txt"
"%JAVAC%" -encoding UTF-8 -nowarn -cp "lib\gson-2.10.1.jar;lib\mysql-connector-j-8.0.33.jar" -d classes "@%TEMP%\lj_sources.txt"
if errorlevel 1 (
  echo.
  echo [FAIL] compile error - jar not built.
  del "%TEMP%\lj_sources.txt" >nul 2>nul
  exit /b 1
)
del "%TEMP%\lj_sources.txt" >nul 2>nul

echo [3/4] package (jar)
"%JAREXE%" cf "dist\MusicPlayer_%VER%.jar" -C classes .
if errorlevel 1 (
  echo [FAIL] jar failed.
  exit /b 1
)
for /f %%c in ('dir /b /s classes\*.class ^| find /c /v ""') do set "CNT=%%c"
echo      dist\MusicPlayer_%VER%.jar   (%CNT% classes)

if /i not "%~1"=="deploy" goto :done

echo [4/4] deploy
set "APPDIR=..\4.0exe\ñö¾³4.0\app"
if not exist "%APPDIR%\src\python\transcode.py" set "APPDIR=D:\EchoRealm\4.0exe\ñö¾³4.0\app"
if not exist "%APPDIR%\src\python\transcode.py" (
  echo [FAIL] app dir not found - check APPDIR in build.bat
  exit /b 1
)
if not exist "%APPDIR%\bak" mkdir "%APPDIR%\bak"
if exist "%APPDIR%\MusicPlayer.jar" copy /y "%APPDIR%\MusicPlayer.jar" "%APPDIR%\bak\MusicPlayer_prev_%VER%.jar" >nul
copy /y "dist\MusicPlayer_%VER%.jar" "%APPDIR%\MusicPlayer.jar" >nul
xcopy /y /e /i "src\python\*.py" "%APPDIR%\src\python\" >nul
echo      jar -^> %APPDIR%\MusicPlayer.jar
echo      py  -^> %APPDIR%\src\python\

:done
echo.
echo [OK] %VER%
endlocal