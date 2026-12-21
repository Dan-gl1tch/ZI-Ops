$ErrorActionPreference = 'Stop'
try {
    $file = $env:ZI_UP_FILE
    if ((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash -ne $env:ZI_UP_SHA) { exit 1 }
    $info = [Diagnostics.FileVersionInfo]::GetVersionInfo($file)
    $version = '{0}.{1}.{2}.{3}' -f $info.FileMajorPart,$info.FileMinorPart,$info.FileBuildPart,$info.FilePrivatePart
    if ($version -ne $env:ZI_UP_VERSION -or $info.ProductName -ne 'ZI-Ops' -or $info.LegalCopyright -ne 'danilmine_D47') { exit 1 }
    exit 0
} catch { exit 1 }
