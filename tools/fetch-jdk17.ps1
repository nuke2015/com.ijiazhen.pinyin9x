param(
  [Parameter(Mandatory=$true)][string]$ZipPath,
  [Parameter(Mandatory=$true)][string]$FileName
)
$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$ProgressPreference = 'SilentlyContinue'
$urls = @(
  "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jdk/x64/windows/$FileName",
  "https://mirrors.ustc.edu.cn/Adoptium/17/jdk/x64/windows/$FileName",
  "https://mirrors.huaweicloud.com/adoptium/17/jdk/x64/windows/$FileName",
  "https://aka.ms/download-jdk/microsoft-jdk-17.0.16-windows-x64.zip",
  "https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.20.1%2B1/$FileName"
)
New-Item -ItemType Directory -Force -Path (Split-Path $ZipPath) | Out-Null
foreach ($url in $urls) {
  try {
    Write-Host "Downloading: $url"
    Invoke-WebRequest -Uri $url -OutFile $ZipPath -UseBasicParsing
    if ((Test-Path $ZipPath) -and ((Get-Item $ZipPath).Length -ge 10000000)) {
      Write-Host "Download complete:" (Get-Item $ZipPath).Length
      exit 0
    }
  } catch {
    Write-Host "Mirror failed:" $_.Exception.Message
  }
}
exit 1
