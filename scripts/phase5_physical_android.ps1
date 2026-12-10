[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidateSet('PrepareFixtures', 'Functional', 'Performance')]
    [string]$Stage,
    [string]$Ffmpeg = 'ffmpeg',
    [string]$Ffprobe = 'ffprobe',
    [string]$Aapt,
    [switch]$SchedulerOnly
)

$ErrorActionPreference = 'Stop'
if ($SchedulerOnly -and $Stage -ne 'Functional') { throw '-SchedulerOnly requires -Stage Functional' }
Set-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
$isolated = 'dev.behradhz.meowzix.phase5test'
$runner = "$isolated.test/androidx.test.runner.AndroidJUnitRunner"
$appApk = Join-Path $PWD 'app/build/outputs/apk/debug/app-debug.apk'
$testApk = Join-Path $PWD 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
$phaseOutput = Join-Path $PWD 'app/build/phase5-device'
$fixtureDir = Join-Path $phaseOutput 'audio'
$testClass = 'dev.behradhz.meowzix.data.recommendation.FullTrackAudioIntegrationTest'

function Invoke-Checked {
    param([string]$Program, [string[]]$Arguments)
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Program exited with code $LASTEXITCODE" }
}

if ($Stage -eq 'PrepareFixtures') {
    New-Item -ItemType Directory -Force -Path $fixtureDir | Out-Null
    $short = 'aevalsrc=0.25*sin(2*PI*440*t)|0.1*sin(2*PI*880*t):s=44100:d=12'
    $long = 'aevalsrc=0.2*sin(2*PI*500*t)*(0.65+0.3*sin(2*PI*0.25*t)):s=16000:d=1260'
    $fixtures = @(
        @{ Name='stereo-mp3.mp3'; Signal=$short; Codec='libmp3lame' }
        @{ Name='stereo-aac.m4a'; Signal=$short; Codec='aac' }
        @{ Name='stereo-flac.flac'; Signal=$short; Codec='flac' }
        @{ Name='long-flac.flac'; Signal=$long; Codec='flac' }
    )
    foreach ($fixture in $fixtures) {
        $path = Join-Path $fixtureDir $fixture.Name
        Invoke-Checked $Ffmpeg @('-nostdin','-hide_banner','-v','error','-y','-f','lavfi','-i',$fixture.Signal,'-map_metadata','-1','-c:a',$fixture.Codec,$path)
        Invoke-Checked $Ffprobe @('-v','error','-select_streams','a:0','-show_entries','stream=codec_name,channels,sample_rate,duration','-of','compact',$path)
    }
    Get-ChildItem -LiteralPath $fixtureDir -File | Get-FileHash -Algorithm SHA256 | Format-Table -AutoSize
    return
}

# Refuse to install normal user-facing APKs, including when a regular build replaced these outputs.
$appMeta = Get-Content -Raw -LiteralPath (Join-Path (Split-Path $appApk) 'output-metadata.json') | ConvertFrom-Json
$testMeta = Get-Content -Raw -LiteralPath (Join-Path (Split-Path $testApk) 'output-metadata.json') | ConvertFrom-Json
if ($appMeta.applicationId -cne $isolated -or $testMeta.applicationId -cne "$isolated.test") {
    throw 'Build both APKs with -PMEOWZIX_PHASE5_DEVICE_TEST=true. This script installs the isolated package only.'
}
foreach ($apk in @($appApk, $testApk)) {
    if (!(Test-Path -LiteralPath $apk -PathType Leaf)) { throw "Missing isolated APK: $apk" }
}
if (!$Aapt) {
    $sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME } else {
        Join-Path $env:LOCALAPPDATA 'Android/Sdk'
    }
    $Aapt = (Get-ChildItem -LiteralPath (Join-Path $sdk 'build-tools') -Filter 'aapt.exe' -File -Recurse |
        Sort-Object FullName -Descending | Select-Object -First 1).FullName
    if (!$Aapt) { throw 'Android build-tools aapt.exe is required to verify the APK manifests.' }
}
$appManifest = (Invoke-Checked $Aapt @('dump','badging',$appApk)) -join "`n"
$testManifest = (Invoke-Checked $Aapt @('dump','xmltree',$testApk,'AndroidManifest.xml')) -join "`n"
$expectedPackage = [regex]::Escape($isolated)
if ($appManifest -notmatch "^package: name='$expectedPackage'" -or
    $testManifest -notmatch "package=`"$expectedPackage\.test`"" -or
    $testManifest -notmatch "android:targetPackage[^=]*=`"$expectedPackage`"") {
    throw 'The packaged Android manifests do not identify the isolated app and its test runner.'
}
$adb = (Get-Command adb -CommandType Application).Source

