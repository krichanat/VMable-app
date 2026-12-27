# VMable guest agent (runs hidden at logon).
# Shares the clipboard (text) with Android over QEMU's user network:
#   10.0.2.100:7777 is a QEMU guestfwd that ends in the VMable app.
# Protocol: one line per message, "T <base64 UTF-8 text>".
Add-Type -AssemblyName System.Windows.Forms
$ErrorActionPreference = 'SilentlyContinue'
$hostAddr = '10.0.2.100'; $port = 7777
$lastText = ''

function Get-ClipText {
    try { if ([Windows.Forms.Clipboard]::ContainsText()) { return [Windows.Forms.Clipboard]::GetText() } } catch {}
    return $null
}

while ($true) {
    $client = New-Object System.Net.Sockets.TcpClient
    try { $client.Connect($hostAddr, $port) } catch { Start-Sleep -Seconds 3; continue }
    $stream = $client.GetStream()
    $reader = New-Object System.IO.StreamReader($stream, [Text.Encoding]::ASCII)
    $writer = New-Object System.IO.StreamWriter($stream, [Text.Encoding]::ASCII)
    $writer.AutoFlush = $true
    $lastText = Get-ClipText
    $buf = ''
    try {
        while ($client.Connected) {
            # Android -> Windows
            while ($stream.DataAvailable) {
                $line = $reader.ReadLine()
                if ($line -and $line.StartsWith('T ')) {
                    $text = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($line.Substring(2)))
                    $lastText = $text
                    try { [Windows.Forms.Clipboard]::SetText($text) } catch {}
                }
            }
            # Windows -> Android
            $now = Get-ClipText
            if ($now -ne $null -and $now -ne $lastText) {
                $lastText = $now
                $writer.WriteLine('T ' + [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($now)))
            }
            Start-Sleep -Milliseconds 400
        }
    } catch {}
    try { $client.Close() } catch {}
    Start-Sleep -Seconds 2
}
