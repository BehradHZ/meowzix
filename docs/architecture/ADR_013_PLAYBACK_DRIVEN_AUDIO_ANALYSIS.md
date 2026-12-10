# ADR 013 — Playback-driven full-track acoustics

**Status:** Implemented for Phase 5, with device acceptance tracked separately from functional checks.

## Lifecycle and isolation

Media3 publishes one conflated track opportunity once playback is actually ready. Seeking, buffering, track changes, pause and service teardown withdraw or replace it. A 1.5-second stability window prevents startup work and churn. One application-scoped coordinator serializes source checks, hashing, decoding and DSP on an Android background-priority thread. The decoder requests non-realtime codec priority. Every 2,048 input frames the extractor checks cancellation, voluntarily sleeps after roughly 6 ms of worker CPU time, and checks battery saver, thermal state, low memory and disk headroom at bounded processing intervals. A cancellation closes codec, extractor and file leases before a new analysis starts.

Current track is considered first. A Room query selects one pending readable track ordered by library-added timestamp and canonical ID. On exhaustion the coordinator awaits database invalidation or a scheduled retry deadline during playback. Repeated decoder/IO failures get exponential cooldown and stop after five attempts until source evidence or extractor version changes. Archived WorkManager requests finish with no new analysis. Telegram tracks use the same verified-ready source records populated by retained playback or existing downloads. Partial downloads are ineligible while incomplete. Phase 5 leaves analysis-only network fetching disabled.

A source revision includes open-file identity, size and timestamps. Cache hits inspect the revision without reading the whole file. On a miss, SHA-256 is streamed once for exact-content reuse. Managed paths use their existing eviction lease. The source and revision are verified before atomic Room persistence. The two existing settings serialize their writes against acoustic commits. Turning either setting off cancels the opportunity. No independent foreground service or wake lock is used.

## Acoustic contract

Schema 6, extractor revision `6-streaming-1`. Covers decoded PCM from start through end-of-stream. Decoder stalls, failed EOS, invalid samples, large PCM gaps and implausibly short decode coverage do not become complete rows. Successful rows record actual duration, scope, validity and completion. No original file or player gain is changed.

- General analysis uses 22,050 Hz mono (channel average), a 64-tap Blackman-windowed low-pass resampler with 256 fractional phases, periodic Hann FFT size 2,048 and hop 512. The FFT uses complete left-aligned frames without padding. Sample metrics use all resampled PCM.
- Global levels include mean square, RMS in full-scale units and dBFS, mono sample peak, crest factor, −50 dBFS frame silence ratio and frame RMS P95–P10 (0.1 dB histogram with a −120 dBFS floor). RMS-derived dimensions are kept together for research. The frozen ranker vector is independent.
- Power-weighted spectrum yields centroid, second-moment bandwidth and 85% rolloff in Hz. Flatness uses geometric/mean power. Positive spectral flux uses log-compressed amplitude changes, averaged over bins, with no synthetic first observation. ZCR is frame sign changes divided by 2,047. Spectral shape excludes effectively zero-power frames. Scalars include means, population deviations and valid counts.
- Onsets are rising/declining peaks of local-mean-subtracted flux with an adaptive deviation threshold and four-hop separation. Normalized cross-products across bounded lags yield at most five tempo candidates in 45–210 BPM. A candidate needs at least five seconds of history, three inferred onsets and correlation of at least 0.12. Correlation is a periodicity score. Weak evidence returns an empty list.
- Mono/stereo loudness uses original channel samples, K weighting, overlapping 400 ms windows, −70 LUFS absolute and −10 LU relative gates. LRA uses 3 s short-term windows at 10 Hz, 1.5 s trailing zero extension, a −20 LU relative gate and P95–P10. 0.01 LU histograms bound memory and approximate gate membership near a bin edge. Unsupported channel layouts, low level or insufficient valid data yield null. Meter conformance requires independent verification against broader test material.
- 13 MFCC values use log power from 40 triangular mel bands and an orthonormal DCT. 12 chroma values pool normalized power in nearest equal-tempered pitch classes from 55–5,000 Hz. Seven contrast values use octave-like 90th-to-10th power percentile differences in dB. All reuse the same FFT. Each can be measured independently and is missing by default pending playback acceptance.
- Twelve relative segments use frame centers and actual decoded length. At most 2,048 temporal bins are maintained. When full the bins merge in pairs. A bin that straddles a relative segment boundary apportions its support and sums by overlap. The result can mix adjacent frames at boundaries, with a boundary bin at most about 0.1% of the observed frame count after coarsening. Beginning/ending use exact frame centers within 15 seconds at either end or half the track when shorter. Regions store mean square, centroid, flux, silence ratio and frame support. Empty or unsupported measurements are null.

