@echo off
rem ===========================================================================
rem  Build the GENERIC OTA release image (no per-unit SN / KEY provision header)
rem
rem  Why: obj\CUSO4_CH586M_app.hex is what gets published to the server for OTA.
rem  If User\sn_provision.h or User\key_provision.h is present, the image bakes a
rem  specific SN / device key into flash and a blank device receiving it would be
rem  provisioned with the WRONG values. This script temporarily moves those
rem  headers out of the build, builds clean, then restores them.
rem
rem  Usage:  tools\build_release_ota.bat
rem  Output: obj\CUSO4_CH586M_app.hex  (verify with tools\check_release_clean.py)
rem ===========================================================================
setlocal
set "ROOT=%~dp0.."
set "HOLD=%ROOT%\obj\_provision_hold"
if not exist "%HOLD%" mkdir "%HOLD%"
set MOVED=0
for %%F in (sn_provision.h key_provision.h) do (
  if exist "%ROOT%\User\%%F" (
    move /y "%ROOT%\User\%%F" "%HOLD%\%%F" >nul && set MOVED=1
    echo [i] held out: User\%%F
  )
)
call "%ROOT%\tools\build.bat" clean
set RC=%ERRORLEVEL%
for %%F in (sn_provision.h key_provision.h) do (
  if exist "%HOLD%\%%F" (
    move /y "%HOLD%\%%F" "%ROOT%\User\%%F" >nul
    echo [i] restored: User\%%F
  )
)
if not "%RC%"=="0" ( echo [x] build failed & exit /b %RC% )
echo [ok] release image built: obj\CUSO4_CH586M_app.hex
echo [i] now run: python tools\check_release_clean.py
exit /b 0
