# ADR 014 — Local recommendation research platform

## Decision

Meowzix is a local-first testbed for a bachelor's research project comparing ranked-list music recommendation with generative sequential recommendation. Finish and measure the ranker before implementing a genuine generator. Existing playback, pure shuffle, library/source resolution and privacy controls are unchanged.

- Phases 1–4 are the shared data foundation: insertion-ordered behavior events, playback-instance reward, contextual snapshots and source-agnostic canonical item representation.
- Phases 5–7 strengthen the **ranked-list control**: acoustic features, heuristic ranker and online personalization. Embeddings (phase 8) and generative sequential modeling (phase 9) are subsequent work. Evaluation (phase 10) compares both approaches under equivalent eligibility, feedback, exploration and resource constraints.
- `ResearchRecommendationRouter` delegates the existing `RecommendationEngine` interface to the control and optionally to a single registered `GenerativeResearchProvider`. A generator must genuinely implement recommendation, enforce the same hard eligibility/consent/source rules and report its algorithm/artifact version. No generator is registered now.
- An enrolled installation receives a locally generated random UUID; its random low bit determines a 50/50-probability assignment. The assignment persists for the enrollment, not across uninstall/re-enrollment. Until both implementations are available, everyone uses the ranker. Failed/unavailable treatment falls back to ranker and is marked as pilot, never mislabeled generative. Do not interpret pilot outputs as randomized treatment data.
- Group display and the explicit official-bot submission action are under Spermer mode. Assignment is persistent per installation; there is no user-selectable arm switch. Participation, withdrawal and local export are visible in Data settings. Future QA overrides must be marked and excluded from randomized analysis.
- Before actual A/B recruitment: obtain institutional/supervisor approval and define eligibility, consent wording, retention, protocol/model version freeze, stopping rule and participant-level analysis. Ensure treatment/control are comparably ready. Record actual decision-to-queue-occurrence-to-playback links before claiming causal exposure metrics. No change to arm should occur silently after the trial starts.

## Privacy and export

Separate local research enrollment requires explicit consent plus Smart recommendations and listening history. The underlying personal history remains local; enrollment permits export only of events after its durable sequence and wall-clock cutoff, excluding instances that began before enrollment. Disabling either preference pauses research decision recording. The existing personal-history recorder retains its Smart/history gates. Withdrawal revokes export, removes the enrollment key and local decision log; clearing history/resetting personalization ends enrollment, as does restoring a backup. Ordinary playback does not require participation. No new permission, account, network endpoint, bot token, direct developer access, or automatic upload.

Study state and decision records live in Android no-backup storage and are not part of portable backups. Each enrollment has a separate HMAC-SHA256 key, never exported. Track/session/playback IDs and title/artist/album tokens are pseudonymized using separate namespaces. No raw names, source IDs, chat/account IDs, filenames, URI/path, audio, artwork, precise location or device identifier. Pseudonyms link within one enrollment only, not across devices. Listening patterns can still identify people: this is **pseudonymized**, not anonymous.

Settings > Data has two distinct exports. **Personal backup & restore** uses the existing restorable `.mzx` format, optionally including private listening history (including phase-3 coarse output/offline context when available). Music files, Telegram sessions, learned weights and research enrollment are not portable; reimport the music sources before restoring to match canonical tracks. Older history records without the optional appended context fields still restore as unknown.

**Research participation** provides visible opt-in, withdrawal and local ZIP export. Export requires confirmation and Android's CreateDocument picker, works offline and does not send anything. The separate explicit official-bot submission in Spermer mode remains available for enrolled users. The user controls the saved file; withdrawal cannot recall existing copies.

### ZIP transport schema v3

The research file is `meowzix-research.zip`, not an importable backup. Contents:

| File | Contents |
|---|---|
| manifest.json | Package ID, dataset/protocol/schema and participant metadata, truncation flags, per-file row counts, byte counts and SHA-256 checksums |
| events.jsonl | Consent-scoped behavioral events |
| tracks.jsonl | Current pseudonymized catalog snapshot |
| rewards.jsonl | Finalized playback reward labels |
| decisions.jsonl | Returned recommendations and model provenance, with stable decision IDs |
| exposures.jsonl | Confirmed generated Smart Queue playback starts linked to a decision, rank and pseudonymized queue occurrence |
| acoustic_features.jsonl | Up to 2,000 post-consent full-track acoustic snapshots, linked to the catalog by pseudonymous track ID |
| metrics.json | Descriptive behavior grouped by playback mode, decision counts, and attributed outcomes grouped by actual engine/version/pilot/override |

Each JSONL line is one record; an empty table is an empty file. The ZIP is a full **bounded** snapshot, not an incremental delivery protocol. Deduplicate overlapping exports by participant + event sequence, playback ID for rewards, track ID for catalog, and decision ID for decisions. Older logged decisions receive deterministic enrollment-scoped IDs on export. The checksums detect accidental corruption, not authenticity. Descriptive rates by playback mode are not algorithm outcomes. Attributed rates use only explicitly linked Smart Queue starts with a unique matching terminal event. Decision references are in-memory and attached only after a queue mutation is accepted; no attribution is invented for restored queues, direct picks, manual moves, unlogged tails or other surfaces. Missing/invalid log entries are excluded and counted. This conservative partial coverage is not yet a causal estimate. No fabricated audio vectors or exposure data are included.

### Underlying dataset schema v3

