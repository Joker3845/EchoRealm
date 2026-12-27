@echo off
rem ============================================================
rem  run.bat - LingJing 4.0 dev edition (standalone runtime dir)
rem  Data isolated from v3.16: config/playlist/recent live beside
rem  this script (user.dir), so the two versions never interfere.
rem ============================================================
cd /d "%~dp0"

set "JAVA_EXE=%JAVA_HOME%\bin\javaw.exe"
if not exist "%JAVA_EXE%" set "JAVA_EXE=javaw"

start "" "%JAVA_EXE%" -Xmx2048m -Xms256m -Dfile.encoding=UTF-8 -cp "classes;lib\mysql-connector-j-8.0.33.jar;lib\gson-2.10.1.jar" audio.player.MusicPlayerApp
