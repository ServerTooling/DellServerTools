#!/bin/sh
# Screenshots of the main screens in light and dark, on a running emulator, into app/build/outputs/screenshots.
# Runs ScreenshotTest straight through `am instrument`, as Gradle's connected test task uninstalls the app (and
# its files) when it ends. Run from android/.
set -eu
app=com.lilayam.dellservertools.debug
out=app/build/outputs/screenshots
./gradlew --no-daemon installDebug installDebugAndroidTest
mkdir -p "$out"
# Copy out whatever was taken, also when a run fails part way.
pull() { adb exec-out run-as "$app" tar -C files -cf - screenshots | tar -C "$out" -xf - || true; }
trap pull EXIT
for theme in light dark; do
    if [ "$theme" = dark ]; then adb shell cmd uimode night yes; else adb shell cmd uimode night no; fi
    adb shell am instrument -w -e class com.lilayam.dellservertools.e2e.ScreenshotTest -e theme "$theme" \
        "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/instrument-$theme.txt"
    grep -q '^OK (' "$out/instrument-$theme.txt"
done
adb shell cmd uimode night no
