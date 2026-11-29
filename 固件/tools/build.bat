@echo off
rem ===========================================================================
rem  CH586M firmware - headless build (no MounRiver Studio GUI needed)
rem
rem  Uses the toolchain shipped with MounRiver Studio 2 + GNU make to run the
rem  MRS-generated obj\makefile.
rem
rem  Usage:  tools\build.bat          build
rem          tools\build.bat clean    clean, then build
rem
rem  Output: obj\CUSO4_CH586M.hex        raw MRS hex (internal use)
rem          obj\CUSO4_CH586M_app.hex    release app hex (0x4000+, descriptor
rem                                     patched; OTA/merge/flash use this one)
rem          obj\CUSO4_CH586M_app.bin / .json
rem  NOTE:   obj\CUSO4_CH586M.bin is NOT produced by make (stale file since
rem          2026-09-17). The app.bin here is derived from app.hex by mk_image.py.
rem  Next:   tools\build_boot.bat  (bootloader + merged hex)
rem ===========================================================================
setlocal
if not defined MRS set "MRS=D:\MounRiver\MounRiver_Studio3\resources\app\resources\win32"
set "TC=%MRS%\components\WCH\Toolchain\RISC-V Embedded GCC12\bin"
set "MK=%MRS%\others\Build_Tools\Make\bin"
if not exist "%TC%\riscv-wch-elf-gcc.exe" echo [x] toolchain not found: %TC% & exit /b 1
if not exist "%MK%\make.exe" echo [x] make not found: %MK% & exit /b 1
where python >nul 2>nul
if errorlevel 1 echo [x] python not found in PATH (mk_image.py needs it) & exit /b 1
set "PATH=%TC%;%MK%;%PATH%"

rem ---- portable MRS makefile templates (build/app -> obj) ----
set "ROOT=%~dp0.."
if not exist "%ROOT%\obj" mkdir "%ROOT%\obj"
for %%D in (User HAL LIB Startup StdPeriphDriver) do (
  if not exist "%ROOT%\obj\%%D" mkdir "%ROOT%\obj\%%D"
  copy /Y "%ROOT%\build\app\%%D\subdir.mk" "%ROOT%\obj\%%D\subdir.mk" >nul
)
copy /Y "%ROOT%\build\app\makefile" "%ROOT%\obj\makefile" >nul
copy /Y "%ROOT%\build\app\sources.mk" "%ROOT%\obj\sources.mk" >nul
copy /Y "%ROOT%\build\app\objects.mk" "%ROOT%\obj\objects.mk" >nul

pushd "%~dp0..\obj"
if /i "%~1"=="clean" (
  make clean
  if errorlevel 1 ( popd & echo [x] clean failed & exit /b 1 )
)
make all
set RC=%ERRORLEVEL%
popd
if not "%RC%"=="0" echo [x] build failed & exit /b %RC%

rem ---- B8-OTA: normalize app hex + patch app descriptor ----
python "%~dp0mk_image.py" app ^
  --in "%~dp0..\obj\CUSO4_CH586M.hex" ^
  --out "%~dp0..\obj\CUSO4_CH586M_app.hex" ^
  --bin "%~dp0..\obj\CUSO4_CH586M_app.bin" ^
  --manifest "%~dp0..\obj\CUSO4_CH586M_app.json"
if errorlevel 1 echo [x] mk_image.py app failed & exit /b 1

echo [ok] build done: obj\CUSO4_CH586M_app.hex
exit /b 0
