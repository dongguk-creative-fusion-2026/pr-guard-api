@echo off
setlocal
cd /d "%~dp0" || exit /b 1
set "PYTHONUTF8=1"
set "PY=py -3"
py -3 --version >nul 2>&1 || set "PY=python"
%PY% --version >nul 2>&1 || goto python_error
if /i "%~1"=="check" goto check
if /i "%~1"=="stop" goto stop
%PY% scripts\security_local.py up --open
goto done
:check
%PY% scripts\security_local.py check --open
goto done
:stop
%PY% scripts\security_local.py down
goto done
:python_error
echo Install Python 3.11 or newer and try again.
pause
exit /b 1
:done
set "RESULT=%errorlevel%"
pause
exit /b %RESULT%
