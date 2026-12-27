@echo off
rem VMable offline tuning of an applied Windows 11 image (runs inside WinPE on the PC).
rem   %1 = Windows volume (e.g. C:)   %2 = ESP letter (e.g. S:)
rem Goal: fewest background processes, least RAM and CPU on an emulated (TCG) CPU.
setlocal enabledelayedexpansion
set W=%~1
set ESP=%~2
set LOG=%W%\vmable-tune.log
echo VMable tune %date% %time% > %LOG%

rem ---- 1. Remove provisioned apps (never installed for new users) --------------------------
Dism /English /Image:%W%\ /Get-ProvisionedAppxPackages > %W%\vmable-appx.txt 2>&1
for %%P in (Clipchamp.Clipchamp Microsoft.BingNews Microsoft.BingSearch Microsoft.BingWeather
            MicrosoftCorporationII.QuickAssist Microsoft.GetHelp Microsoft.MicrosoftOfficeHub
            Microsoft.MicrosoftSolitaireCollection Microsoft.MicrosoftStickyNotes Microsoft.OutlookForWindows
            Microsoft.Todos Microsoft.WindowsAlarms Microsoft.WindowsCamera MicrosoftWindows.Client.WebExperience
            MicrosoftWindows.CrossDevice Microsoft.Windows.DevHome Microsoft.WindowsFeedbackHub
            Microsoft.WindowsSoundRecorder Microsoft.XboxGamingOverlay Microsoft.XboxIdentityProvider
            Microsoft.XboxSpeechToTextOverlay Microsoft.Xbox.TCUI Microsoft.YourPhone Microsoft.ZuneMusic
            MSTeams Microsoft.Windows.Photos Microsoft.Copilot Microsoft.Windows.Ai.Copilot.Provider) do (
  for /f "tokens=2 delims=: " %%N in ('findstr /b /c:"PackageName : %%P_" %W%\vmable-appx.txt') do (
    echo remove %%N >> %LOG%
    Dism /English /Image:%W%\ /Remove-ProvisionedAppxPackage /PackageName:%%N >> %LOG% 2>&1
  )
)

rem ---- 2. Offline registry -----------------------------------------------------------------
reg load HKLM\OFFSOFT %W%\Windows\System32\config\SOFTWARE >> %LOG% 2>&1
reg load HKLM\OFFSYS  %W%\Windows\System32\config\SYSTEM   >> %LOG% 2>&1
reg load HKLM\OFFDEF  %W%\Users\Default\NTUSER.DAT          >> %LOG% 2>&1
set S=HKLM\OFFSOFT
set Y=HKLM\OFFSYS\ControlSet001
set D=HKLM\OFFDEF

