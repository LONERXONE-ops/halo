$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$outExe = Join-Path $dir "HaloPC.exe"

$csc = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
$wpf = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\WPF"
$fx  = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319"
$winmd = "C:\Windows\System32\WinMetadata"

if (-not (Test-Path $csc)) {
    throw "C# compiler not found at $csc"
}

$sources = @(
    (Join-Path $dir "HaloTheme.cs"),
    (Join-Path $dir "HaloConfig.cs"),
    (Join-Path $dir "AppInstaller.cs"),
    (Join-Path $dir "HaloWidgets.cs"),
    (Join-Path $dir "ClipboardVault.cs"),
    (Join-Path $dir "WindowsServices.cs"),
    (Join-Path $dir "IslandWindow.cs"),
    (Join-Path $dir "SettingsWindow.cs"),
    (Join-Path $dir "Program.cs")
)

$icoPath = Join-Path $dir "halo.ico"
$iconArg = @()
if (Test-Path $icoPath) {
    $iconArg = @("/win32icon:$icoPath")
}

# Stop running HaloPC / installed Halo if currently open
Get-Process -Name "HaloPC" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
Get-Process -Name "Halo" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
Start-Sleep -Milliseconds 250

& $csc /nologo /target:winexe /platform:x64 /optimize+ `
    @iconArg `
    /out:$outExe `
    /r:"$wpf\PresentationCore.dll" `
    /r:"$wpf\PresentationFramework.dll" `
    /r:"$wpf\WindowsBase.dll" `
    /r:"$fx\System.Xaml.dll" `
    /r:"$fx\System.dll" `
    /r:"$fx\System.Core.dll" `
    /r:"$fx\System.Drawing.dll" `
    /r:"$fx\System.Windows.Forms.dll" `
    /r:"$fx\System.Runtime.dll" `
    /r:"$fx\System.Threading.Tasks.dll" `
    /r:"$winmd\Windows.Foundation.winmd" `
    /r:"$winmd\Windows.ApplicationModel.winmd" `
    /r:"$winmd\Windows.Media.winmd" `
    /r:"$winmd\Windows.Storage.winmd" `
    $sources

if ($LASTEXITCODE -ne 0) {
    throw "HaloPC compilation failed with exit code $LASTEXITCODE"
}

$info = Get-Item $outExe
Write-Host "Built HaloPC.exe successfully ($($info.Length) bytes): $outExe"
