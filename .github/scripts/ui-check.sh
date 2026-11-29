#!/usr/bin/env bash
# Installs Termux + My Tasks on the emulator and takes screenshots of key states.
set -x
mkdir -p shots
shot() { sleep "${2:-4}"; adb exec-out screencap -p > "shots/$1.png"; }

adb install -r -g termux.apk || adb install -r termux.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell settings put global window_animation_scale 0

# 1. Dark mode, first launch: permission prompt expected
adb shell cmd uimode night yes
adb shell am start -W -n fr.ragulan.mytasks/.MainActivity
shot 1-dark-first-launch 8

# 2. Permission granted, app restarted: status should read "Claude"
adb shell pm grant fr.ragulan.mytasks com.termux.permission.RUN_COMMAND || true
adb shell am force-stop fr.ragulan.mytasks
adb shell am start -W -n fr.ragulan.mytasks/.MainActivity
shot 2-dark-granted 6

# 3. Keyboard open on the command bar: bar should sit above the keyboard
SIZE=$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1); W=${SIZE%x*}; H=${SIZE#*x}
adb shell input tap $(( W / 3 )) $(( H * 91 / 100 ))
adb shell input text "add%sbuy%sbread"
shot 3-keyboard 4

# 4. Light mode
adb shell input keyevent KEYCODE_BACK
adb shell am force-stop fr.ragulan.mytasks
adb shell cmd uimode night no
adb shell am start -W -n fr.ragulan.mytasks/.MainActivity
shot 4-light 6

adb logcat -d | grep -iE "mytasks|chromium|AndroidRuntime" | tail -80 > shots/logcat.txt
ls -la shots
