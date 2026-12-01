#!/usr/bin/env bash
# Installs Artifact Hub on the emulator and takes screenshots of key states.
set -x
mkdir -p shots
shot() { sleep "${2:-4}"; adb exec-out screencap -p > "shots/$1.png"; }
SIZE=$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1); W=${SIZE%x*}; H=${SIZE#*x}

adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb shell settings put global window_animation_scale 0
adb shell cmd uimode night yes

# 1. Hub, first launch (My Tasks pre-filled)
adb shell am start -W -n fr.ragulan.mytasks/.MainActivity
shot 1-hub 6

# 2. Share a link to the app: it is added and opened
adb shell am start -W -a android.intent.action.SEND -t text/plain \
  --es android.intent.extra.TEXT "'look https://claude.ai/artifact/BnC149DWbyxbRNEYTjB3DH'" -n fr.ragulan.mytasks/.MainActivity
shot 2-opened-page 12

# 3. Back to the hub: the page should be listed as open
adb shell input keyevent KEYCODE_BACK
shot 3-hub-after-back 4

# 4. Reopen it from the hub (first row): same page, no reload
adb shell input tap $(( W / 3 )) $(( H * 38 / 100 ))
shot 4-reopened 5

# 5. Light mode hub
adb shell input keyevent KEYCODE_BACK
adb shell cmd uimode night no
shot 5-light 5

adb logcat -d | grep -iE "mytasks|chromium|AndroidRuntime" | tail -80 > shots/logcat.txt
ls -la shots
