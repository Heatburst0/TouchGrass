# Build without interrupting enforcement, then replace and restart the agent.
$ErrorActionPreference = 'Stop'
$taskName = 'TouchGrassAgent'
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).
    IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    try {
        Start-Process powershell -Verb RunAs -ArgumentList "-NoProfile -ExecutionPolicy Bypass -NoExit -File `"$PSCommandPath`""
    } catch {
        Write-Host 'Admin permission is needed to restart the agent. Nothing was changed.' -ForegroundColor Yellow
        Read-Host 'Press Enter to close'
    }
    return
}
function Restart-PreviousAgent {
    Start-ScheduledTask -TaskName $taskName
    for ($i = 0; $i -lt 10; $i++) {
        Start-Sleep -Seconds 1
        if ((Get-ScheduledTask -TaskName $taskName).State -eq 'Running') { return }
    }
    throw 'The previous agent task is not Running. Start TouchGrassAgent in Task Scheduler.'
}
function Test-AgentAlive {
    $task = Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
    return [bool]($task -and $task.State -eq 'Running' -and
        (Get-Process touchgrass-agent -ErrorAction SilentlyContinue))
}
function Test-ResumeAware([string]$exe) {
    # Agents that resume sessions reference session.json; older ones end the session.
    if (-not (Test-Path -LiteralPath $exe)) { return $true }
    $text = [Text.Encoding]::ASCII.GetString([IO.File]::ReadAllBytes($exe))
    return $text.Contains('session.json')
}
try {
    $desktop = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
    $sessionPath = Join-Path $env:APPDATA 'touchgrass\session.json'
    $log = Join-Path $env:APPDATA 'touchgrass\agent.log'
    $installedExe = Join-Path $desktop 'target\release\touchgrass-agent.exe'
    $backupExe = "$installedExe.bak"
    $expectedResume = $false
    if (Test-Path -LiteralPath $sessionPath) {
        try {
            $session = Get-Content -LiteralPath $sessionPath -Raw | ConvertFrom-Json
            $end = [DateTimeOffset]::Parse($session.planned_end)
            if ($end -gt [DateTimeOffset]::UtcNow -and -not $session.terminal -and -not $session.recorded) {
                $expectedResume = $true
                $label = if ($session.config.label) { $session.config.label } else { 'Focus' }
                Write-Host "A focus session is running ($label · ends $($end.ToLocalTime().ToString('HH:mm'))). It keeps running while the new agent builds." -ForegroundColor Yellow
            }
        } catch {
            Write-Host 'Session state could not be read; the agent will validate it on restart.' -ForegroundColor Yellow
        }
    } elseif ((Get-Process touchgrass-agent -ErrorAction SilentlyContinue) -and -not (Test-ResumeAware $installedExe)) {
        Write-Host 'If a focus session is running, this update will end it (this happens only once). Finish the session first, or continue anyway?' -ForegroundColor Yellow
        if ((Read-Host 'Continue? [y/N]') -notmatch '^(?i)y(es)?$') { return }
    }
    $staging = Join-Path $desktop 'target\staging'
    Write-Host 'Building the new agent (first build can take a few minutes; your focus session keeps running)…'
    Push-Location $desktop
    try {
        & "$env:USERPROFILE\.cargo\bin\cargo.exe" build --release --target-dir $staging
        if ($LASTEXITCODE -ne 0) { throw "cargo build failed (exit $LASTEXITCODE). The running agent was left untouched." }
    } finally { Pop-Location }
    $stagedExe = Join-Path $staging 'release\touchgrass-agent.exe'
    if (-not (Test-Path -LiteralPath $stagedExe)) { throw 'Staged executable missing. The running agent was left untouched.' }
    New-Item -ItemType Directory -Force -Path (Split-Path $installedExe) | Out-Null
    # A session may have started or ended during the build.
    $expectedResume = $false
    if (Test-Path -LiteralPath $sessionPath) {
        $session = Get-Content -LiteralPath $sessionPath -Raw | ConvertFrom-Json
        $expectedResume = -not $session.terminal -and -not $session.recorded -and
            [DateTimeOffset]::Parse($session.planned_end) -gt [DateTimeOffset]::UtcNow
    }
    $logOffset = if (Test-Path -LiteralPath $log) { (Get-Item -LiteralPath $log).Length } else { 0 }
    $stopped = $true
    Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue | ForEach-Object { Stop-ScheduledTask -TaskName $taskName }
    $processes = Get-Process touchgrass-agent -ErrorAction SilentlyContinue
    $processes | Stop-Process -Force
    $processes | Wait-Process -Timeout 10 -ErrorAction SilentlyContinue
    if (Test-Path -LiteralPath $installedExe) {
        Copy-Item -LiteralPath $installedExe -Destination $backupExe -Force
    }
    $replaced = $false
    for ($attempt = 0; $attempt -lt 3; $attempt++) {
        try {
            Copy-Item -LiteralPath $stagedExe -Destination "$installedExe.new" -Force
            Move-Item -LiteralPath "$installedExe.new" -Destination $installedExe -Force
            $replaced = $true
            break
        } catch {
            if ($attempt -lt 2) { Start-Sleep -Seconds 1 }
        }
    }
    if (-not $replaced) {
        Restart-PreviousAgent
        $stopped = $false
        Write-Host "Couldn't replace the agent file. The previous version was restarted and your session continues." -ForegroundColor Red
        return
    }
    Start-ScheduledTask -TaskName $taskName
    $stopped = $false
    $alive = $false
    for ($i = 0; $i -lt 10 -and -not $alive; $i++) {
        Start-Sleep -Seconds 1
        $alive = Test-AgentAlive
    }
    if ($alive) {
        # Catch an agent that starts and then exits right away.
        Start-Sleep -Seconds 2
        $alive = Test-AgentAlive
    }
    if (-not $alive) {
        $stopped = $true
        Stop-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
        $processes = Get-Process touchgrass-agent -ErrorAction SilentlyContinue
        $processes | Stop-Process -Force -ErrorAction SilentlyContinue
        $processes | Wait-Process -Timeout 10 -ErrorAction SilentlyContinue
        if (-not (Test-Path -LiteralPath $backupExe)) { throw "The new agent didn't start and no previous version was found to restore." }
        Copy-Item -LiteralPath $backupExe -Destination $installedExe -Force
        Restart-PreviousAgent
        $stopped = $false
        Write-Host "The new agent didn't start; the previous version was restored." -ForegroundColor Red
        Read-Host 'Press Enter to close'
        return
    }
    $resumeMatch = $null
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Seconds 1
        if ($expectedResume -and (Test-Path -LiteralPath $log)) {
            $stream = [IO.File]::Open($log, 'Open', 'Read', 'ReadWrite')
            try {
                if ($stream.Length -lt $logOffset) { $logOffset = 0 }
                [void]$stream.Seek($logOffset, 'Begin')
                $reader = New-Object IO.StreamReader($stream)
                $newLog = $reader.ReadToEnd()
                $resumeMatch = [regex]::Match($newLog, 'Resumed focus session .*? (\d+):(\d{2}) left')
            } finally { $stream.Dispose() }
        }
        if ((Get-ScheduledTask -TaskName $taskName).State -eq 'Running' -and
            (-not $expectedResume -or ($resumeMatch -and $resumeMatch.Success))) { break }
    }
    if ($expectedResume) {
        if ($resumeMatch -and $resumeMatch.Success) {
            $minutes = [Math]::Ceiling([double]$resumeMatch.Groups[1].Value + [double]$resumeMatch.Groups[2].Value / 60)
            Write-Host "Focus session resumed ($minutes min left)" -ForegroundColor Green
        } else {
            Write-Host 'Focus session did NOT resume — check the tray' -ForegroundColor Red
        }
    }
    if ((Get-ScheduledTask -TaskName $taskName).State -ne 'Running') { throw 'Agent task is not Running. Check the tray and agent.log.' }
    Write-Host 'Updated.' -ForegroundColor Green
} catch {
    if ($stopped) {
        try { Restart-PreviousAgent } catch { Write-Host $_ -ForegroundColor Red }
    }
    Write-Host "Update failed: $_" -ForegroundColor Red
    Read-Host 'Press Enter to close'
}
