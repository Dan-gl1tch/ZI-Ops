param(
    [ValidateSet('Key','Manifest')][string]$Action,
    [ValidateSet('stable','dev')][string]$Channel = 'stable',
    [string]$Version = '',
    [string]$OutputDirectory = '',
    [string]$NotesPath = ''
)
$ErrorActionPreference = 'Stop'
if (-not $IsWindows -or $PSVersionTable.PSVersion.Major -lt 7) { throw 'Windows PowerShell 7 is required.' }
$subject = 'CN=ZI-Ops Release Manifest - Dan Studio'
$matches = @(Get-ChildItem Cert:\CurrentUser\My | Where-Object { $_.Subject -eq $subject -and $_.HasPrivateKey })
if ($matches.Count -eq 0 -and $Action -eq 'Key') {
    Import-Module PKI
    $matches = @(New-SelfSignedCertificate -Subject $subject -Type Custom -KeyAlgorithm RSA -KeyLength 3072 -KeyExportPolicy NonExportable -KeyUsage DigitalSignature -HashAlgorithm SHA256 -CertStoreLocation 'Cert:\CurrentUser\My' -NotAfter (Get-Date).AddYears(15))
}
if ($matches.Count -ne 1) { throw 'Expected exactly one local non-exportable ZI-Ops release key.' }
$cert = $matches[0]
$pub = [System.Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPublicKey($cert)
try {
    if ($pub.KeySize -ne 3072) { throw 'Unexpected release key length.' }
    $spki = [Convert]::ToBase64String($pub.ExportSubjectPublicKeyInfo())
    $pubPath = Join-Path $PSScriptRoot '..\src\main\resources\app-update-public-key.txt'
    if ($Action -eq 'Key') {
        if ((Test-Path -LiteralPath $pubPath) -and [IO.File]::ReadAllText($pubPath).Trim() -ne $spki) { throw 'The packaged public key is already pinned to another signer.' }
        [IO.File]::WriteAllText($pubPath,$spki+[Environment]::NewLine,[Text.UTF8Encoding]::new($false))
        Write-Output 'Local release signing key ready. Only its public part is packaged.'
        return
    }
    if ([IO.File]::ReadAllText($pubPath).Trim() -ne $spki) { throw 'Release key mismatch.' }
    if ($Version -notmatch '^\d+\.\d+\.\d+\.\d+$') { throw 'Invalid release version.' }
    $out = (Resolve-Path -LiteralPath $OutputDirectory).Path
    $exe = Join-Path $out 'ZI-Ops.exe'
    $info = [Diagnostics.FileVersionInfo]::GetVersionInfo($exe)
    if ($info.FileVersion -ne $Version -or $info.ProductName -ne 'ZI-Ops' -or $info.LegalCopyright -ne 'danilmine_D47') { throw 'Release EXE metadata is wrong.' }
    $tag = 'ver-' + $Version.Replace('.','_')
    if ($Channel -eq 'dev') { $tag = 'dev-' + $tag }
    $hash = (Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash.ToLowerInvariant()
    $notes = [IO.File]::ReadAllText((Resolve-Path -LiteralPath $NotesPath).Path)
    $document = [ordered]@{tag=$tag;channel=$Channel;version=$Version;asset='ZI-Ops.exe';sha256=$hash;size=(Get-Item -LiteralPath $exe).Length;notes=$notes}
    $bytes = [Text.UTF8Encoding]::new($false).GetBytes(($document | ConvertTo-Json -Compress))
    $key = [System.Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPrivateKey($cert)
    try { $signature = $key.SignData($bytes,[Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1) }
    finally { $key.Dispose() }
    if (-not $pub.VerifyData($bytes,$signature,[Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1)) { throw 'Manifest signature check failed.' }
    $tampered = [byte[]]$bytes.Clone()
    $tampered[0] = $tampered[0] -bxor 1
    if ($pub.VerifyData($tampered,$signature,[Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1)) { throw 'Manifest tamper test failed.' }
    [IO.File]::WriteAllBytes((Join-Path $out 'zi-ops-update.json'),$bytes)
    [IO.File]::WriteAllBytes((Join-Path $out 'zi-ops-update.sig'),$signature)
    Write-Output "Manifest verified: $tag, signed public assets only."
} finally { $pub.Dispose() }
