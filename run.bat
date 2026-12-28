@echo off
rem ============================================================
rem  run.bat - LingJing 4.1 dev edition
rem  User data lives in %APPDATA%\EchoRealm (see AppPaths.java).
rem ============================================================
cd /d "%~dp0"

set "JAVA_EXE=%JAVA_HOME%\bin\javaw.exe"
if not exist "%JAVA_EXE%" set "JAVA_EXE=javaw"

start "" "%JAVA_EXE%" -Xmx2048m -Xms256m -Dfile.encoding=UTF-8 -cp "classes;lib\*" audio.player.MusicPlayerApp
