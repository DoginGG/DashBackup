param(
    [Parameter(Mandatory=$true)][string]$Repository,
    [string]$KeyPath = "$env:USERPROFILE\.android\debug.keystore",
    [string]$Alias = 'androiddebugkey'
)
$ErrorActionPreference = 'Stop'
if ($Repository -notmatch '^[A-Za-z0-9-]+/[A-Za-z0-9_.-]+$') { throw 'Podaj OWNER/REPO.' }
if (!(Test-Path -LiteralPath $KeyPath)) { throw "Nie znaleziono klucza: $KeyPath. Nie generuj nowego!" }
if (!(Get-Command gh -ErrorAction SilentlyContinue)) { throw 'Zainstaluj GitHub CLI (winget install --id GitHub.cli -e), otworz nowy terminal i wykonaj gh auth login.' }
if (!(Get-Command keytool -ErrorAction SilentlyContinue)) { throw 'keytool nie jest w PATH. Ustaw JAVA_HOME/PATH na JDK 21.' }
gh auth status
if ($LASTEXITCODE -ne 0) { throw 'Najpierw wykonaj gh auth login.' }
$visibility = gh repo view $Repository --json visibility --jq .visibility
if ($LASTEXITCODE -ne 0 -or $visibility -ne 'PUBLIC') { throw 'W tej konfiguracji wymagane jest istniejace publiczne repozytorium Releases. Nie zmieniam jego widocznosci.' }
# Only this user's existing Android debug key; do not generate or upload in source.
$expected = 'dd4f776dbe8925f5711dfd66f3b29293db0e886b290a9b235141d546b179a63d'
$certFile = Join-Path ([System.IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString() + '.der')
try {
    & keytool -exportcert -alias $Alias -keystore $KeyPath -storepass android -file $certFile
    if ($LASTEXITCODE -ne 0) { throw 'Nie mozna odczytac standardowego klucza debug. Nie nadpisuj go.' }
    $actual = (Get-FileHash -LiteralPath $certFile -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actual -ne $expected) { throw "Inny podpis niz w zalaczonym APK 0.9.2 ($actual). Przerwano; nie odinstalowuj aplikacji." }
} finally { Remove-Item -LiteralPath $certFile -Force -ErrorAction SilentlyContinue }
Write-Host 'Certyfikat jest zgodny z dostarczonym APK 0.9.2.'
Write-Host "Sekrety beda zapisane w $Repository, nie w repozytorium kodu."
if ((Read-Host 'Wpisz TAK, aby przekazac klucz do GitHub Actions Secrets') -ne 'TAK') { return }
[Convert]::ToBase64String([IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $KeyPath).Path)) | gh secret set DASHBACKUP_KEYSTORE_BASE64 --repo $Repository
if ($LASTEXITCODE -ne 0) { throw 'Nie zapisano sekretu.' }
'android' | gh secret set DASHBACKUP_STORE_PASSWORD --repo $Repository
if ($LASTEXITCODE -ne 0) { throw 'Nie zapisano hasla.' }
$Alias | gh secret set DASHBACKUP_KEY_ALIAS --repo $Repository
if ($LASTEXITCODE -ne 0) { throw 'Nie zapisano aliasu.' }
'android' | gh secret set DASHBACKUP_KEY_PASSWORD --repo $Repository
if ($LASTEXITCODE -ne 0) { throw 'Nie zapisano hasla klucza.' }
gh variable set DASHBACKUP_CERT_SHA256 --body $expected --repo $Repository
if ($LASTEXITCODE -ne 0) { throw 'Nie zapisano odcisku.' }
Write-Host 'Gotowe. Nie udostepniaj pliku keystore ani jego kopii. Chron konto GitHub i ogranicz uprawnienia do workflow.'
