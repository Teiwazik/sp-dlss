@echo off
rem Builds spdlss.dll (needs Visual Studio Build Tools with the Windows SDK, and JAVA_HOME pointing to a JDK 21).
rem Run from a "x64 Native Tools Command Prompt", or call vcvars64.bat first.
cd /d "%~dp0"
cl /nologo /LD /O2 /EHsc /MT /W3 /I"%JAVA_HOME%\include" /I"%JAVA_HOME%\include\win32" spdlss.cpp /Fe:spdlss.dll || exit /b 1
copy /y spdlss.dll ..\src\main\resources\natives\spdlss.dll
rem Optional standalone NGX test (creates and evaluates every preset without the game):
rem cl /nologo /O2 /EHsc /MT /I"%JAVA_HOME%\include" /I"%JAVA_HOME%\include\win32" test_ngx.cpp /Fe:test_ngx.exe