rem -- policies: no consumer apps, widgets, Copilot, telemetry, background apps, web search
call :dw "%S%\Policies\Microsoft\Windows\CloudContent" DisableWindowsConsumerFeatures 1
call :dw "%S%\Policies\Microsoft\Windows\CloudContent" DisableCloudOptimizedContent 1
call :dw "%S%\Policies\Microsoft\Windows\CloudContent" DisableSoftLanding 1
call :dw "%S%\Policies\Microsoft\Dsh" AllowNewsAndInterests 0
call :dw "%S%\Policies\Microsoft\Windows\WindowsCopilot" TurnOffWindowsCopilot 1
call :dw "%S%\Policies\Microsoft\Windows\WindowsAI" DisableAIDataAnalysis 1
call :dw "%S%\Policies\Microsoft\Windows\DataCollection" AllowTelemetry 0
call :dw "%S%\Policies\Microsoft\Windows\Windows Search" AllowCortana 0
call :dw "%S%\Policies\Microsoft\Windows\Windows Search" DisableWebSearch 1
call :dw "%S%\Policies\Microsoft\Windows\Windows Search" ConnectedSearchUseWeb 0
call :dw "%S%\Policies\Microsoft\Windows\AppPrivacy" LetAppsRunInBackground 2
call :dw "%S%\Policies\Microsoft\WindowsStore" AutoDownload 2
call :dw "%S%\Policies\Microsoft\Windows\DeliveryOptimization" DODownloadMode 0
call :dw "%S%\Policies\Microsoft\Windows\WindowsUpdate\AU" AUOptions 2
call :dw "%S%\Policies\Microsoft\Windows\WindowsUpdate" ExcludeWUDriversInQualityUpdate 1
call :dw "%S%\Policies\Microsoft\Windows\System" EnableActivityFeed 0
call :dw "%S%\Policies\Microsoft\Windows\System" PublishUserActivities 0
call :dw "%S%\Policies\Microsoft\Windows\GameDVR" AllowGameDVR 0
call :dw "%S%\Policies\Microsoft\Windows\Windows Error Reporting" Disabled 1
call :dw "%S%\Policies\Microsoft\Edge" StartupBoostEnabled 0
call :dw "%S%\Policies\Microsoft\Edge" BackgroundModeEnabled 0
call :dw "%S%\Policies\Microsoft\Edge" HideFirstRunExperience 1
call :dw "%S%\Policies\Microsoft\Windows Defender" DisableAntiSpyware 1
call :dw "%S%\Policies\Microsoft\Windows Defender\Real-Time Protection" DisableRealtimeMonitoring 1
call :dw "%S%\Policies\Microsoft\Windows Defender\Spynet" SpynetReporting 0
call :dw "%S%\Policies\Microsoft\Windows Defender\Spynet" SubmitSamplesConsent 2
call :dw "%S%\Microsoft\Windows NT\CurrentVersion\Schedule\Maintenance" MaintenanceDisabled 1
call :dw "%S%\Microsoft\Windows\CurrentVersion\OOBE" BypassNRO 1

rem -- services: 4 = disabled
for %%V in (DiagTrack dmwappushservice SysMain WSearch WerSvc Spooler Fax RemoteRegistry MapsBroker lfsvc
            RetailDemo XblAuthManager XblGameSave XboxGipSvc XboxNetApiSvc WinDefend WdNisSvc WdFilter WdBoot
            WdNisDrv Sense wscsvc DPS WdiServiceHost WdiSystemHost PcaSvc TrkWks PhoneSvc wisvc SCardSvr
            WbioSrvc icssvc DoSvc diagsvc DusmSvc edgeupdate edgeupdatem) do (
  reg query "%Y%\Services\%%V" >nul 2>&1 && reg add "%Y%\Services\%%V" /v Start /t REG_DWORD /d 4 /f >> %LOG% 2>&1
)

rem -- kernel / memory / filesystem
call :dw "%Y%\Control\Session Manager\Memory Management" FeatureSettingsOverride 3
call :dw "%Y%\Control\Session Manager\Memory Management" FeatureSettingsOverrideMask 3
call :dw "%Y%\Control\Session Manager\Memory Management\PrefetchParameters" EnablePrefetcher 0
call :dw "%Y%\Control\Session Manager\Memory Management\PrefetchParameters" EnableSuperfetch 0
call :dw "%Y%\Control\Session Manager\Power" HiberbootEnabled 0
call :dw "%Y%\Control\Power" HibernateEnabled 0
call :dw "%Y%\Control\FileSystem" NtfsDisable8dot3NameCreation 1
reg add "%Y%\Control\FileSystem" /v NtfsDisableLastAccessUpdate /t REG_DWORD /d 0x80000001 /f >> %LOG% 2>&1
call :dw "%Y%\Control\DeviceGuard" EnableVirtualizationBasedSecurity 0
call :dw "%Y%\Control\DeviceGuard\Scenarios\HypervisorEnforcedCodeIntegrity" Enabled 0
call :dw "%Y%\Control\Remote Assistance" fAllowToGetHelp 0
call :dw "%Y%\Control\PriorityControl" Win32PrioritySeparation 38
call :dw "%Y%\Control\BitLocker" PreventDeviceEncryption 1

