# Bounded Telegram discovery and conservative automatic deduplication

Chat discovery, TDLib transport updates and music indexing are independent. The picker displays
cached rows during refresh and accepts progressively discovered matches. It searches TDLib's local
index first, then its server/public indexes for meaningful queries, with account-bound requests,
bounded parallel hydration and cancellation. Music history indexing retains its existing durable
checkpoints and live updates. Ordinary TDLib Updating -> Ready transitions no longer reload chats.

Automatic reconciliation reuses the reversible Track merge transaction. Eligible evidence is the
same Telegram persistent file identity within one account or a matching stored SHA-256 confirmed by
re-reading both currently readable files. It does not download tracks or infer identity from title.
Only isolated exact pairs qualify; tracks involved in prior merges (including Undo), downloads,
send records, ambiguous groups, or a nonempty playback queue are deferred. Source IDs, playlists,
history, favorite and merge provenance survive; existing metadata-only merge remains manual.
This intentionally does not implement acoustic fingerprinting or a migration of active transfer jobs.
