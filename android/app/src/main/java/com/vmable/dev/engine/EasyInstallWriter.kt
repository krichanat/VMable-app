package com.vmable.dev.engine

import android.content.Context
import java.io.File

/**
 * VMware-style "Easy Install" for Windows: writes autounattend.xml (+ VMable guest tools) into a
 * folder that QEMU exposes to the guest as a small USB drive (vvfat). Windows Setup scans the root
 * of removable drives for autounattend.xml, so installation runs without questions.
 */
object EasyInstallWriter {
    /** Microsoft's public generic install key for Windows 11/10 Pro (installs, does not activate). */
    private const val GENERIC_PRO_KEY = "VK7JG-NPHTM-C97JM-9MPGT-3V66T"

    fun write(dir: File, vm: VmConfig, context: Context? = null) {
        dir.mkdirs()
        File(dir, "autounattend.xml").writeText(xml(vm), Charsets.UTF_8)
        if (context != null) {
            val tools = File(dir, "vmable").apply { mkdirs() }
            for (name in listOf("firstlogon.cmd", "vmable-agent.ps1")) {
                context.assets.open("guest/$name").use { i -> File(tools, name).outputStream().use { i.copyTo(it) } }
            }
        }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    fun xml(vm: VmConfig): String {
        val e = vm.easyInstall
        val arch = if (vm.arch == GuestArch.X86_64) "amd64" else "arm64"
        val comp = """processorArchitecture="$arch" publicKeyToken="31bf3856ad364e35" language="neutral" versionScope="nonSxS""""
        val user = esc(e.userName.ifBlank { "User" }.take(20))
        val pass = esc(e.password)
        val key = esc(e.productKey.ifBlank { GENERIC_PRO_KEY })
        val disk = if (vm.firmware == FirmwareType.UEFI) """
          <CreatePartitions>
            <CreatePartition wcm:action="add"><Order>1</Order><Type>EFI</Type><Size>260</Size></CreatePartition>
            <CreatePartition wcm:action="add"><Order>2</Order><Type>MSR</Type><Size>16</Size></CreatePartition>
            <CreatePartition wcm:action="add"><Order>3</Order><Type>Primary</Type><Extend>true</Extend></CreatePartition>
          </CreatePartitions>
          <ModifyPartitions>
            <ModifyPartition wcm:action="add"><Order>1</Order><PartitionID>1</PartitionID><Format>FAT32</Format><Label>System</Label></ModifyPartition>
            <ModifyPartition wcm:action="add"><Order>2</Order><PartitionID>3</PartitionID><Format>NTFS</Format><Label>Windows</Label><Letter>C</Letter></ModifyPartition>
          </ModifyPartitions>""" else """
          <CreatePartitions>
            <CreatePartition wcm:action="add"><Order>1</Order><Type>Primary</Type><Extend>true</Extend></CreatePartition>
          </CreatePartitions>
          <ModifyPartitions>
            <ModifyPartition wcm:action="add"><Order>1</Order><PartitionID>1</PartitionID><Format>NTFS</Format><Label>Windows</Label><Letter>C</Letter><Active>true</Active></ModifyPartition>
          </ModifyPartitions>"""
        val partId = if (vm.firmware == FirmwareType.UEFI) 3 else 1
        val bypass = listOf("BypassCPUCheck", "BypassTPMCheck", "BypassSecureBootCheck", "BypassRAMCheck", "BypassStorageCheck")
            .mapIndexed { i, v ->
                """        <RunSynchronousCommand wcm:action="add"><Order>${i + 1}</Order><Path>reg add HKLM\SYSTEM\Setup\LabConfig /v $v /t REG_DWORD /d 1 /f</Path></RunSynchronousCommand>"""
            }.joinToString("\n")
        val nro = if (e.skipOnlineAccount) """
        <RunSynchronousCommand wcm:action="add"><Order>1</Order><Path>reg add HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\OOBE /v BypassNRO /t REG_DWORD /d 1 /f</Path></RunSynchronousCommand>""" else ""
        val firstLogon = ('D'..'H').mapIndexed { i, d ->
            """        <SynchronousCommand wcm:action="add"><Order>${i + 1}</Order><CommandLine>cmd /c if exist $d:\vmable\firstlogon.cmd $d:\vmable\firstlogon.cmd</CommandLine></SynchronousCommand>"""
        }.joinToString("\n")
        return """<?xml version="1.0" encoding="utf-8"?>
<!-- VMable Easy Install (generated). Generic key = installs Pro unactivated; activate with your own licence. -->
<unattend xmlns="urn:schemas-microsoft-com:unattend" xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">
  <settings pass="windowsPE">
    <component name="Microsoft-Windows-International-Core-WinPE" $comp>
      <SetupUILanguage><UILanguage>en-US</UILanguage></SetupUILanguage>
      <InputLocale>0409:00000409;041e:0000041e</InputLocale>
      <SystemLocale>en-US</SystemLocale><UILanguage>en-US</UILanguage><UserLocale>en-US</UserLocale>
    </component>
    <component name="Microsoft-Windows-Setup" $comp>
      <RunSynchronous>
$bypass
      </RunSynchronous>
      <DiskConfiguration>
        <Disk wcm:action="add">
          <DiskID>0</DiskID><WillWipeDisk>true</WillWipeDisk>$disk
        </Disk>
      </DiskConfiguration>
      <ImageInstall><OSImage><InstallTo><DiskID>0</DiskID><PartitionID>$partId</PartitionID></InstallTo></OSImage></ImageInstall>
      <UserData>
        <AcceptEula>true</AcceptEula>
        <ProductKey><Key>$key</Key><WillShowUI>OnError</WillShowUI></ProductKey>
      </UserData>
    </component>
  </settings>
  <settings pass="specialize">
    <component name="Microsoft-Windows-Deployment" $comp>
      <RunSynchronous>$nro
        <RunSynchronousCommand wcm:action="add"><Order>2</Order><Path>reg add HKLM\SYSTEM\CurrentControlSet\Control\BitLocker /v PreventDeviceEncryption /t REG_DWORD /d 1 /f</Path></RunSynchronousCommand>
        <RunSynchronousCommand wcm:action="add"><Order>3</Order><Path>powercfg /hibernate off</Path></RunSynchronousCommand>
      </RunSynchronous>
    </component>
  </settings>
  <settings pass="oobeSystem">
    <component name="Microsoft-Windows-International-Core" $comp>
      <InputLocale>0409:00000409;041e:0000041e</InputLocale>
      <SystemLocale>en-US</SystemLocale><UILanguage>en-US</UILanguage><UserLocale>en-US</UserLocale>
    </component>
    <component name="Microsoft-Windows-Shell-Setup" $comp>
      <OOBE>
        <HideEULAPage>true</HideEULAPage>
        <HideOnlineAccountScreens>${e.skipOnlineAccount}</HideOnlineAccountScreens>
        <HideWirelessSetupInOOBE>true</HideWirelessSetupInOOBE>
        <ProtectYourPC>3</ProtectYourPC>
        <HideLocalAccountScreen>true</HideLocalAccountScreen>
      </OOBE>
      <UserAccounts><LocalAccounts>
        <LocalAccount wcm:action="add">
          <Name>$user</Name><Group>Administrators</Group>
          <Password><Value>$pass</Value><PlainText>true</PlainText></Password>
        </LocalAccount>
      </LocalAccounts></UserAccounts>
      <AutoLogon>
        <Enabled>true</Enabled><LogonCount>1</LogonCount><Username>$user</Username>
        <Password><Value>$pass</Value><PlainText>true</PlainText></Password>
      </AutoLogon>
      <FirstLogonCommands>
$firstLogon
      </FirstLogonCommands>
    </component>
  </settings>
</unattend>
"""
    }
}
