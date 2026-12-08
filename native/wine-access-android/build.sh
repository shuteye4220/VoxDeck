#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_DIR="${1:-$SCRIPT_DIR/out}"
mkdir -p "$OUT_DIR"

echo "Building 64-bit wine-access-menu.dll..."
x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -shared -static-libgcc \
    -o "$OUT_DIR/wine-access-menu.dll" \
    "$SCRIPT_DIR/menu_hook.c" \
    "$SCRIPT_DIR/edit_hook.c" \
    "$SCRIPT_DIR/scintilla_hook.c" \
    "$SCRIPT_DIR/notification_hook.c" \
    "$SCRIPT_DIR/bootstrapper_hook.c" \
    -luser32 -lcomctl32 -lgdi32 -loleaut32

echo "Building 32-bit wine-access-menu32.dll..."
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -shared -static-libgcc -Wl,--kill-at \
    -o "$OUT_DIR/wine-access-menu32.dll" \
    "$SCRIPT_DIR/menu_hook.c" \
    "$SCRIPT_DIR/edit_hook.c" \
    "$SCRIPT_DIR/notification_hook.c" \
    "$SCRIPT_DIR/bootstrapper_hook.c" \
    -luser32 -lcomctl32 -loleaut32

echo "Building 32-bit wine-access-menu-host32.exe..."
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -mwindows -static-libgcc \
    -o "$OUT_DIR/wine-access-menu-host32.exe" \
    "$SCRIPT_DIR/menu_host32.c" \
    -luser32

echo "Building 64-bit android-wine-access.exe..."
x86_64-w64-mingw32-g++ -std=c++20 -O2 -Wall -Wextra -mwindows -static-libgcc -static-libstdc++ \
    -o "$OUT_DIR/android-wine-access.exe" \
    "$SCRIPT_DIR/android_wine_access.cpp" \
    "$SCRIPT_DIR/bootstrapper_controls.cpp" \
    -lws2_32 -luser32 -lcomctl32 -loleacc -lshell32 -lole32 -loleaut32 -luuid

ls -lh "$OUT_DIR"
