# ADR 014 — Local recommendation research platform

## Decision

Meowzix is a local-first testbed for a bachelor's research project comparing ranked-list music recommendation with generative sequential recommendation. Finish and measure the ranker before implementing a genuine generator. Existing playback, pure shuffle, library/source resolution and privacy controls are unchanged.

- Phases 1–4 are the shared data foundation: insertion-ordered behavior events, playback-instance reward, contextual snapshots and source-agnostic canonical item representation.
- Phases 5–7 strengthen the **ranked-list control**: acoustic features, heuristic ranker and online personalization. Embeddings (phase 8) and generative sequential modeling (phase 9) are subsequent work. Evaluation (phase 10) compares both approaches under equivalent eligibility, feedback, exploration and resource constraints.
- `ResearchRecommendationRouter` delegates the existing `RecommendationEngine` interface to the control and optionally to a single registered `GenerativeResearchProvider`. A generator must genuinely implement recommendation, enforce the same hard eligibility/consent/source rules and report its algorithm/artifact version. No generator is registered now.
- An enrolled installation receives a locally generated random UUID; its random low bit determines a 50/50-probability assignment. The assignment persists for the enrollment, not across uninstall/re-enrollment. Until both implementations are available, everyone uses the ranker. Failed/unavailable treatment falls back to ranker and is marked as pilot, never mislabeled generative. Do not interpret pilot outputs as randomized treatment data.
- Only the QA override (Auto / force ranker / force generative when available) is under existing Spermer mode. Participation, withdrawal, scope, and export must remain visibly accessible in Data settings. Overrides are marked on decisions and are not valid randomized-trial observations.
- Before actual A/B recruitment: obtain institutional/supervisor approval and define eligibility, consent wording, retention, protocol/model version freeze, stopping rule and participant-level analysis. Ensure treatment/control are comparably ready. Record actual decision-to-queue-occurrence-to-playback links before claiming causal exposure metrics. No change to arm should occur silently after the trial starts.

## Privacy and export

Separate local research enrollment requires explicit consent plus Smart recommendations and listening history. The underlying personal history remains local; enrollment permits export only of events after its durable sequence and wall-clock cutoff, excluding instances that began before enrollment. Disabling either preference pauses research decision recording. The existing personal-history recorder retains its Smart/history gates. Withdrawal revokes export, removes the enrollment key and local decision log; clearing history/resetting personalization ends enrollment, as does restoring a backup. Ordinary playback does not require participation. No new permission, account, network endpoint, bot token, direct developer access, or automatic upload.

Study state and decision records live in Android no-backup storage and are not part of portable backups. Each enrollment has a separate HMAC-SHA256 key, never exported. Track/session/playback IDs and title/artist/album tokens are pseudonymized using separate namespaces. No raw names, source IDs, chat/account IDs, filenames, URI/path, audio, artwork, precise location or device identifier. Pseudonyms link within one enrollment only, not across devices. Listening patterns can still identify people: this is **pseudonymized**, not anonymous.

Settings > Data > Music recommendation study > Export research dataset requires confirmation and Android's CreateDocument picker. The participant decides where to save and whether to share it (e.g. manually attach the JSON in a private Telegram message to the researcher). There is no automatic send or access to Saved Messages, channel membership, or any participant files. Researcher's copies require a separate retention/deletion process.

### Export schema v1

| Field | Meaning |
|---|---|
| protocol, schema_version, app_version, participant, assigned_arm | Stable enrollment and format provenance |
| feature_schema, feature_names, reward_schema | Shared numerical feature/reward contracts |
| events | Relative sequence/time, pseudonymous playback/track/session, event type, local hour/day/bucket, duration/position/completion, initiator/mode, coarse route and offline context |
| catalog | Current visible-track snapshot with pseudonymous metadata tokens, duration, age in library; missing values remain null/empty |
| rewards | Observed reward of finalized playback instances under the current reward builder |
| decisions | Actual engine/version, pilot/fallback and QA flags, surface, ordered returned track pseudonyms, matching scores, returned/eligible counts |
| events_truncated, catalog_truncated, decision_log_limit_reached | Explicit limits; do not treat capped datasets as complete |
| decisions_are_not_playback_exposures | A returned recommendation is not evidence that the user saw/heard it |
| catalog_is_export_time_snapshot | Current metadata is not a causal historical feature snapshot |

Current bounded export: first 20,000 post-consent events, 10,000 visible catalog rows, first 100 returned tracks/scores per decision, and 4 MiB of best-effort local decision logs. These bounds protect mobile memory/storage. A complete long-running trial needs paginated/streamed exports and reliable occurrence-level attribution; do not infer exposures or historical candidate sets by joining timestamps alone. A research export is separate from application backup. Raw learned feature vectors trained on pre-consent history are deliberately not included; derive research features offline from the consent-scoped history. Genre, release year, global popularity, user tags and track number are excluded.

## Announcements

Settings > Information > Announcements reads up to ten plain-text posts from one configured **public** official Telegram channel using the app's existing authorized TDLib connection. It refreshes on opening that page and manually; respects Offline mode, does not auto-join, post, download media, interpret commands, or alter research settings. The channel username must resolve to the pinned TDLib Chat ID and be a channel. There is no secondary server and no embedded bot secret. No configured channel means a disabled informational row.

Configure the official channel only after it exists:

```properties
MEOWZIX_ANNOUNCEMENT_CHANNEL=actual_public_username
MEOWZIX_ANNOUNCEMENT_CHAT_ID=actual_negative_tdlib_chat_id
```

Use Gradle properties or corresponding CI environment values; both are public identifiers. Changing the official channel requires a new trusted app build. Users must already have connected Telegram. No push notifications or unauthenticated reader are claimed.

## Verification

Unit tests cover assignment, fallback, override and HMAC namespace isolation. Room instrumentation covers enrollment cutoff, exclusion of pre-consent playback, no raw IDs, paused collection, and withdrawal. The public channel integration requires a configured test channel and an authenticated device; do not claim live delivery until that flow is exercised.
