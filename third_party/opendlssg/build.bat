@echo off
rem Builds odg_spdlss.dll: opendlssg (GPL-3.0) as an embeddable DLL for SP-DLSS.
rem Run from an "x64 Native Tools Command Prompt" (Visual Studio Build Tools 2022, Windows SDK).
rem Usage: build.bat <opendlssg checkout>
rem   git clone https://github.com/rodjunger/opendlssgenabler opendlssg
rem   cd opendlssg ^&^& git checkout fc35813ae507f58a0a685110cc553a64cad7a79d ^&^& git submodule update --init --recursive
rem   git apply <this folder>\msvc.patch
setlocal enabledelayedexpansion
if "%~1"=="" (echo usage: build.bat ^<opendlssg checkout^> & exit /b 1)
set O=%~f1
set T=%O%\third_party
cd /d %~dp0
if not exist obj mkdir obj
set DEF=/DUNICODE /D_UNICODE /DWIN32_LEAN_AND_MEAN /DNOMINMAX /DODG_VERSION=\"0.2.0-spdlss\" /DLIBHAT_FEATURE_SSE /DLIBHAT_FEATURE_AVX512 /DLIBHAT_HINT_X86_64
set INC=/I"%O%\src" /I"%O%\third_party\streamline\include" /I"%T%\minhook\include" /I"%T%\minhook\src" /I"%T%\libhat\include" /I"%T%\lz4\lib"
set FLAGS=/nologo /c /O2 /MT /EHsc /W3 /utf-8 /Zc:__cplusplus /permissive- %DEF% %INC%
set SRC=
for %%f in (core\log core\config core\pe core\paths core\text core\hooks core\x86 app\settings app\runtime app\loader spoof\nvapi kernels\cubin kernels\fatbin kernels\device kernels\cubin_params kernels\substitute kernels\provider_index kernels\vulkan_route streamline\streamline streamline\plugin_patch vulkan\loader_hooks vulkan\reflex_pacing provider\multi_frame provider\version_policy proxy\proxy) do set SRC=!SRC! "%O%\src\%%f.cpp"
rem libhat has several files with the same name in different folders: one object file each
set N=0
for /r "%T%\libhat\src" %%f in (*.cpp) do (
  echo %%f | findstr /i "\\arm\\ \\linux\\ \\mac\\ \\unix\\" >nul || (
    set /a N+=1
    cl %FLAGS% /std:c++20 /Foobj\lh!N!.obj "%%f" || exit /b 1
  )
)
cl %FLAGS% /std:c++20 /Foobj\ %SRC% embed.cpp || exit /b 1
cl %FLAGS% /Foobj\ "%T%\minhook\src\buffer.c" "%T%\minhook\src\hook.c" "%T%\minhook\src\trampoline.c" "%T%\minhook\src\hde\hde64.c" "%T%\lz4\lib\lz4.c" || exit /b 1
link /nologo /DLL /OUT:odg_spdlss.dll obj\*.obj kernel32.lib user32.lib advapi32.lib version.lib || exit /b 1
echo BUILD OK - copy odg_spdlss.dll to src\main\resources\natives\fg\
