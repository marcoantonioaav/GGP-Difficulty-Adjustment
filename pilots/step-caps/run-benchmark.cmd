@echo off
rem Game-length benchmark, near-best agents (alpha 984.375 vs itself), 1 s and 5 s per move.
rem Resumable: rerun after a power cut. Runs at Normal priority      (machine is shared with the Risk RL jobs).
cd /d "%~dp0\..\.."
:loop
start "" /normal      /wait /b "C:\Program Files\Java\jdk-17.0.1\bin\java.exe" -Xmx1536m -XX:+UseG1GC -XX:ParallelGCThreads=2 -XX:+ExitOnOutOfMemoryError -cp "build\pilot-classes;lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar" main.ProgressPilot --games-per-cell 12 --thinking 1,5 --alpha 984.375 --hard-cap 2000 --threads 6 --out build\pilot\benchmark-best.csv >> build\pilot\benchmark.out.log 2>> build\pilot\benchmark.err.log
if errorlevel 1 (
  echo %date% %time% benchmark JVM exited with %errorlevel%, restarting >> build\pilot\benchmark.restarts.log
  timeout /t 60 /nobreak > nul
  goto loop
)
echo finished %date% %time% > build\pilot\benchmark.done
