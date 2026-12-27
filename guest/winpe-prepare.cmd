@echo off
rem VMable: runs inside WinPE on the PC (scripts/winpe-run.sh).
rem  vmable\unattend.xml   -> make an applied install.wim bootable + offline unattend + agent
rem  vmable\winpe-tune.cmd -> offline performance tuning (works on installed systems too)
wpeinit
set WIN=
for %%L in (C D E F G H I J) do if not defined WIN if exist %%L:\Windows\System32\config\SOFTWARE set WIN=%%L:
set MEDIA=
for %%L in (C D E F G H I J) do if exist %%L:\vmable\nul if exist %%L:\efi\microsoft set MEDIA=%%L:
if not defined WIN goto fail
mountvol S: /s
if not exist S:\ (
  >X:\dp.txt echo select disk 0
  >>X:\dp.txt echo select partition 1
  >>X:\dp.txt echo assign letter=S
  diskpart /s X:\dp.txt
)
if not exist %MEDIA%\vmable\unattend.xml goto tune
bcdboot %WIN%\Windows /s S: /f UEFI /l en-us > %WIN%\vmable-bcdboot.log 2>&1
mkdir %WIN%\Windows\Panther
copy /y %MEDIA%\vmable\unattend.xml %WIN%\Windows\Panther\unattend.xml
mkdir %WIN%\ProgramData\VMable
copy /y %MEDIA%\vmable\firstlogon.cmd %WIN%\ProgramData\VMable\firstlogon.cmd
copy /y %MEDIA%\vmable\vmable-agent.ps1 %WIN%\ProgramData\VMable\vmable-agent.ps1
if exist S:\EFI\Microsoft\Boot\BCD echo ok> %WIN%\vmable-prep.ok
:tune
if exist %MEDIA%\vmable\winpe-tune.cmd call %MEDIA%\vmable\winpe-tune.cmd %WIN% S:
:fail
wpeutil shutdown