| Field | Meaning |
|---|---|
| protocol, schema_version, app_version, participant, assigned_arm | Stable enrollment and format provenance |
| feature_schema, feature_names, reward_schema | Shared numerical feature/reward contracts |
| events | Relative sequence/time, pseudonymous playback/track/session, event type, local hour/day/bucket, duration/position/completion, initiator/mode, coarse route and offline context |
| catalog | Current visible-track snapshot with pseudonymous metadata tokens, duration, age in library; missing values remain null/empty |
| rewards | Observed reward of finalized playback instances under the current reward builder |
| decisions | Actual engine/version, pilot/fallback and QA flags, surface, ordered returned track pseudonyms, matching scores, returned/eligible counts |
| exposures | Decision ID, rank (one-based), pseudonymous queue occurrence, playback and track, start sequence |
| events_truncated, catalog_truncated, decision_log_limit_reached | Explicit limits; do not treat capped datasets as complete |
| decisions_are_not_playback_exposures | A returned recommendation is not evidence that the user saw/heard it |
| catalog_is_export_time_snapshot | Current metadata is not a causal historical feature snapshot |
| acoustics_are_export_time_snapshots | Numeric acoustic snapshots available at export, with extraction time relative to consent. They do not reconstruct earlier decision inputs. |
| acoustic_features_truncated, acoustic_records_excluded | Explicit row cap and exclusions. Absence of a row is not a numerical zero. |

Current bounded export: first 20,000 post-consent events, 10,000 visible catalog rows, first 100 returned tracks/scores per decision, and 4 MiB of best-effort local decision logs. These bounds protect mobile memory/storage. A complete long-running trial still needs paginated/streamed exports and broader occurrence-level attribution across restarts and non-Smart-Queue surfaces; do not infer exposures or historical candidate sets by joining timestamps alone. A research export is separate from application backup. Raw learned feature vectors trained on pre-consent history are deliberately not included; derive research features offline from the consent-scoped history. Genre, release year, global popularity, user tags and track number are excluded.

## Announcements

Settings > Information > Announcements reads up to ten supported text posts from the official public Telegram channel, default `@meowzix_player`, using the existing authorized TDLib connection. It refreshes on entering the page and manually; offline mode disables fetching and opening release links. It does not auto-join, post, download media, execute commands or alter research settings.

### Publishing format

- General news: first line `#news`, followed by the body on subsequent lines. Untagged legacy text posts are also news.
- Stable release: first line `#release #v1_1_0`, followed by the changelog. Two or three numeric version components are supported; patch defaults to zero. The installed version is compared numerically, not lexicographically. Malformed release headers and unsupported leading hashtags are ignored.
- Only releases newer than the installed version offer an update action. This action opens the fixed official GitHub releases page, not any URL or APK supplied by a Telegram post. No automatic download or installation is performed. A channel release announcement alone does not prove that the corresponding GitHub release exists; the publisher should publish GitHub first.
- Text is inert and bounded; other message types are outside this slice.

The default official public channel is `@meowzix_player` (TDLib chat ID `-1006097118396`, confirmed via Bot API by the maintainer). The username must resolve to that numeric ID and a channel. The existing Gradle/CI configuration can override both for a trusted test build; a missing or invalid numeric ID fails closed. No trust-on-first-use fallback remains.

## Official Telegram community and research transport

Settings > Data > Meowzix community has separate Start bot and Join channel actions. They use the already-authorized TDLib user account, require an explicit confirmation for each action, and are disabled in Offline mode. They never run on login, enrollment or startup. `@MeowzixBot` must resolve to private chat/user ID `9147657057` and a bot user type; the channel must match the pinned numeric ID and channel type. The Start action uses deep-link parameter `app`; Join verifies membership where possible and distinguishes unconfirmed membership. No admin ID or bot token is embedded.

Settings > Discovery > Recommendation (Spermer mode) > Share data sends the existing ZIP as a private Telegram document, caption `meowzix_research_v1`, at most 19 MiB. It requires enrollment, explicit disclosure that the operator sees the sender's Telegram identity, and an online authorized session. Consent and account/session are checked again before dispatch. This is not a personal backup, and joining the community is not research enrollment. The visible local export and withdrawal actions remain. The sending operation is serialized; no automatic retry or background resubmission. TDLib success/failure updates are correlated to the pending message on the original client. Timeout or interruption is not a receipt: the participant should check the bot chat before retrying. The private cache upload source is removed after a definitive result; an uncertain upload may retain its cache file for TDLib and can be removed by clearing app cache once delivery is resolved. Confirmed Telegram delivery does not mean the research bot validated or stored the dataset. The bot backend is not yet implemented.

## Deferred work

- Feedback Hub, bug reports, feature requests, and research questionnaires/session ratings.
- Typed announcements beyond news/releases: polls, feature spotlight, research campaigns, promotions and important notices; persistent inbox/read state and home bell.
- Bot backend: start/help flows, dataset ingestion, strict ZIP/schema/checksum validation and deduplication, durable receipt IDs, admin authorization and metrics, participant deletion/retention workflow. Keep the token server-side.
- Research validity: decision-to-queue-to-playback attribution, complete candidate sets and causal feature snapshots, incremental/paginated exports, dataset loader/validator, pilot separation and actual A/B readiness.
- Recommendation roadmap: acoustic features, ranker/baseline and online learning evaluation, embeddings, genuine generative sequence model, comparative evaluation.

## Verification

Unit tests cover assignment, fallback, override and HMAC namespace isolation. Room instrumentation covers enrollment cutoff, exclusion of pre-consent playback, no raw IDs, paused collection, and withdrawal. The public channel integration requires a configured test channel and an authenticated device; do not claim live delivery until that flow is exercised.