Standards definitions are from [ITU-R BS.1770-5](https://www.itu.int/rec/R-REC-BS.1770-5-202311-I) and [EBU Tech 3342](https://tech.ebu.ch/publications/tech3342).

## Cache, consumers and export

Room 23→24 preserves old vectors and adds source revision, source verification time, retry deadline and matching indices. Phase 5 stores typed numeric schema 6 payloads in the existing vector table. Old feature keys and normalization remain frozen for live ranking, historical training and playback gain. A typed domain reader provides the full-track record independently of recommendation arm.

Consent-scoped ZIP/dataset v3 adds `acoustic_features.jsonl`. It includes a bounded, post-consent export-time snapshot keyed by existing enrollment-scoped track pseudonyms. Missing features use explicit nulls. The file is covered by the manifest checksums and row counts. The validator rejects unexpected acoustic keys, incompatible dimensions, invalid numbers and mismatched catalog identifiers. Raw source identity, hashes, paths, audio and unanalyzed records are excluded. Historical decision-time and training inputs retain their original causal cutoff.

## Physical Android verification

Use a USB-connected physical device. The opt-in device-test build installs as `dev.behradhz.meowzix.phase5test` with a separate instrumented test package and sandbox. The ordinary debug variant, release app and existing CI configuration keep their original package IDs. The device script validates both APK manifests before installation. It copies only named synthetic test fixtures to the isolated app and collects the acoustic test's filtered diagnostic logs.

Build and inspect APKs, run JVM checks and prepare fixtures before connecting the phone.

```powershell
.\gradlew.bat -PMEOWZIX_PHASE5_DEVICE_TEST=true '-PMEOWZIX_TELEGRAM_API_ID=' '-PMEOWZIX_TELEGRAM_API_HASH=' :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
.\scripts\phase5_physical_android.ps1 -Stage PrepareFixtures
```

After the owner confirms the USB connection, use the device stages. Stop and disconnect if the functional stage fails before investigating or rebuilding.

```powershell
adb devices -l
.\scripts\phase5_physical_android.ps1 -Stage Functional
.\scripts\phase5_physical_android.ps1 -Stage Performance
```

The functional stage verifies isolated Room migration, scheduler ordering, cancellation, research export, and decoding using generated WAV, MP3/AAC and FLAC fixtures. Scheduler fixtures control the admission input to assert deferral and cancellation deterministically. They record the live resource policy separately. Production and the playback benchmark use the platform gate. Use `-Stage Functional -SchedulerOnly` to repeat scheduler assertions without recopying or decoding the long fixture. The 21-minute FLAC exercises the full native decoder and DSP over a long stream. The performance stage measures six counterbalanced Media3 WAV pairs, one-feature-at-a-time optional vector costs, process CPU, sampled PSS, thermal state, buffering callbacks and decoder release after seek where observed. Startup, seek and transition timings use Media3 readiness and are not measurements of audible output. USB charging can affect power and thermal observations. Disconnect after diagnostic collection. Playback acceptance remains open until results have been measured on the physical phone.

### Physical verification snapshot, 2026-12-05

On model A142, Android API 36, six functional tests passed in the first USB run, including WAV, MP3/AAC and FLAC decoding, migration 23→24 and consent-scoped research export. The two scheduler cases timed out in that run. Both passed on the revised isolated build, including current-first ordering, persisted cache reuse, resource deferral, cancellation and prevention of a commit after Smart Recommendations is disabled. Those cases use controlled admission fixtures. The live production gate separately returned THERMAL with Android thermal status 2 while USB-powered, so playback benchmarking was deferred.

The 21-minute FLAC produced 1,260,000 ms of decoded coverage in 28.416 s with a 2,992-byte feature payload. This standalone run excluded playback and scheduler pacing. Across the four compressed fixtures, Android integrated loudness agreed with the one-decimal FFmpeg reference within 0.05 LU. The long fixture's LRA was 2.17 LU on Android and 2.2 LU in FFmpeg. For the three 12-second fixtures, LRA was 0.62 LU on Android, 0.0 LU in FFmpeg without added tail padding, and 0.8 LU in FFmpeg with 1.5 s of tail padding. These comparisons do not constitute full meter conformance testing. Playback latency, incremental peak memory, sustained thermal behavior and battery cost remain open.
