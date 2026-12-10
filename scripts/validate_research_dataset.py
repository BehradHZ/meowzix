#!/usr/bin/env python3
"""Validate Meowzix research ZIP v1/v2/v3 locally; never send participant data."""
import argparse
import hashlib
import json
import math
import re
import sys
import zipfile

HEX = re.compile(r"[0-9a-f]{64}\Z")
FINAL = {"PLAY_COMPLETED", "PLAY_STOPPED", "SKIPPED_EARLY", "SKIPPED_LATE", "QUEUE_REMOVED"}
MAX_UNPACKED = 128 * 1024 * 1024


def require(condition, message):
    if not condition:
        raise ValueError(message)


def unique(rows, key):
    result = {}
    for row in rows:
        value = row[key]
        require(value not in result, f"Duplicate {key}")
        result[value] = row
    return result


def token(value):
    require(isinstance(value, str) and HEX.fullmatch(value), "Invalid pseudonymous identifier")


def validate_acoustic(row, tracks):
    def numeric(value):
        return value is None or (type(value) in (float, int) and math.isfinite(value))

    def fields(block, keys):
        require(isinstance(block, dict) and set(block) == set(keys.split())
                and all(numeric(value) for value in block.values()), "Invalid acoustic numeric fields")

    names = ("track acoustic_schema extractor_version extracted_elapsed_ms scope complete duration_ms mono_samples "
             "boundary_ms global spectral tempo_candidates vectors segments beginning ending")
    require(set(row) == set(names.split()), "Unexpected or missing acoustic fields")
    token(row["track"])
    require(row["track"] in tracks, "Acoustic track missing from catalog")
    require(row["acoustic_schema"] == 6 and row["extractor_version"] == "6-streaming-1", "Unsupported acoustic contract")
    require(row["scope"] == "full_track" and row["complete"] is True, "Incomplete acoustic result")
    require(all(type(row[k]) is int and row[k] >= 0 for k in ("duration_ms", "mono_samples", "boundary_ms",
                                                              "extracted_elapsed_ms")), "Invalid acoustic coverage")
    require(row["duration_ms"] > 0 and row["mono_samples"] > 0, "Empty acoustic coverage")
    fields(row["global"], "mean_square_fs2 sample_peak_fs rms_fs rms_dbfs crest_db silence_ratio "
           "dynamic_spread_db integrated_lufs loudness_range_lu onsets_per_second")
    require(set(row["spectral"]) == set("centroid_hz bandwidth_hz rolloff85_hz flatness flux zero_crossing_rate".split()),
            "Invalid acoustic spectrum")
    for statistic in row["spectral"].values():
        fields(statistic, "mean sd count")
    require(type(row["segments"]) is list and len(row["segments"]) == 12, "Invalid acoustic segment dimensions")
    for section in [*row["segments"], row["beginning"], row["ending"]]:
        fields(section, "mean_square_fs2 centroid_hz flux silence_ratio frame_support")
    tempo = row["tempo_candidates"]
    require(type(tempo) is list and len(tempo) <= 5, "Invalid tempo dimensions")
    for candidate in tempo:
        fields(candidate, "bpm periodicity")
        require(45 <= candidate["bpm"] <= 210 and 0 <= candidate["periodicity"] <= 1, "Invalid tempo candidate")
    vectors = row["vectors"]
    require(set(vectors) == {"mfcc", "chroma", "contrast"}, "Unexpected acoustic vectors")
    for name, size in (("mfcc", 13), ("chroma", 12), ("contrast", 7)):
        vector = vectors[name]
        require(vector is None or (type(vector) is list and len(vector) == size
                and all(x is not None and numeric(x) for x in vector)), "Invalid acoustic vector")


