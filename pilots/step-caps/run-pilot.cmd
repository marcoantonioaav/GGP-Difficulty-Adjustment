@echo off
rem Game-length pilot at the experiment's thinking times. Resumable: rerun this file after a power cut.
cd /d "%~dp0\..\.."
:loop
"C:\Program Files\Java\jdk-17.0.1\bin\java.exe" -Xmx1536m -XX:+UseG1GC -XX:ParallelGCThreads=2 -XX:+ExitOnOutOfMemoryError -cp "build\pilot-classes;lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar" main.GameLengthPilot --games-per-cell 12 --thinking 1,5 --hard-cap 2000 --threads 6 --out build\pilot\game-lengths-1s-5s.csv >> build\pilot\pilot.out.log 2>> build\pilot\pilot.err.log
if errorlevel 1 (
  echo %date% %time% pilot JVM exited with %errorlevel%, restarting >> build\pilot\pilot.restarts.log
  timeout /t 60 /nobreak > nul
  goto loop
)
echo finished %date% %time% > build\pilot\pilot.done
