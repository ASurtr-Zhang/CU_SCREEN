@echo off
rem ===========================================================================
rem  CH586M resident bootloader + merged image build (B8-OTA)
rem
rem  Prerequisite: run tools\build.bat first (creates obj\CUSO4_CH586M_app.hex)
rem
rem  Usage:  tools\build_boot.bat          build bootloader + merge
rem          tools\build_boot.bat clean    clean bootloader, rebuild, merge
rem
rem  Output: obj_boot\CUSO4_CH586M_boot.hex      bootloader (0x0000~0x3FFF)
rem          obj_boot\CUSO4_CH586M_merged.hex    one-shot programmer image
rem          obj_boot\CUSO4_CH586M_merged.bin / .json
rem
rem  WARNING: never flash only app or only bootloader:
rem    - app only: 0x0000 has no executable bootloader;
rem    - bootloader only: 0x4000+ is empty -> NO FIRMWARE screen;
rem    - raw MRS obj\CUSO4_CH586M.hex: no descriptor patch/gap fill -> rejected;
rem    - first flash / repair must use merged hex.
rem ===========================================================================
setlocal
if not defined MRS set "MRS=D:\MounRiver\MounRiver_Studio3\resources\app\resources\win32"
set "TC=%MRS%\components\WCH\Toolchain\RISC-V Embedded GCC12\bin"
set "MK=%MRS%\others\Build_Tools\Make\bin"
if not exist "%TC%\riscv-wch-elf-gcc.exe" echo [x] toolchain not found: %TC% & exit /b 1
if not exist "%MK%\make.exe" echo [x] make not found: %MK% & exit /b 1
where python >nul 2>nul
if errorlevel 1 echo [x] python not found in PATH (mk_image.py needs it) & exit /b 1
if not exist "%~dp0..\obj\CUSO4_CH586M_app.hex" (
  echo [x] app release hex not found: obj\CUSO4_CH586M_app.hex
  echo     run tools\build.bat first
  exit /b 1
)
set "PATH=%TC%;%MK%;%PATH%"
if not exist "%~dp0..\obj_boot" mkdir "%~dp0..\obj_boot"
pushd "%~dp0..\obj_boot"
if /i "%~1"=="clean" (
  make clean
  if errorlevel 1 ( popd & echo [x] clean failed & exit /b 1 )
)
make all
set RC=%ERRORLEVEL%
popd
if not "%RC%"=="0" echo [x] bootloader build failed & exit /b %RC%

rem ---- B8-OTA: boot (0x0000~0x3FFF) + app (0x4000+) -> merged ----
python "%~dp0mk_image.py" merge ^
  --boot "%~dp0..\obj_boot\CUSO4_CH586M_boot.hex" ^
  --app "%~dp0..\obj\CUSO4_CH586M_app.hex" ^
  --out "%~dp0..\obj_boot\CUSO4_CH586M_merged.hex" ^
  --bin "%~dp0..\obj_boot\CUSO4_CH586M_merged.bin" ^
  --manifest "%~dp0..\obj_boot\CUSO4_CH586M_merged.json"
if errorlevel 1 echo [x] mk_image.py merge failed & exit /b 1

echo [ok] build done: obj_boot\CUSO4_CH586M_merged.hex
exit /b 0
