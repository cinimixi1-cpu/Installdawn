#!/bin/bash
# Usage: run on a booted emulator, with Installdawn.apk in the current folder.
mkdir -p shots
PKG=com.michel.installdawn
adb install -r Installdawn.apk
adb logcat -c
adb shell am start -W -n $PKG/.MainActivity
sleep 6
adb exec-out screencap -p > shots/1-home.png
adb shell am start -W -a android.intent.action.SEND -t text/plain -n $PKG/.MainActivity --es android.intent.extra.TEXT "https://www.instagram.com/reel/Chunk8-jurw/"
sleep 8
adb exec-out screencap -p > shots/2-working.png
sleep 55
adb exec-out screencap -p > shots/3-result.png
adb shell ls -la /sdcard/Movies/Installdawn > shots/files.txt 2>&1
adb logcat -d -b crash > shots/crash.txt
adb logcat -d | grep -iE "installdawn|chromium|AndroidRuntime" | tail -200 > shots/log.txt
adb shell pidof $PKG || { echo "::error::app is not running"; cat shots/crash.txt; exit 1; }
