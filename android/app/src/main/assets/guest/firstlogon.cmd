@echo off
rem VMable first-logon tuning (runs once). Windows Update stays enabled.
powercfg /setactive 8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Explorer\VisualEffects" /v VisualFXSetting /t REG_DWORD /d 2 /f
reg add "HKCU\Control Panel\Desktop" /v MenuShowDelay /t REG_SZ /d 0 /f
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize" /v EnableTransparency /t REG_DWORD /d 0 /f
sc config SysMain start= disabled
sc config WSearch start= delayed-auto
rem Report TPM / Secure Boot / system info for VMable checks
powershell -NoProfile -Command "$t=Get-Tpm; $sb=try{Confirm-SecureBootUEFI}catch{'unsupported'}; $os=Get-CimInstance Win32_OperatingSystem; @('TPM present: '+$t.TpmPresent,'TPM ready: '+$t.TpmReady,'TPM spec: '+(Get-CimInstance -Namespace root/cimv2/security/microsofttpm -Class Win32_Tpm).SpecVersion,'Secure Boot: '+$sb,'OS: '+$os.Caption+' '+$os.Version,'RAM MB: '+[int]($os.TotalVisibleMemorySize/1024)) | Out-File C:\vmable-report.txt -Encoding utf8"
start notepad C:\vmable-report.txt
rem VMable guest agent (clipboard sharing) - runs hidden at every logon
if not exist C:\ProgramData\VMable mkdir C:\ProgramData\VMable
for %%D in (D E F) do if exist %%D:\vmable\vmable-agent.ps1 copy /y %%D:\vmable\vmable-agent.ps1 C:\ProgramData\VMable\vmable-agent.ps1
reg add "HKLM\Software\Microsoft\Windows\CurrentVersion\Run" /v VMableAgent /t REG_SZ /d "conhost.exe --headless powershell.exe -NoProfile -ExecutionPolicy Bypass -File C:\ProgramData\VMable\vmable-agent.ps1" /f
start "" conhost.exe --headless powershell.exe -NoProfile -ExecutionPolicy Bypass -File C:\ProgramData\VMable\vmable-agent.ps1
