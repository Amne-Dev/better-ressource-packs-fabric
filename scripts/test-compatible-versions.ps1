param(
    [ValidateSet("runClient", "build")]
    [string]$Task = "runClient",
    [string[]]$Versions,
    [switch]$All,
    [switch]$List
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$supportedVersions = @("1.21")
for ($i = 1; $i -le 11; $i++) {
    $supportedVersions += "1.21.$i"
}

if ($All) {
    $selectedVersions = $supportedVersions
} elseif ($Versions -and $Versions.Count -gt 0) {
    $selectedVersions = $Versions
} else {
    $selectedVersions = @("1.21.11")
}

$invalid = $selectedVersions | Where-Object { $_ -notin $supportedVersions }
if ($invalid) {
    throw "Unsupported version(s): $($invalid -join ', '). Supported: $($supportedVersions -join ', ')"
}

$metadataUrl = "https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml"
$metadataXml = Invoke-RestMethod -Uri $metadataUrl
$fabricApiVersions = @($metadataXml.metadata.versioning.versions.version)
if (-not $fabricApiVersions -or $fabricApiVersions.Count -eq 0) {
    throw "Could not read Fabric API versions from $metadataUrl"
}

function Resolve-FabricApiVersion {
    param([string]$MinecraftVersion)

    $suffix = "+" + $MinecraftVersion
    $matches = $fabricApiVersions | Where-Object { $_.EndsWith($suffix) }
    if (-not $matches -or $matches.Count -eq 0) {
        return $null
    }
    return $matches[-1]
}

$versionPlan = @()
foreach ($version in $selectedVersions) {
    $api = Resolve-FabricApiVersion -MinecraftVersion $version
    $versionPlan += [pscustomobject]@{
        MinecraftVersion = $version
        FabricApiVersion = $api
    }
}

if ($List) {
    $versionPlan | Format-Table -AutoSize
    exit 0
}

$repoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
$gradlew = Join-Path $repoRoot "gradlew.bat"
if (-not (Test-Path $gradlew)) {
    throw "Could not find gradlew.bat at $gradlew"
}

$results = @()
Push-Location $repoRoot
try {
    foreach ($entry in $versionPlan) {
        if (-not $entry.FabricApiVersion) {
            Write-Host "[SKIP] $($entry.MinecraftVersion): no matching fabric-api version found on Maven."
            $results += [pscustomobject]@{
                MinecraftVersion = $entry.MinecraftVersion
                FabricApiVersion = "-"
                Status = "SKIPPED"
            }
            continue
        }

        $args = @()
        if ($Task -eq "build") {
            $args += "clean"
        }
        $args += $Task
        $args += "-Pminecraft_version=$($entry.MinecraftVersion)"
        $args += "-Pfabric_api_version=$($entry.FabricApiVersion)"

        Write-Host "`n=== Testing Minecraft $($entry.MinecraftVersion) (fabric-api $($entry.FabricApiVersion)) with task '$Task' ==="
        & $gradlew @args
        $exitCode = $LASTEXITCODE
        if ($exitCode -ne 0) {
            $results += [pscustomobject]@{
                MinecraftVersion = $entry.MinecraftVersion
                FabricApiVersion = $entry.FabricApiVersion
                Status = "FAILED"
            }
            if (-not $All -and $selectedVersions.Count -eq 1) {
                throw "Gradle failed for $($entry.MinecraftVersion)."
            }
            continue
        }

        $results += [pscustomobject]@{
            MinecraftVersion = $entry.MinecraftVersion
            FabricApiVersion = $entry.FabricApiVersion
            Status = "OK"
        }
    }
}
finally {
    Pop-Location
}

Write-Host "`n=== Compatibility Test Summary ==="
$results | Format-Table -AutoSize

if ($results | Where-Object { $_.Status -eq "FAILED" }) {
    exit 1
}
