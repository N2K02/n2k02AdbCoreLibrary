#!/usr/bin/env bash
set -euo pipefail
package=dev.n2k02.adb.framesmoke
apk=native-smoke/build/outputs/apk/release/native-smoke-release.apk
log=native-smoke/build/arne-native-smoke.log
adb wait-for-device
adb logcat -c
adb install -r "$apk"
adb shell am start -W -n "$package/dev.n2k02.adb.core.FrameSmokeActivity"
for round in $(seq 1 30); do
  adb logcat -d -s AdbFrameSmoke:I linker:V AndroidRuntime:E nativeloader:V > "$log"
  if grep -q 'nativeParserSmoke=fail' "$log"; then cat "$log"; exit 1; fi
  if grep -Eq 'nativeParserSmoke=pass chunks=[1-9][0-9]*' "$log"; then cat "$log"; exit 0; fi
  sleep 1
done
cat "$log"
echo "Missing actual native shell frame parser marker" >&2
exit 1
