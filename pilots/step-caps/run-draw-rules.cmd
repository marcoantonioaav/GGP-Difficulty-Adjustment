@echo off
rem Validation of OfficialDrawRules with mixed-alpha agents and the experiment's caps: 1 s, then 5 s per move.
rem Resumable: rerun after a power cut.
cd /d "%~dp0\..\.."
:loop1
start "" /normal /wait /b "C:\Program Files\Java\jdk-17.0.1\bin\java.exe" -Xmx1536m -XX:+UseG1GC -XX:ParallelGCThreads=2 -XX:+ExitOnOutOfMemoryError -cp "build\pilot-classes;lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar" main.DrawRulesPilot --games-per-cell 6 --thinking 1 --threads 6 --out build\pilot\draw-rules-1s.csv >> build\pilot\draw-rules.out.log 2>> build\pilot\draw-rules.err.log
if errorlevel 1 (
  echo %date% %time% 1s pilot JVM exited with %errorlevel%, restarting >> build\pilot\draw-rules.restarts.log
  timeout /t 60 /nobreak > nul
  goto loop1
)
echo 1s finished %date% %time% > build\pilot\draw-rules-1s.done
:loop5
start "" /normal /wait /b "C:\Program Files\Java\jdk-17.0.1\bin\java.exe" -Xmx1536m -XX:+UseG1GC -XX:ParallelGCThreads=2 -XX:+ExitOnOutOfMemoryError -cp "build\pilot-classes;lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar" main.DrawRulesPilot --games-per-cell 6 --thinking 5 --threads 6 --out build\pilot\draw-rules-5s.csv >> build\pilot\draw-rules.out.log 2>> build\pilot\draw-rules.err.log
if errorlevel 1 (
  echo %date% %time% 5s pilot JVM exited with %errorlevel%, restarting >> build\pilot\draw-rules.restarts.log
  timeout /t 60 /nobreak > nul
  goto loop5
)
echo finished %date% %time% > build\pilot\draw-rules.done
