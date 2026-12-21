function Get-ZIOpsHash([string]$Path) {
    $stream = [IO.File]::OpenRead($Path)
    $sha = [Security.Cryptography.SHA256]::Create()
    try { return [BitConverter]::ToString($sha.ComputeHash($stream)).Replace('-','') }
    finally { $sha.Dispose(); $stream.Dispose() }
}
$ErrorActionPreference = 'Stop'
$didReplace = $false
$confirmed = $false
$marked = $false
$child = $null
try {
    $target = [IO.Path]::GetFullPath($env:ZI_UP_TARGET)
    $file = [IO.Path]::GetFullPath($env:ZI_UP_FILE)
    $stage = [IO.Path]::GetDirectoryName($file)
    $parent = [IO.Path]::GetDirectoryName($target)
    if (-not [IO.Path]::GetFileName($target).EndsWith('.exe',[StringComparison]::OrdinalIgnoreCase) -or
        [IO.Path]::GetFileName($file) -ne 'replacement.exe' -or
        ([IO.Path]::GetFileName($stage) -cne '.ZI-Ops-Update' -and [IO.Path]::GetFileName($stage) -cnotmatch '^\.ziops-update-[0-9]+$') -or
        [IO.Path]::GetDirectoryName($stage) -ne $parent) { throw 'Invalid installer paths' }
    foreach ($path in @($target,$file,$stage)) {
        if ((Get-Item -LiteralPath $path).Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Reparse paths are not supported' }
    }
    $old = Get-Process -Id ([int]$env:ZI_UP_PID)
    if ($old.Path -ne $target) { throw 'Portable wrapper does not match target' }
    $oldInfo = [Diagnostics.FileVersionInfo]::GetVersionInfo($target)
    $oldVersion = '{0}.{1}.{2}.{3}' -f $oldInfo.FileMajorPart,$oldInfo.FileMinorPart,$oldInfo.FileBuildPart,$oldInfo.FilePrivatePart
    if ($oldInfo.ProductName -ne 'ZI-Ops' -or $oldVersion -ne $env:ZI_UP_OLD_VERSION -or
        [version]$env:ZI_UP_VERSION -le [version]$oldVersion) { throw 'Wrong replacement target or downgrade' }
    $marker = [IO.Path]::GetFullPath($env:ZI_UP_MARKER)
    if ([IO.Path]::GetFileName($marker) -ne 'app-update-pending.json') { throw 'Invalid update marker' }
    if (-not $old.WaitForExit(60000)) { throw 'Previous application did not exit' }
    if ((Get-ZIOpsHash $file) -ne $env:ZI_UP_SHA) { throw 'Replacement changed' }
    $newInfo = [Diagnostics.FileVersionInfo]::GetVersionInfo($file)
    $newVersion = '{0}.{1}.{2}.{3}' -f $newInfo.FileMajorPart,$newInfo.FileMinorPart,$newInfo.FileBuildPart,$newInfo.FilePrivatePart
    if ($newInfo.ProductName -ne 'ZI-Ops' -or $newInfo.LegalCopyright -ne 'danilmine_D47' -or $newVersion -ne $env:ZI_UP_VERSION) {
        throw 'Replacement executable metadata does not match the verified release'
    }
    $ready = Join-Path $stage 'ready'
    $backup = Join-Path $stage 'previous.exe'
    $markerTemp = "$marker.$([Guid]::NewGuid().ToString('N')).tmp"
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($marker)) | Out-Null
    [IO.File]::Copy((Join-Path $stage 'what-new.json'), $markerTemp, $false)
    try {
        if ([IO.File]::Exists($marker)) {
            [IO.File]::Replace($markerTemp, $marker, [NullString]::Value)
        } else { [IO.File]::Move($markerTemp,$marker) }
        $marked = $true
    } finally { if ([IO.File]::Exists($markerTemp)) { [IO.File]::Delete($markerTemp) } }
    [IO.File]::Replace($file, $target, $backup, $false)
    $didReplace = $true
    $env:ZIOPS_UPDATE_ACK = $ready
    $env:ZIOPS_UPDATE_VERSION = $env:ZI_UP_VERSION
    $child = Start-Process -FilePath $target -WorkingDirectory $parent -PassThru
    $deadline = [DateTime]::UtcNow.AddSeconds(90)
    while (-not [IO.File]::Exists($ready) -and -not $child.HasExited -and [DateTime]::UtcNow -lt $deadline) {
        Start-Sleep -Milliseconds 500
    }
    if (-not [IO.File]::Exists($ready)) { throw 'New ZI-Ops did not confirm startup' }
    $confirmed = $true
    [IO.File]::Delete($backup)
    [IO.File]::Delete($ready)
    Write-Output 'New version started.'
} catch {
    Write-Output $_.Exception.Message
    if ($marked -and -not $confirmed) { try { [IO.File]::Delete($marker) } catch { Write-Output $_.Exception.Message } }
    if ($didReplace -and -not $confirmed) {
        try {
            if ($null -ne $child -and -not $child.HasExited) { throw "New program is still running. Close it before restoring $backup." }
            [IO.File]::Replace($backup, $target, (Join-Path $stage 'failed.exe'), $false)
            Remove-Item Env:ZIOPS_UPDATE_ACK, Env:ZIOPS_UPDATE_VERSION -ErrorAction SilentlyContinue
            Start-Process -FilePath $target -WorkingDirectory $parent
            Write-Output 'Previous version restored and started.'
        } catch { Write-Output $_.Exception.Message }
    } elseif (-not $didReplace -and $null -ne $old -and $old.HasExited) {
        try { Start-Process -FilePath $target -WorkingDirectory $parent } catch { Write-Output $_.Exception.Message }
    }
    exit 1
}