def validate(path):
    warnings = []
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "Duplicate ZIP entry")
        require(sum(x.file_size for x in archive.infolist()) <= MAX_UNPACKED, "ZIP exceeds validation limit")
        manifest = json.loads(archive.read("manifest.json"))
        version = manifest["package_schema"]
        require(version in (1, 2, 3), "Unsupported package schema")
        require(manifest["schema_version"] in (1, 2, 3), "Unsupported dataset schema")
        require((version == 3) == (manifest["schema_version"] == 3), "Mismatched acoustic dataset schema")
        require(manifest["data_kind"] == "meowzix_research" and manifest["restorable_backup"] is False, "Not a research package")
        expected = {"events.jsonl", "tracks.jsonl", "rewards.jsonl", "decisions.jsonl", "metrics.json"}
        if version >= 2:
            expected.add("exposures.jsonl")
        if version == 3:
            expected.add("acoustic_features.jsonl")
            require(manifest["acoustics_are_export_time_snapshots"] is True, "Missing acoustic leakage boundary")
        require(set(names) == expected | {"manifest.json"}, "Unexpected or missing ZIP entry")
        require(set(manifest["files"]) == expected, "Invalid manifest file list")
        tables = {}
        for name in sorted(expected):
            raw = archive.read(name)
            info = manifest["files"][name]
            require(len(raw) == info["bytes"], f"Byte count mismatch: {name}")
            require(hashlib.sha256(raw).hexdigest() == info["sha256"], f"Checksum mismatch: {name}")
            if name.endswith(".jsonl"):
                rows = [json.loads(line) for line in raw.splitlines()]
                require(all(isinstance(row, dict) for row in rows), f"Invalid row: {name}")
                require(len(rows) == info["rows"], f"Row count mismatch: {name}")
                tables[name] = rows
            else:
                json.loads(raw)
    events = tables["events.jsonl"]
    sequences = [row["sequence"] for row in events]
    require(all(type(s) is int and s > 0 for s in sequences), "Invalid event sequence")
    require(sequences == sorted(set(sequences)), "Event sequence not strictly increasing")
    by_sequence = unique(events, "sequence")
    starts = {}
    for row in events:
        for key in ("track", "session", "playback"):
            token(row[key])
        if row["type"] == "PLAY_STARTED":
            require(row["playback"] not in starts, "Duplicate playback start")
            starts[row["playback"]] = row
    tracks = unique(tables["tracks.jsonl"], "track")
    for row in tracks.values():
        token(row["track"])
        for key in ("title_tokens", "artist_tokens", "album_tokens"):
            for value in row[key]:
                token(value)
    decisions = unique(tables["decisions.jsonl"], "decision_id")
    for row in decisions.values():
        for value in row["items"]:
            token(value)
        require(len(row["items"]) == len(row["scores"]), "Decision score/item count mismatch")
        require(all(s is None or (type(s) in (float, int) and math.isfinite(s)) for s in row["scores"]), "Invalid score")
    rewards = unique(tables["rewards.jsonl"], "playback")
    for row in rewards.values():
        terminal = by_sequence.get(row["terminal_sequence"])
        require(terminal is not None and terminal["type"] in FINAL and terminal["playback"] == row["playback"] and terminal["track"] == row["track"], "Reward terminal mismatch")
        value = row["reward"]
        require(type(value) in (int, float) and math.isfinite(value) and -1 <= value <= 1, "Invalid reward")
    exposures = unique(tables.get("exposures.jsonl", []), "playback")
    for row in exposures.values():
        token(row["queue_occurrence"])
        start = starts.get(row["playback"])
        decision = decisions.get(row["decision_id"])
        rank = row["rank"]
        require(start is not None and start["sequence"] == row["start_sequence"] and start["track"] == row["track"] and start["initiator"] == "SMART_SHUFFLE" and start["playback_mode"] == "SMART_SHUFFLE", "Exposure start mismatch")
        require(decision is not None and decision["surface"] == "smart_queue" and type(rank) is int and 1 <= rank <= len(decision["items"]) and decision["items"][rank - 1] == row["track"], "Exposure decision/rank mismatch")
    acoustics = unique(tables.get("acoustic_features.jsonl", []), "track")
    for row in acoustics.values():
        validate_acoustic(row, tracks)
    for flag in ("events_truncated", "catalog_truncated", "decision_log_limit_reached", "invalid_log_records",
                 "exposure_records_excluded", "acoustic_features_truncated", "acoustic_records_excluded"):
        if manifest.get(flag):
            warnings.append(flag)
    if any(row.get("items_truncated") for row in decisions.values()):
        warnings.append("decision_items_truncated")
    if any(row.get("pilot") or row.get("qa_override") for row in decisions.values()):
        warnings.append("pilot_or_qa_data_present")
    if any(row["track"] not in tracks for row in events):
        warnings.append("some_event_tracks_missing_from_current_catalog")
    if not exposures:
        warnings.append("no_attributed_smart_playbacks")
    return {"valid": True, "events": len(events), "tracks": len(tracks), "rewards": len(rewards), "decisions": len(decisions), "exposures": len(exposures), "acoustic_features": len(acoustics), "warnings": warnings}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("zip_path")
    args = parser.parse_args()
    try:
        print(json.dumps(validate(args.zip_path), indent=2))
    except (ValueError, KeyError, TypeError, OSError, zipfile.BadZipFile) as error:
        print(f"Invalid research package: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
