param(
    [ValidateSet('open','scan','connect','gopro','gopro-pull','gopro-scan','gopro-ble','start','stop','retry','status','minimal','production','gps','preview','clocks','poll','no-poll','wifi','ble','note','end','save')]
    [string]$Command = 'status',
    [string]$Argument = '',
    [string]$Serial = '',
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$RequestId = [guid]::NewGuid().ToString('N')
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $Adb)) { throw "ADB not found: $Adb" }
$adbArguments = @()
if ($Serial) { $adbArguments += @('-s', $Serial) }
# Base64 keeps notes and arbitrary punctuation out of Android shell parsing.
$encodedArgument = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($Argument))
$adbArguments += @('shell', 'am', 'start', '-W', '--activity-single-top', '--activity-clear-top',
    '-n', 'com.citius/.CameraTestEntry', '--es', 'command', $Command,
    '--es', 'request_id', $RequestId)
if ($encodedArgument) { $adbArguments += @('--es', 'argument_b64', $encodedArgument) }
& $Adb @adbArguments
if ($LASTEXITCODE -ne 0) { throw "ADB command failed ($LASTEXITCODE)" }
Write-Output "Request $RequestId sent. Capture results: adb logcat -v threadtime -s CitiusCamTest:I CitiusCam:D '*:S'"
