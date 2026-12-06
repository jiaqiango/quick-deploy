<#
.SYNOPSIS
    Quick-Deploy client script for clean source packaging, upload, build, and SFTP/SSH remote deployment.

.EXAMPLE
    # 1. List all registered projects
    .\quick-deploy.ps1 -Action projects

    # 2. One-click pipeline (pack source -> upload -> build -> SFTP upload -> SSH restart)
    .\quick-deploy.ps1 -Action pipeline -ProjectId "policy-admin" -SourceDir "d:\IdeaProjects\policy-center-parent" -Version "v1.0.2"

    # 3. Rollback / deploy a specific buildId
    .\quick-deploy.ps1 -Action deploy -ProjectId "policy-admin" -BuildId "b20261026_174740_972" -ServerId "node-1"

    # 4. Check remote status and tail logs
    .\quick-deploy.ps1 -Action status -ProjectId "policy-admin"
    .\quick-deploy.ps1 -Action logs -ProjectId "policy-admin" -ServerId "node-1" -Lines 200
#>

param(
    [Parameter(Mandatory = $false)]
    [ValidateSet("pack", "register", "projects", "project", "upload", "build", "builds", "build-log", "deploy", "pipeline", "status", "logs", "restart", "stop")]
    [string]$Action = "projects",

    [Parameter(Mandatory = $false)]
    [string]$BaseUrl = "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy",

    [Parameter(Mandatory = $false)]
    [string]$ApiToken = $env:QUICK_DEPLOY_API_TOKEN,

    [Parameter(Mandatory = $false)]
    [string]$ApiClientJar = $env:QUICK_DEPLOY_API_CLIENT,

    [Parameter(Mandatory = $false)]
    [string]$ProjectId = "",

    [Parameter(Mandatory = $false)]
    [string]$SourceDir = ".",

    [Parameter(Mandatory = $false)]
    [string]$ZipFile = "",

    [Parameter(Mandatory = $false)]
    [string]$Version = "",

    [Parameter(Mandatory = $false)]
    [string]$BuildId = "",

    [Parameter(Mandatory = $false)]
    [string]$ServerId = "",

    [Parameter(Mandatory = $false)]
    [bool]$Async = $false,

    [Parameter(Mandatory = $false)]
    [bool]$AutoDeploy = $false,

    [Parameter(Mandatory = $false)]
    [string]$CustomBuildArgs = "",

    [Parameter(Mandatory = $false)]
    [string]$CustomJvmOpts = "",

    [Parameter(Mandatory = $false)]
    [string]$CustomAppArgs = "",

    [Parameter(Mandatory = $false)]
    [string]$ConfigFile = "",

    [Parameter(Mandatory = $false)]
    [int]$Lines = 200
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$BaseUrl = $BaseUrl.TrimEnd('/')

function Require-ProjectId {
    if ([string]::IsNullOrWhiteSpace($ProjectId)) {
        throw "Parameter -ProjectId is required."
    }
}

function New-CleanSourceZip {
    param(
        [string]$InputSourceDir,
        [string]$ProjectName,
        [string]$TargetZipPath = ""
    )

    $resolvedDir = (Resolve-Path -Path $InputSourceDir).Path
    if (-not (Test-Path -Path $resolvedDir -PathType Container)) {
        throw "Source directory does not exist: $resolvedDir"
    }

    $hasPom = Test-Path -Path (Join-Path $resolvedDir "pom.xml")
    $hasGradle = (Test-Path -Path (Join-Path $resolvedDir "build.gradle")) `
        -or (Test-Path -Path (Join-Path $resolvedDir "build.gradle.kts")) `
        -or (Test-Path -Path (Join-Path $resolvedDir "settings.gradle")) `
        -or (Test-Path -Path (Join-Path $resolvedDir "settings.gradle.kts"))
    $hasIndexHtml = Test-Path -Path (Join-Path $resolvedDir "index.html")

    if (-not ($hasPom -or $hasGradle -or $hasIndexHtml)) {
        Write-Warning "No pom.xml, build.gradle, or index.html found in root directory [$resolvedDir]. Please verify -SourceDir."
    }

    $timestamp = Get-Date -Format "yyyyMMdd_HHmmss"
    $namePrefix = if ([string]::IsNullOrWhiteSpace($ProjectName)) { "source" } else { $ProjectName }
    $tempZipPath = if ([string]::IsNullOrWhiteSpace($TargetZipPath)) {
        Join-Path ([System.IO.Path]::GetTempPath()) "${namePrefix}-src-${timestamp}.zip"
    }
    else {
        $TargetZipPath
    }

    if (Test-Path $tempZipPath) {
        Remove-Item $tempZipPath -Force
    }

    Write-Host "[1/2] Packaging clean source archive: $resolvedDir -> $tempZipPath" -ForegroundColor Cyan

    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem

    $excludeDirs = @(
        ".git", ".svn", ".hg", ".idea", ".vscode", ".settings", ".agents", ".agent",
        "target", "build", "out", "dist", "node_modules", ".gradle", ".mvn",
        "logs", "workspaces", "releases"
    )

    $zipArchive = [System.IO.Compression.ZipFile]::Open($tempZipPath, [System.IO.Compression.ZipArchiveMode]::Create)
    $fileCount = 0

    try {
        $allFiles = Get-ChildItem -Path $resolvedDir -Recurse -File -Force
        foreach ($file in $allFiles) {
            $relPath = $file.FullName.Substring($resolvedDir.Length).TrimStart('\', '/')
            $relSegments = $relPath -split '[\\/]'

            $skip = $false
            if ($relSegments.Length -gt 1) {
                foreach ($seg in $relSegments[0..($relSegments.Length - 2)]) {
                    if ($excludeDirs -contains $seg) {
                        $skip = $true
                        break
                    }
                }
            }
            if ($skip) { continue }

            $ext = $file.Extension.ToLowerInvariant()
            if ($ext -in @(".zip", ".tar", ".gz", ".log", ".pid", ".DS_Store", ".iml", ".class")) {
                continue
            }
            if ($file.Name -in @("mvnw", "mvnw.cmd", "gradlew", "gradlew.bat")) {
                continue
            }

            $entryName = $relPath.Replace('\', '/')
            [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                $zipArchive,
                $file.FullName,
                $entryName,
                [System.IO.Compression.CompressionLevel]::Optimal
            )
            $fileCount++
        }
    }
    finally {
        $zipArchive.Dispose()
    }

    $sizeMB = [Math]::Round((Get-Item $tempZipPath).Length / 1MB, 2)
    Write-Host "[2/2] Source archive created: $fileCount files, ${sizeMB} MB" -ForegroundColor Green
    return $tempZipPath
}

function Parse-ApiResponse {
    param(
        [string]$RawText,
        [string]$ContextUrl
    )
    if ([string]::IsNullOrWhiteSpace($RawText)) {
        throw "Empty response received from $ContextUrl"
    }
    $trimmed = $RawText.Trim()
    if ($trimmed.StartsWith("<")) {
        if ($trimmed -match "<title>(.*?)</title>") {
            $title = $Matches[1]
        }
        else {
            $title = "HTML Error Page"
        }
        throw "Gateway/Server returned non-JSON HTML response from [$ContextUrl] ($title). Please check whether the Quick-Deploy backend service is running (e.g., 502 Bad Gateway / 504 Gateway Timeout)."
    }
    try {
        return ($trimmed | ConvertFrom-Json)
    }
    catch {
        throw "Failed to parse JSON from [$ContextUrl]: $trimmed"
    }
}

function Invoke-EncryptedApi {
    param(
        [string]$Method,
        [string]$Url,
        [string]$JsonBody = $null,
        [string]$UploadFile = $null
    )

    $jar = $ApiClientJar
    if ([string]::IsNullOrWhiteSpace($jar)) {
        $jar = Join-Path (Split-Path $PSScriptRoot -Parent) "quick-deploy-api-client.jar"
    }
    if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) {
        throw "Set -ApiClientJar or QUICK_DEPLOY_API_CLIENT to the distribution's quick-deploy-api-client.jar."
    }
    if (-not $Url.StartsWith("$BaseUrl/")) {
        throw "The API target must belong to the configured console URL."
    }

    $command = @{
        baseUrl = $BaseUrl
        method = $Method
        target = $Url.Substring($BaseUrl.Length)
        apiToken = $ApiToken
        timeoutSeconds = 900
    }
    if ($null -ne $JsonBody -and $JsonBody.Length -gt 0) { $command.jsonBody = $JsonBody }
    if (-not [string]::IsNullOrWhiteSpace($UploadFile)) {
        $command.uploadFile = (Resolve-Path -LiteralPath $UploadFile).Path
    }
    $payload = [System.Text.Encoding]::UTF8.GetBytes(($command | ConvertTo-Json -Depth 10 -Compress))

    $start = New-Object System.Diagnostics.ProcessStartInfo
    $start.FileName = "java"
    $absoluteJar = (Resolve-Path -LiteralPath $jar).Path
    if ($null -ne $start.PSObject.Properties["ArgumentList"]) {
        $start.ArgumentList.Add("-jar")
        $start.ArgumentList.Add($absoluteJar)
    } else {
        $start.Arguments = '-jar "' + $absoluteJar + '"'
    }
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardInput = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $proc = [System.Diagnostics.Process]::Start($start)
    try {
        $stdout = $proc.StandardOutput.ReadToEndAsync()
        $stderr = $proc.StandardError.ReadToEndAsync()
        $proc.StandardInput.BaseStream.Write($payload, 0, $payload.Length)
        $proc.StandardInput.Close()
        $proc.WaitForExit()
        if ($proc.ExitCode -ne 0) {
            throw "Encrypted console request failed: $($stderr.Result.Trim())"
        }
        $reply = Parse-ApiResponse -RawText $stdout.Result -ContextUrl $Url
        return (Parse-ApiResponse -RawText $reply.body -ContextUrl $Url)
    }
    finally {
        $proc.Dispose()
    }
}

function Invoke-MultipartUpload {
    param([string]$Url, [string]$FilePath)
    Write-Host "Uploading encrypted source archive to: $Url ..." -ForegroundColor Cyan
    return (Invoke-EncryptedApi -Method "POST" -Url $Url -UploadFile $FilePath)
}

function Invoke-DeployWithFallback {
    param(
        [string]$ProjId,
        [hashtable]$DeployBody
    )
    $expectedBuildId = $DeployBody["buildId"]
    try {
        return (Invoke-JsonApi -Method "POST" -Url "$BaseUrl/api/projects/$ProjId/deploy" -BodyObj $DeployBody)
    }
    catch {
        $errMsg = $_.Exception.Message
        if ($errMsg -match "non-JSON HTML response|HTTP 502|HTTP 504") {
            Write-Warning "Gateway timed out while waiting for SFTP/SSH deploy response. Polling /status to verify deployment on target server..."
            for ($k = 0; $k -lt 20; $k++) {
                Start-Sleep -Seconds 3
                try {
                    $stRes = Invoke-JsonApi -Method "GET" -Url "$BaseUrl/api/projects/$ProjId/status"
                    if ($stRes.code -eq 200 -and $stRes.data) {
                        $nodeMatch = $stRes.data.nodes | Where-Object {
                            ([string]::IsNullOrWhiteSpace($expectedBuildId) -or $_.deployedBuildId -eq $expectedBuildId) -and $_.status -eq "RUNNING"
                        }
                        if ($nodeMatch) {
                            Write-Host "Verified via /status: build [$($nodeMatch[0].deployedBuildId)] is RUNNING on remote server (PID=$($nodeMatch[0].pid))." -ForegroundColor Green
                            return $stRes
                        }
                    }
                }
                catch {
                    # ignore transient gateway error while polling
                }
            }
        }
        throw
    }
}

function Invoke-JsonApi {
    param(
        [string]$Method,
        [string]$Url,
        [object]$BodyObj = $null
    )

    $jsonBody = $null
    if ($null -ne $BodyObj) {
        $jsonBody = if ($BodyObj -is [string]) { $BodyObj } else { $BodyObj | ConvertTo-Json -Depth 10 -Compress }
    }
    return (Invoke-EncryptedApi -Method $Method -Url $Url -JsonBody $jsonBody)
}

switch ($Action) {
    "pack" {
        $outZip = New-CleanSourceZip -InputSourceDir $SourceDir -ProjectName $ProjectId -TargetZipPath $ZipFile
        Write-Output $outZip
    }

    "projects" {
        $res = Invoke-JsonApi -Method "GET" -Url "$BaseUrl/api/projects"
        $res | ConvertTo-Json -Depth 10
    }

    "project" {
        Require-ProjectId
        $res = Invoke-JsonApi -Method "GET" -Url "$BaseUrl/api/projects/$ProjectId"
        $res | ConvertTo-Json -Depth 10
    }

    "register" {
        if ([string]::IsNullOrWhiteSpace($ConfigFile) -or -not (Test-Path $ConfigFile)) {
            throw "Parameter -ConfigFile must point to a valid JSON file when using -Action register."
        }
        $rawJson = Get-Content -Path $ConfigFile -Raw -Encoding UTF8
        $res = Invoke-JsonApi -Method "POST" -Url "$BaseUrl/api/projects" -BodyObj $rawJson
        $res | ConvertTo-Json -Depth 10
    }

    "upload" {
        Require-ProjectId
        $cleanupZip = $false
        $targetZip = $ZipFile
        if ([string]::IsNullOrWhiteSpace($targetZip)) {
            $targetZip = New-CleanSourceZip -InputSourceDir $SourceDir -ProjectName $ProjectId
            $cleanupZip = $true
        }
        try {
            $url = "$BaseUrl/api/projects/$ProjectId/upload"
            if (-not [string]::IsNullOrWhiteSpace($Version)) {
                $url += "?version=$([uri]::EscapeDataString($Version))"
            }
            $res = Invoke-MultipartUpload -Url $url -FilePath $targetZip
            $res | ConvertTo-Json -Depth 10
        }
        finally {
            if ($cleanupZip -and (Test-Path $targetZip)) {
                Remove-Item $targetZip -Force -ErrorAction SilentlyContinue
            }
        }
    }

    "build" {
        Require-ProjectId
        $body = @{
            async           = $Async
            autoDeploy      = $AutoDeploy
            customBuildArgs = $CustomBuildArgs
        }
        Write-Host "Triggering build for project [$ProjectId] (async=$Async, autoDeploy=$AutoDeploy)..." -ForegroundColor Cyan
        $res = Invoke-JsonApi -Method "POST" -Url "$BaseUrl/api/projects/$ProjectId/build" -BodyObj $body
        $res | ConvertTo-Json -Depth 10
    }

    "builds" {
        Require-ProjectId
        $res = Invoke-JsonApi -Method "GET" -Url "$BaseUrl/api/projects/$ProjectId/builds"
        $res | ConvertTo-Json -Depth 10
    }

    "build-log" {
        Require-ProjectId
        if ([string]::IsNullOrWhiteSpace($BuildId)) {
            throw "Parameter -BuildId is required for -Action build-log."
        }
        $res = Invoke-JsonApi -Method "GET" -Url "$BaseUrl/api/projects/$ProjectId/builds/$BuildId/log?lines=$Lines"
        if ($res.data) {
            $res.data -join "`n"
        }
        else {
            $res | ConvertTo-Json -Depth 10
        }
    }

    "deploy" {
        Require-ProjectId
        $body = @{
            buildId = $BuildId
        }
        if (-not [string]::IsNullOrWhiteSpace($ServerId)) {
            $body["serverId"] = $ServerId
        }
        if (-not [string]::IsNullOrWhiteSpace($CustomJvmOpts)) {
            $body["customJvmOpts"] = $CustomJvmOpts
        }
        if (-not [string]::IsNullOrWhiteSpace($CustomAppArgs)) {
            $body["customAppArgs"] = $CustomAppArgs
        }
        Write-Host "Deploying via SFTP + SSH (ProjectId=$ProjectId, BuildId=$BuildId, ServerId=$ServerId)..." -ForegroundColor Cyan
        $res = Invoke-DeployWithFallback -ProjId $ProjectId -DeployBody $body
        $res | ConvertTo-Json -Depth 10
    }

    "pipeline" {
        Require-ProjectId
        $cleanupZip = $false
        $targetZip = $ZipFile
        if ([string]::IsNullOrWhiteSpace($targetZip)) {
            $targetZip = New-CleanSourceZip -InputSourceDir $SourceDir -ProjectName $ProjectId
            $cleanupZip = $true
        }
        try {
            # Step 1: Upload source zip
            $uploadUrl = "$BaseUrl/api/projects/$ProjectId/upload"
            if (-not [string]::IsNullOrWhiteSpace($Version)) {
                $uploadUrl += "?version=$([uri]::EscapeDataString($Version))"
            }
            Write-Host "[Pipeline 1/3] Uploading source archive..." -ForegroundColor Cyan
            $uploadRes = Invoke-MultipartUpload -Url $uploadUrl -FilePath $targetZip
            if ($uploadRes.code -ne 200) {
                throw "Source upload failed: $($uploadRes | ConvertTo-Json -Depth 10 -Compress)"
            }

            # Step 2: Trigger async build and poll until completion (avoids 60s Nginx gateway timeout)
            Write-Host "[Pipeline 2/3] Triggering async Maven/Gradle build..." -ForegroundColor Cyan
            $buildReq = @{
                async      = $true
                autoDeploy = $false
            }
            if (-not [string]::IsNullOrWhiteSpace($CustomBuildArgs)) {
                $buildReq["customBuildArgs"] = $CustomBuildArgs
            }
            $buildTriggerRes = Invoke-JsonApi -Method "POST" -Url "$BaseUrl/api/projects/$ProjectId/build" -BodyObj $buildReq
            if ($buildTriggerRes.code -ne 200 -or -not $buildTriggerRes.data.buildId) {
                throw "Failed to trigger build: $($buildTriggerRes | ConvertTo-Json -Depth 10 -Compress)"
            }
            $activeBuildId = $buildTriggerRes.data.buildId
            Write-Host "Build started: buildId=$activeBuildId. Polling build status..." -ForegroundColor Cyan

            $buildRecord = $null
            for ($i = 0; $i -lt 200; $i++) {
                Start-Sleep -Seconds 3
                $detailRes = Invoke-JsonApi -Method "GET" -Url "$BaseUrl/api/projects/$ProjectId/builds/$activeBuildId"
                $statusStr = $detailRes.data.status
                Write-Host "  -> [$activeBuildId] status: $statusStr" -ForegroundColor Gray
                if ($statusStr -eq "SUCCESS") {
                    $buildRecord = $detailRes.data
                    break
                }
                if ($statusStr -eq "FAILED") {
                    throw "Build [$activeBuildId] FAILED: $($detailRes.data.errorMessage)"
                }
            }
            if ($null -eq $buildRecord) {
                throw "Build [$activeBuildId] polling timed out."
            }
            Write-Host "Build [$activeBuildId] succeeded in $($buildRecord.durationMillis) ms (artifact: $($buildRecord.artifactFileName))." -ForegroundColor Green

            # Step 3: Deploy via SFTP & SSH
            Write-Host "[Pipeline 3/3] Deploying artifact [$activeBuildId] via SFTP and restarting via SSH..." -ForegroundColor Cyan
            $deployReq = @{
                buildId = $activeBuildId
            }
            if (-not [string]::IsNullOrWhiteSpace($ServerId)) {
                $deployReq["serverId"] = $ServerId
            }
            if (-not [string]::IsNullOrWhiteSpace($CustomJvmOpts)) {
                $deployReq["customJvmOpts"] = $CustomJvmOpts
            }
            if (-not [string]::IsNullOrWhiteSpace($CustomAppArgs)) {
                $deployReq["customAppArgs"] = $CustomAppArgs
            }
            $deployRes = Invoke-DeployWithFallback -ProjId $ProjectId -DeployBody $deployReq
            $finalResult = @{
                code          = $deployRes.code
                message       = $deployRes.message
                uploadResult  = $uploadRes.data
                buildRecord   = $buildRecord
                runtimeStatus = $deployRes.data
            }
            $finalResult | ConvertTo-Json -Depth 10
        }
        finally {
            if ($cleanupZip -and (Test-Path $targetZip)) {
                Remove-Item $targetZip -Force -ErrorAction SilentlyContinue
            }
        }
    }

    "status" {
        Require-ProjectId
        $res = Invoke-JsonApi -Method "GET" -Url "$BaseUrl/api/projects/$ProjectId/status"
        $res | ConvertTo-Json -Depth 10
    }

    "logs" {
        Require-ProjectId
        $url = "$BaseUrl/api/projects/$ProjectId/logs?lines=$Lines"
        if (-not [string]::IsNullOrWhiteSpace($ServerId)) {
            $url += "&serverId=$([uri]::EscapeDataString($ServerId))"
        }
        $res = Invoke-JsonApi -Method "GET" -Url $url
        if ($res.data) {
            $res.data -join "`n"
        }
        else {
            $res | ConvertTo-Json -Depth 10
        }
    }

    "restart" {
        Require-ProjectId
        $url = "$BaseUrl/api/projects/$ProjectId/restart"
        if (-not [string]::IsNullOrWhiteSpace($ServerId)) {
            $url += "?serverId=$([uri]::EscapeDataString($ServerId))"
        }
        $res = Invoke-JsonApi -Method "POST" -Url $url
        $res | ConvertTo-Json -Depth 10
    }

    "stop" {
        Require-ProjectId
        $url = "$BaseUrl/api/projects/$ProjectId/stop"
        if (-not [string]::IsNullOrWhiteSpace($ServerId)) {
            $url += "?serverId=$([uri]::EscapeDataString($ServerId))"
        }
        $res = Invoke-JsonApi -Method "POST" -Url $url
        $res | ConvertTo-Json -Depth 10
    }
}
