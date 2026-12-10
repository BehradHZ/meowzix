#!/usr/bin/env bash

# The emulator action executes each script line in a separate shell. Keep the test
# exit status and the diagnostic collection together, including when tests fail.
set +e
mkdir -p app/build/diagnostics

# Copy while the test APK is installed, before runner cleanup removes app-owned files.
copy_playlist_previews() {
    for preview_package in dev.behradhz.meowzix dev.behradhz.meowzix.test; do
        preview_path="/sdcard/Android/data/$preview_package/files/playlist-previews"
        if adb shell test -d "$preview_path" 2>/dev/null; then
            adb pull "$preview_path" app/build/diagnostics/ >/dev/null 2>&1 || true
        fi
    done
}

gradle :app:connectedDebugAndroidTest --stacktrace &
instrumentation_pid=$!
while kill -0 "$instrumentation_pid" 2>/dev/null; do
    copy_playlist_previews
    sleep 2
done
wait "$instrumentation_pid"
instrumentation_status=$?
copy_playlist_previews
adb logcat -d -v threadtime > app/build/diagnostics/instrumentation-logcat.txt || true
# Print failure names and messages, not just Gradle's generic report path.
python3 - <<'PY'
from pathlib import Path
import xml.etree.ElementTree as ET
for report in Path("app/build/outputs/androidTest-results/connected").rglob("TEST-*.xml"):
    try:
        root = ET.parse(report).getroot()
    except ET.ParseError:
        continue
    for case in root.iter("testcase"):
        for problem in list(case.findall("failure")) + list(case.findall("error")):
            print("FAILED:", case.get("classname"), case.get("name"))
            print((problem.get("message", "") + "\n" + (problem.text or ""))[:4000])
PY
exit "$instrumentation_status"