rem -- user profiles: Default (future users) + every existing account
call :user HKLM\OFFDEF
for /d %%U in (%W%\Users\*) do (
  if /i not "%%~nxU"=="Default" if /i not "%%~nxU"=="Public" if exist "%%U\NTUSER.DAT" (
    reg load HKLM\OFFUSR "%%U\NTUSER.DAT" >> %LOG% 2>&1 && (call :user HKLM\OFFUSR & reg unload HKLM\OFFUSR >> %LOG% 2>&1)
    rem already set up: run the one-time online part at the next logon
    reg add "%S%\Microsoft\Windows\CurrentVersion\RunOnce" /v VMableTune /t REG_SZ /d "cmd /c C:\Windows\Setup\Scripts\SetupComplete.cmd" /f >> %LOG% 2>&1
  )
)

reg unload HKLM\OFFDEF  >> %LOG% 2>&1
reg unload HKLM\OFFSYS  >> %LOG% 2>&1
reg unload HKLM\OFFSOFT >> %LOG% 2>&1

rem ---- 3. Boot: no boot animation, no menu wait, no hypervisor ------------------------------
set B=/store %ESP%\EFI\Microsoft\Boot\BCD
bcdedit %B% /timeout 0 >> %LOG% 2>&1
bcdedit %B% /set {default} bootux disabled >> %LOG% 2>&1
bcdedit %B% /set {default} hypervisorlaunchtype off >> %LOG% 2>&1
bcdedit %B% /set {default} bootmenupolicy standard >> %LOG% 2>&1

rem ---- 4. One-time online tweaks (SYSTEM, before first logon) -------------------------------
mkdir %W%\Windows\Setup\Scripts 2>nul
copy /y %~dp0setupcomplete.cmd %W%\Windows\Setup\Scripts\SetupComplete.cmd >> %LOG% 2>&1
echo done >> %LOG%
exit /b 0

:user
reg add "%~1\Software\Microsoft\Windows\CurrentVersion\Explorer\VisualEffects" /v VisualFXSetting /t REG_DWORD /d 2 /f >> %LOG% 2>&1
reg add "%~1\Control Panel\Desktop" /v UserPreferencesMask /t REG_BINARY /d 9012038010000000 /f >> %LOG% 2>&1
reg add "%~1\Control Panel\Desktop" /v MenuShowDelay /t REG_SZ /d 0 /f >> %LOG% 2>&1
reg add "%~1\Control Panel\Desktop" /v DragFullWindows /t REG_SZ /d 0 /f >> %LOG% 2>&1
reg add "%~1\Control Panel\Desktop\WindowMetrics" /v MinAnimate /t REG_SZ /d 0 /f >> %LOG% 2>&1
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize" EnableTransparency 0
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\Explorer\Advanced" TaskbarAnimations 0
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\Explorer\Advanced" ListviewAlphaSelect 0
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\Explorer\Advanced" ListviewShadow 0
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\Explorer\Advanced" TaskbarDa 0
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\Explorer\Advanced" TaskbarMn 0
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\Explorer\Advanced" ShowTaskViewButton 0
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\Explorer\Advanced" Start_IrisRecommendations 0
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\BackgroundAccessApplications" GlobalUserDisabled 1
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\Search" BingSearchEnabled 0
call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\Search" SearchboxTaskbarMode 1
for %%C in (ContentDeliveryAllowed OemPreInstalledAppsEnabled PreInstalledAppsEnabled SilentInstalledAppsEnabled
            SystemPaneSuggestionsEnabled SoftLandingEnabled SubscribedContent-338388Enabled SubscribedContent-338389Enabled
            SubscribedContent-353694Enabled SubscribedContent-353696Enabled) do (
  call :dw "%~1\Software\Microsoft\Windows\CurrentVersion\ContentDeliveryManager" %%C 0
)
call :dw "%~1\Software\Microsoft\GameBar" AutoGameModeEnabled 0
reg delete "%~1\Software\Microsoft\Windows\CurrentVersion\Run" /v OneDriveSetup /f >> %LOG% 2>&1

exit /b 0

:dw
reg add "%~1" /v %2 /t REG_DWORD /d %3 /f >> %LOG% 2>&1
exit /b 0