# ADB -d selects USB. Refuse an unavailable, ambiguous, or virtual target.
$serial = (Invoke-Checked $adb @('-d','get-serialno')).Trim()
if (!$serial -or $serial -match '^emulator-|:') { throw 'A single authorized physical phone connected by USB is required.' }
$qemu = (Invoke-Checked $adb @('-d','shell','getprop','ro.kernel.qemu') | Out-String).Trim()
if ($qemu -eq '1') { throw 'Virtual devices are excluded.' }
if ($Stage -eq 'Performance') {
    $thermal = (Invoke-Checked $adb @('-d','shell','dumpsys','thermalservice') | Out-String)
    if ($thermal -match '(?m)^\s*Thermal Status:\s*(\d+)\s*$' -and [int]$Matches[1] -ge 2) {
        throw "Android thermal status $($Matches[1]) defers analysis. Disconnect the phone and retry under ordinary thermal conditions."
    }
}

New-Item -ItemType Directory -Force -Path $phaseOutput | Out-Null
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$instrumentation = Join-Path $phaseOutput "$stamp-$Stage-instrumentation.txt"
$log = Join-Path $phaseOutput "$stamp-$Stage-acoustics.log"
$deviceTime = (Invoke-Checked $adb @('-d','shell','date','+%m-%d_%H:%M:%S.000') | Out-String).Trim().Replace('_',' ')

if ($Stage -eq 'Functional') {
    foreach ($apk in @($appApk, $testApk)) {
        Invoke-Checked $adb @('-d','install','-r','-t',$apk)
    }
    $schedulerClasses = @(
        "$testClass#currentThenOldestCacheIsReusedAndPauseCancelsWork"
        "$testClass#changingSmartPermissionDuringDecodeReleasesWorkerWithoutCommit"
    )
    if ($SchedulerOnly) {
        $classes = $schedulerClasses -join ','
        $stageArgs = @()
    } else {
        Invoke-Checked $adb @('-d','shell','run-as',$isolated,'mkdir','-p','files/phase5-corpus')
        $transfer = [guid]::NewGuid().ToString('N')
        $files = Get-ChildItem -LiteralPath $fixtureDir -File
        $expected = @('long-flac.flac','stereo-aac.m4a','stereo-flac.flac','stereo-mp3.mp3')
        if (Compare-Object @($files.Name | Sort-Object) $expected) { throw 'Use the four prepared synthetic fixtures.' }
        foreach ($fixture in $files) {
            $temporary = "/data/local/tmp/meowzix-phase5-$transfer-$($fixture.Name)"
            Invoke-Checked $adb @('-d','push',$fixture.FullName,$temporary)
            try {
                Invoke-Checked $adb @('-d','shell',"run-as $isolated sh -c 'cat > files/phase5-corpus/$($fixture.Name)' < $temporary")
            } finally {
                Invoke-Checked $adb @('-d','shell','rm',$temporary)
            }
        }
        $classes = ($schedulerClasses + @(
            "$testClass#optionalLocalAuditCorpus"
            'dev.behradhz.meowzix.data.recommendation.AndroidPcmAudioFeatureExtractorTest'
            'dev.behradhz.meowzix.data.recommendation.ResearchStudyTest'
            'dev.behradhz.meowzix.data.recommendation.ResearchDatasetPackageTest'
            'dev.behradhz.meowzix.data.db.MigrationTest#migrateTwentyThreeToTwentyFourPreservesLegacyAudioAndInitializesRevisionState'
        )) -join ','
        $stageArgs = @('-e','phase5Corpus','true')
    }
} else {
    $classes = "$testClass#wavProducesFullCoverageAndReportsVectorCostsSeparately,$testClass#optionalPlaybackComparison"
    $stageArgs = @('-e','phase5Playback','true')
}

try {
    $instrumentArgs = @('-d','shell','am','instrument','-w','-e','class',$classes) + $stageArgs + @($runner)
    $transcript = Invoke-Checked $adb $instrumentArgs | Tee-Object -FilePath $instrumentation
    $transcript
    if (!($transcript -match '^OK \([1-9][0-9]* tests?\)$')) { throw "Instrumentation failed. See $instrumentation" }
} finally {
    # Restrict collection to this suite's diagnostic tag.
    & $adb -d logcat -d -T $deviceTime -s 'MeowzixPhase5:I' 'MeowzixAcoustics:I' '*:S' | Set-Content -LiteralPath $log -Encoding utf8
}
