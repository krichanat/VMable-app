@echo off
rem VMable: runs once as SYSTEM when Windows setup finishes (before the first logon).
set LOG=C:\vmable-setupcomplete.log
echo %date% %time% > %LOG%
rem High performance plan, never sleep/hibernate, power button = shut down (app "Shut down")
powercfg /setactive 8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c >> %LOG% 2>&1
powercfg /hibernate off >> %LOG% 2>&1
for %%X in (monitor-timeout-ac standby-timeout-ac disk-timeout-ac monitor-timeout-dc standby-timeout-dc) do powercfg /change %%X 0 >> %LOG% 2>&1
powercfg /setacvalueindex SCHEME_CURRENT SUB_BUTTONS PBUTTONACTION 3 >> %LOG% 2>&1
powercfg /setdcvalueindex SCHEME_CURRENT SUB_BUTTONS PBUTTONACTION 3 >> %LOG% 2>&1
powercfg /setactive SCHEME_CURRENT >> %LOG% 2>&1
rem The host already compresses guest RAM (zram): compressing again inside Windows only costs emulated CPU
powershell -NoProfile -Command "Disable-MMAgent -MemoryCompression -PageCombining -ApplicationPreLaunch" >> %LOG% 2>&1
rem Scheduled background work that is pointless in a VM on an emulated CPU
for %%T in ("\Microsoft\Windows\Application Experience\Microsoft Compatibility Appraiser"
            "\Microsoft\Windows\Application Experience\ProgramDataUpdater"
            "\Microsoft\Windows\Application Experience\StartupAppTask"
            "\Microsoft\Windows\Customer Experience Improvement Program\Consolidator"
            "\Microsoft\Windows\Customer Experience Improvement Program\UsbCeip"
            "\Microsoft\Windows\Defrag\ScheduledDefrag"
            "\Microsoft\Windows\DiskDiagnostic\Microsoft-Windows-DiskDiagnosticDataCollector"
            "\Microsoft\Windows\Maintenance\WinSAT"
            "\Microsoft\Windows\Windows Error Reporting\QueueReporting"
            "\Microsoft\Windows\Feedback\Siuf\DmClient"
            "\Microsoft\Windows\Feedback\Siuf\DmClientOnScenarioDownload"
            "\Microsoft\Windows\Maps\MapsUpdateTask"
            "\Microsoft\Windows\Maps\MapsToastTask"
            "\Microsoft\Windows\CloudExperienceHost\CreateObjectTask"
            "\Microsoft\Windows\Windows Defender\Windows Defender Scheduled Scan"
            "\Microsoft\Windows\Windows Defender\Windows Defender Cache Maintenance"
            "\Microsoft\Windows\Windows Defender\Windows Defender Cleanup"
            "\Microsoft\Windows\Windows Defender\Windows Defender Verification") do schtasks /Change /TN %%T /Disable >> %LOG% 2>&1
rem Remove the same apps for accounts that already exist (offline removal only covers new users)
powershell -NoProfile -ExecutionPolicy Bypass -Command "$p='Clipchamp|BingNews|BingSearch|BingWeather|QuickAssist|GetHelp|MicrosoftOfficeHub|Solitaire|StickyNotes|OutlookForWindows|Todos|WindowsAlarms|WindowsCamera|WebExperience|CrossDevice|DevHome|FeedbackHub|SoundRecorder|Xbox|YourPhone|ZuneMusic|MSTeams|Windows.Photos|Copilot'; Get-AppxPackage -AllUsers | ?{ $_.Name -match $p -and -not $_.NonRemovable } | %%{ try { Remove-AppxPackage -Package $_.PackageFullName -AllUsers -ErrorAction Stop; 'removed ' + $_.Name } catch { 'skip ' + $_.Name } }; Get-AppxProvisionedPackage -Online | ?{ $_.DisplayName -match $p } | Remove-AppxProvisionedPackage -Online | Out-Null" >> %LOG% 2>&1
echo done >> %LOG%
