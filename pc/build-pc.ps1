$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$csc = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
$wpf = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\WPF"
$outExe = Join-Path $dir "HaloPC.exe"

& $csc /nologo /target:winexe /optimize+ `
    "/out:$outExe" `
    "/reference:$wpf\PresentationFramework.dll" `
    "/reference:$wpf\PresentationCore.dll" `
    "/reference:$wpf\WindowsBase.dll" `
    "/reference:System.Xaml.dll" `
    "/reference:System.Windows.Forms.dll" `
    "/reference:System.Drawing.dll" `
    (Join-Path $dir "HaloPC.cs")

Write-Output "Built $outExe ($([Math]::Round((Get-Item $outExe).Length / 1KB, 1)) KB)"
