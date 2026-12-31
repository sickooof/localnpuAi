<#
.SYNOPSIS
    Fetches and extracts prebuilt Qualcomm Hexagon NPU / QNN / ExecuTorch binaries
    required for the NPU LLM (.pte) and Nightmare SD/DiT (.zip) engines.

.EXAMPLE
    .\scripts\fetch_npu_binaries.ps1
    .\scripts\fetch_npu_binaries.ps1 -ArchivePath C:\path\to\privatelm-npu-binaries.zip
#>
[CmdletBinding()]
param(
    [string]$ArchivePath = "",
    [string]$Repo = $(if ($env:NPU_BINARIES_REPO) { $env:NPU_BINARIES_REPO } else { "sickooof/localnpuAi" }),
    [string]$Tag = $(if ($env:NPU_BINARIES_TAG) { $env:NPU_BINARIES_TAG } else { "npu-binaries-v1" })
)

$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$ArchiveName = "privatelm-npu-binaries.zip"
$ExpectedSha256 = "343beb806815ba8d613467682b485631216ed3c3b0ecaa01fc55370d09af7688"
$DownloadUrl = "https://github.com/$Repo/releases/download/$Tag/$ArchiveName"

$TempDir = $null
$ZipFile = $null

try {
    if ($ArchivePath -ne "") {
        if (-not (Test-Path -LiteralPath $ArchivePath -PathType Leaf)) {
            throw "Archive not found: $ArchivePath"
        }
        $ZipFile = (Resolve-Path -LiteralPath $ArchivePath).Path
        Write-Host "Using local archive: $ZipFile"
    }
    else {
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
        $TempDir = Join-Path ([System.IO.Path]::GetTempPath()) ("localnpuai-" + [System.Guid]::NewGuid().ToString("N"))
        New-Item -ItemType Directory -Path $TempDir | Out-Null
        $ZipFile = Join-Path $TempDir $ArchiveName
        Write-Host "Downloading $ArchiveName from $Repo ($Tag)..."
        Write-Host "  URL: $DownloadUrl"
        $PrevProgressPreference = $ProgressPreference
        $ProgressPreference = "SilentlyContinue"
        try {
            Invoke-WebRequest -Uri $DownloadUrl -OutFile $ZipFile -UseBasicParsing
        }
        finally {
            $ProgressPreference = $PrevProgressPreference
        }
    }

    Write-Host "Verifying SHA-256 checksum..."
    $ActualSha256 = (Get-FileHash -LiteralPath $ZipFile -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($ActualSha256 -ne $ExpectedSha256) {
        throw "SHA-256 mismatch!`n  Expected: $ExpectedSha256`n  Actual:   $ActualSha256"
    }
    Write-Host "Checksum OK: $ActualSha256"

    Write-Host "Extracting into $RepoRoot..."
    Expand-Archive -LiteralPath $ZipFile -DestinationPath $RepoRoot -Force

    $RequiredPaths = @(
        "android/app/libs/foxlet-release.aar",
        "android/app/src/main/assets/npu_llm_qnn.zip",
        "android/app/src/main/assets/ditlibs",
        "android/app/src/main/assets/npu",
        "android/app/src/main/jniLibs/arm64-v8a/libqnn_executorch_backend.so",
        "android/app/src/main/jniLibs/arm64-v8a/libqnn_llama_runner.so",
        "android/app/src/main/jniLibs/arm64-v8a/libstable_diffusion_core.so"
    )

    foreach ($Rel in $RequiredPaths) {
        $Full = Join-Path $RepoRoot $Rel
        if (-not (Test-Path -LiteralPath $Full)) {
            throw "Expected extracted path missing: $Rel"
        }
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $QnnZipPath = Join-Path $RepoRoot "android/app/src/main/assets/npu_llm_qnn.zip"
    $QnnArchive = [System.IO.Compression.ZipFile]::OpenRead($QnnZipPath)
    try {
        $EntryCount = $QnnArchive.Entries.Count
    }
    finally {
        $QnnArchive.Dispose()
    }

    Write-Host "Done. Verified all required NPU artifacts (npu_llm_qnn.zip: $EntryCount entries)."
}
finally {
    if ($null -ne $TempDir -and (Test-Path -LiteralPath $TempDir)) {
        Remove-Item -LiteralPath $TempDir -Recurse -Force
    }
}
