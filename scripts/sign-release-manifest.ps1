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
    $notes = [IO.File]::ReadAllText((Resolve-Path -LiteralPath $NotesPath).Path)
    $stream = [IO.File]::Open($exe,[IO.FileMode]::Open,[IO.FileAccess]::ReadWrite,[IO.FileShare]::None)
    try {
        $size = $stream.Length
        $magic = [Text.Encoding]::ASCII.GetBytes('ZIOPSUPDATEv1END')
        if ($size -le 0 -or $magic.Length -ne 16) { throw 'Unexpected release executable.' }
        if ($size -gt 16) {
            $tail = [byte[]]::new(16)
            [void]$stream.Seek(-16,[IO.SeekOrigin]::End)
            if ($stream.Read($tail,0,$tail.Length) -eq 16 -and [Text.Encoding]::ASCII.GetString($tail) -eq 'ZIOPSUPDATEv1END') {
                throw 'Executable already contains a signed release trailer. Rebuild before signing.'
            }
        }
        [void]$stream.Seek(0,[IO.SeekOrigin]::Begin)
        $sha = [Security.Cryptography.SHA256]::Create()
        try { $hash = [Convert]::ToHexString($sha.ComputeHash($stream)).ToLowerInvariant() }
        finally { $sha.Dispose() }
        $manifestChannel = if ($Channel -eq 'dev') { 'beta' } else { 'stable' }
        $document = [ordered]@{tag=$tag;channel=$manifestChannel;version=$Version;asset='ZI-Ops.exe';sha256=$hash;size=$size;notes=$notes}
        $data = [Text.UTF8Encoding]::new($false).GetBytes(($document | ConvertTo-Json -Compress))
        if ($data.Length -gt 262144) { throw 'Release data too large.' }
        $key = [System.Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPrivateKey($cert)
        try { $sig = $key.SignData($data,[Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1) }
        finally { $key.Dispose() }
        if ($sig.Length -ne 384 -or -not $pub.VerifyData($data,$sig,[Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1)) {
            throw 'Manifest signature check failed.'
        }
        if (-not [BitConverter]::IsLittleEndian) { throw 'Expected a little-endian host.' }
        $len = [BitConverter]::GetBytes([uint32]$data.Length)
        [void]$stream.Seek(0,[IO.SeekOrigin]::End)
        try {
            foreach ($part in @($data,$sig,$len,$magic)) { $stream.Write($part,0,$part.Length) }
            $stream.Flush($true)
            if ($stream.Length -ne ($size + $data.Length + 384 + 4 + 16)) { throw 'Embedded manifest corrupted.' }
        } catch {
            $stream.SetLength($size)
            throw
        }
    } finally { $stream.Dispose() }
    Write-Output "Manifest verified and embedded: $tag. Publish only ZI-Ops.exe."
} finally { $pub.Dispose() }
