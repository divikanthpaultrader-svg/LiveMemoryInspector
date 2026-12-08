#!/data/data/com.termux/files/usr/bin/bash
cd "$(dirname "$0")"
gradle assembleDebug && termux-open app/build/outputs/apk/debug/app-debug.apk
