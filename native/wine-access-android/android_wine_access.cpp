// SPDX-License-Identifier: LGPL-2.1-or-later
/*
 * VoxDeck Android Wine Access Helper (Pure Win64 PE)
 *
 * Derived from storm/wine-access (LGPL-2.1-or-later), adapted to run as a
 * standalone pure Windows PE executable inside Winlator/GameNative Wine
 * containers and forward UIA notifications, native menus, Edit/Scintilla
 * actions, and Win32 standard control events over localhost TCP JSON-lines
 * (127.0.0.1:VOXDECK_SPEECH_PORT) to VoxDeck's Android Speech Bridge.
 */

#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <commctrl.h>
#include <oleacc.h>
#include <shellapi.h>

#include "bootstrapper_controls.h"
#include "bootstrapper_hook.h"
#include "control_class.h"
#include "edit_hook.h"
#include "foreground_hooks.h"
#include "hook_exclusions.h"
#include "menu_bridge.h"

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <string>

namespace {

constexpr int DEFAULT_PORT = 3458;
constexpr DWORD SOCKET_TIMEOUT_MS = 250;
constexpr UINT_PTR POLL_TIMER_ID = 1;
constexpr UINT POLL_INTERVAL_MS = 100;

CRITICAL_SECTION g_netLock;
SOCKET g_sock = INVALID_SOCKET;
int g_port = DEFAULT_PORT;
char g_token[128] = {};

WineAccessHookExclusions g_exclusions{};
std::deque<WineAccessMenuEvent> g_menuEvents;
std::deque<WineAccessTextEvent> g_textEvents;
std::deque<WineAccessNotificationEvent> g_notificationEvents;

HWND g_bridgeWindow = nullptr;
std::string g_lastMenuKey;
ULONGLONG g_lastMenuOwner = 0;
std::string g_lastFocusKey;
HWND g_lastListBox = nullptr;
int g_lastListBoxIdx = -1;
HWND g_lastCombo = nullptr;
std::string g_lastComboVal;

// Battle.net setup ("Blizzard Bootstrapper") draws its wizard in one window
// and only exposes it through UI Automation. A worker reads the focused
// control; the in-process hook copies checkbox state, which Wine's UIA
// client cannot query across processes.
BootstrapperControlReader g_bootstrapperReader;
WineAccessBootstrapperState g_bootstrapperState{};
HWND g_lastBootstrapperWindow = nullptr;
std::string g_lastBootstrapperIdentity;
std::string g_lastBootstrapperName;
std::string g_lastBootstrapperValue;
std::string g_lastBootstrapperStates;

// Programs whose UI threads never receive the native menu/input hooks.
// The Battle.net launcher is a Chromium (CEF) app: the hooks have nothing to
// read there, and loading them into it only adds risk. The setup wizard is
// not listed because reading it needs the hooks.
const wchar_t *const DEFAULT_HOOK_EXCLUSIONS[] = {
    L"Battle.net.exe",
    L"Battle.net Launcher.exe",
};

struct ControlDesc {
    std::string name;
    std::string role;
    std::string value;
    std::string states;
    std::string description;
    int pos = 0;
    int count = 0;
};

void load_bridge_config() {
    char buf[128] = {};
    DWORD n = GetEnvironmentVariableA("VOXDECK_SPEECH_PORT", buf, sizeof(buf));
    if (n > 0 && n < sizeof(buf)) {
        int p = std::atoi(buf);
        if (p > 0 && p <= 65535) g_port = p;
    }
    n = GetEnvironmentVariableA("VOXDECK_SPEECH_TOKEN", g_token, sizeof(g_token));
    if (n == 0 || n >= sizeof(g_token)) g_token[0] = '\0';
}

void close_socket_locked() {
    if (g_sock != INVALID_SOCKET) {
        closesocket(g_sock);
        g_sock = INVALID_SOCKET;
    }
}

bool ensure_connected_locked() {
    if (g_sock != INVALID_SOCKET) return true;
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) return false;
    int nodelay = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char *>(&nodelay), sizeof(nodelay));
    DWORD timeout = SOCKET_TIMEOUT_MS;
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char *>(&timeout), sizeof(timeout));
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char *>(&timeout), sizeof(timeout));

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<unsigned short>(g_port));
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(s, reinterpret_cast<sockaddr *>(&addr), sizeof(addr)) != 0) {
        closesocket(s);
        return false;
    }
    g_sock = s;
    return true;
}

void send_json_line(const std::string &line) {
    EnterCriticalSection(&g_netLock);
    for (int attempt = 0; attempt < 2; ++attempt) {
        if (!ensure_connected_locked()) break;
        const char *ptr = line.c_str();
        int rem = static_cast<int>(line.size());
        bool ok = true;
        while (rem > 0) {
            int sent = send(g_sock, ptr, rem, 0);
            if (sent <= 0) {
                ok = false;
                break;
            }
            ptr += sent;
            rem -= sent;
        }
        if (ok) break;
        close_socket_locked();
    }
    LeaveCriticalSection(&g_netLock);
}

std::string to_utf8(const wchar_t *wstr) {
    if (!wstr || !*wstr) return {};
    int len = WideCharToMultiByte(CP_UTF8, 0, wstr, -1, nullptr, 0, nullptr, nullptr);
    if (len <= 1) return {};
    std::string out(static_cast<size_t>(len - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, wstr, -1, out.data(), len - 1, nullptr, nullptr);
    return out;
}

std::string json_escape(const std::string &s) {
    std::string out;
    out.reserve(s.size() + 16);
    for (unsigned char c : s) {
        switch (c) {
            case '\"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char hex[8];
                    std::snprintf(hex, sizeof(hex), "\\u%04x", static_cast<unsigned int>(c));
                    out += hex;
                } else {
                    out.push_back(static_cast<char>(c));
                }
        }
    }
    return out;
}

void send_speak(const char *source, const std::string &text, bool interrupt) {
    if (text.empty()) return;
    std::string msg = "{\"op\":\"speak\",\"source\":\"";
    msg += source;
    msg += "\"";
    if (g_token[0] != '\0') {
        msg += ",\"token\":\"";
        msg += json_escape(g_token);
        msg += "\"";
    }
    msg += ",\"interrupt\":";
    msg += interrupt ? "true" : "false";
    msg += ",\"text\":\"";
    msg += json_escape(text);
    msg += "\"}\n";
    send_json_line(msg);
}

void send_cancel(const char *source) {
    std::string msg = "{\"op\":\"cancel\",\"source\":\"";
    msg += source;
    msg += "\"";
    if (g_token[0] != '\0') {
        msg += ",\"token\":\"";
        msg += json_escape(g_token);
        msg += "\"";
    }
    msg += "}\n";
    send_json_line(msg);
}

void send_control_event(const char *type, const ControlDesc &c) {
    if (c.name.empty() && c.role.empty() && c.value.empty() && c.description.empty()) return;
    std::string msg = "{\"op\":\"event\",\"source\":\"wine-access\",\"type\":\"";
    msg += type;
    msg += "\"";
    if (g_token[0] != '\0') {
        msg += ",\"token\":\"";
        msg += json_escape(g_token);
        msg += "\"";
    }
    if (!c.name.empty()) msg += ",\"name\":\"" + json_escape(c.name) + "\"";
    if (!c.role.empty()) msg += ",\"role\":\"" + json_escape(c.role) + "\"";
    if (!c.value.empty()) msg += ",\"value\":\"" + json_escape(c.value) + "\"";
    if (!c.states.empty()) msg += ",\"states\":\"" + json_escape(c.states) + "\"";
    if (!c.description.empty()) msg += ",\"description\":\"" + json_escape(c.description) + "\"";
    if (c.pos > 0) msg += ",\"pos\":" + std::to_string(c.pos);
    if (c.count > 0) msg += ",\"count\":" + std::to_string(c.count);
    msg += "}\n";
    send_json_line(msg);
}

void strip_mnemonics(wchar_t *text) {
    wchar_t *out = text;
    for (wchar_t *in = text; *in != L'\0'; ++in) {
        if (*in == L'&') {
            if (in[1] != L'&') continue;
            ++in;
        }
        *out++ = *in;
    }
    *out = L'\0';
}

void trim_label(wchar_t *text) {
    int len = lstrlenW(text);
    if (len > 0 && text[len - 1] == L':') text[len - 1] = L'\0';
}

bool get_control_text(HWND window, wchar_t *text, int capacity) {
    DWORD_PTR res = 0;
    text[0] = L'\0';
    if (!SendMessageTimeoutW(window, WM_GETTEXT, capacity, reinterpret_cast<LPARAM>(text),
                             SMTO_ABORTIFHUNG, 150, &res)) {
        return false;
    }
    wchar_t cls[128] = {};
    if (GetClassNameW(window, cls, 128) &&
        (wine_access_class_matches(cls, L"Button") ||
         (wine_access_class_matches(cls, L"Static") && !(GetWindowLongPtrW(window, GWL_STYLE) & SS_NOPREFIX)))) {
        strip_mnemonics(text);
    }
    return text[0] != L'\0';
}

void find_control_label(HWND window, wchar_t *text, int capacity) {
    text[0] = L'\0';
    wchar_t cls[64] = {};
    HWND prev = window;
    for (int hop = 0; hop < 3; ++hop) {
        prev = GetWindow(prev, GW_HWNDPREV);
        if (!prev || !GetClassNameW(prev, cls, 64)) return;
        if (!wine_access_class_matches(cls, L"Static") && !wine_access_class_matches(cls, L"Button")) continue;
        if (get_control_text(prev, text, capacity)) trim_label(text);
        return;
    }
}

ControlDesc describe_control(HWND window) {
    ControlDesc c;
    wchar_t cls[64] = {};
    wchar_t text[512] = {};
    wchar_t label[256] = {};
    if (!GetClassNameW(window, cls, 64)) return c;

    const LONG_PTR style = GetWindowLongPtrW(window, GWL_STYLE);
    const bool isEdit = wine_access_class_matches(cls, L"Edit") ||
                        wine_access_class_matches(cls, L"RICHEDIT50W") ||
                        wine_access_class_matches(cls, L"RichEdit20W") ||
                        wine_access_class_matches(cls, L"RichEdit20A");
    if (!isEdit || !(style & ES_PASSWORD)) {
        get_control_text(window, text, 512);
    }

    if (wine_access_class_matches(cls, L"Button")) {
        c.name = to_utf8(text);
        DWORD_PTR checked = 0;
        switch (style & BS_TYPEMASK) {
            case BS_CHECKBOX:
            case BS_AUTOCHECKBOX:
            case BS_3STATE:
            case BS_AUTO3STATE:
                c.role = "check box";
                SendMessageTimeoutW(window, BM_GETCHECK, 0, 0, SMTO_ABORTIFHUNG, 150, &checked);
                c.states = checked == BST_CHECKED ? "checked" :
                           checked == BST_INDETERMINATE ? "half checked" : "not checked";
                break;
            case BS_RADIOBUTTON:
            case BS_AUTORADIOBUTTON:
                c.role = "radio button";
                SendMessageTimeoutW(window, BM_GETCHECK, 0, 0, SMTO_ABORTIFHUNG, 150, &checked);
                c.states = checked == BST_CHECKED ? "checked" : "not checked";
                break;
            case BS_GROUPBOX:
                c.role = "grouping";
                break;
            default:
                c.role = "button";
                break;
        }
        return c;
    }

    if (isEdit) {
        find_control_label(window, label, 256);
        c.name = to_utf8(label);
        c.role = (style & ES_READONLY) ? "read only edit" : "edit";
        if (style & ES_PASSWORD) {
            c.description = "password";
        } else {
            c.value = to_utf8(text);
        }
        return c;
    }

    if (wine_access_class_matches(cls, L"ComboBox") || wine_access_class_matches(cls, L"ComboBoxEx32")) {
        find_control_label(window, label, 256);
        c.name = to_utf8(label);
        c.role = "combo box";
        c.value = to_utf8(text);
        g_lastCombo = window;
        g_lastComboVal = c.value;
        return c;
    }

    if (wine_access_class_matches(cls, L"ListBox") || wine_access_class_matches(cls, L"ComboLBox")) {
        find_control_label(window, label, 256);
        c.name = to_utf8(label);
        c.role = "list";
        DWORD_PTR sel = static_cast<DWORD_PTR>(-1);
        DWORD_PTR cnt = 0;
        SendMessageTimeoutW(window, LB_GETCOUNT, 0, 0, SMTO_ABORTIFHUNG, 150, &cnt);
        SendMessageTimeoutW(window, LB_GETCURSEL, 0, 0, SMTO_ABORTIFHUNG, 150, &sel);
        if (static_cast<LONG_PTR>(sel) >= 0) {
            DWORD_PTR len = 0;
            SendMessageTimeoutW(window, LB_GETTEXTLEN, sel, 0, SMTO_ABORTIFHUNG, 150, &len);
            if (len < 512 &&
                SendMessageTimeoutW(window, LB_GETTEXT, sel, reinterpret_cast<LPARAM>(text),
                                    SMTO_ABORTIFHUNG, 150, &len)) {
                c.value = to_utf8(text);
            }
            c.pos = static_cast<int>(sel) + 1;
        }
        if (static_cast<LONG_PTR>(cnt) > 0) c.count = static_cast<int>(cnt);
        g_lastListBox = window;
        g_lastListBoxIdx = static_cast<int>(sel);
        return c;
    }

    if (wine_access_class_matches(cls, L"msctls_trackbar32")) {
        find_control_label(window, label, 256);
        c.name = to_utf8(label);
        c.role = "slider";
        DWORD_PTR pos = 0;
        SendMessageTimeoutW(window, TBM_GETPOS, 0, 0, SMTO_ABORTIFHUNG, 150, &pos);
        c.value = std::to_string(static_cast<LONG>(pos));
        return c;
    }

    if (wine_access_class_matches(cls, L"Static")) {
        c.name = to_utf8(text);
        c.role = "static text";
        return c;
    }

    c.name = to_utf8(text);
    return c;
}

void present_focus_window(HWND window, const char *type) {
    if (!window || !IsWindowVisible(window)) return;
    // Its title is spoken on foreground; its controls come from UIA below.
    if (is_bootstrapper_window(window)) return;
    HWND fg = GetForegroundWindow();
    if (!fg || GetAncestor(window, GA_ROOT) != GetAncestor(fg, GA_ROOT)) return;

    if (GetPropW(window, EDIT_STATE_PROPERTY)) {
        PostMessageW(window, RegisterWindowMessageW(EDIT_FOCUS_MESSAGE), 0, 0);
        return;
    }

    ControlDesc c = describe_control(window);
    std::string key = std::to_string(reinterpret_cast<uintptr_t>(window)) + "|" +
                      c.name + "|" + c.role + "|" + c.value + "|" + c.states + "|" + std::to_string(c.pos);
    if (key == g_lastFocusKey) return;
    g_lastFocusKey = key;
    send_control_event(type, c);
}

void handle_menu_event(const WineAccessMenuEvent &ev) {
    HWND owner = reinterpret_cast<HWND>(static_cast<UINT_PTR>(ev.owner));
    if (!owner) return;
    if (ev.flags & WINE_ACCESS_MENU_CLOSED) {
        if (!g_lastMenuKey.empty() && ev.owner == g_lastMenuOwner) {
            g_lastMenuKey.clear();
            g_lastMenuOwner = 0;
            g_lastFocusKey.clear();
            GUITHREADINFO info{};
            info.cbSize = sizeof(info);
            if (owner == GetAncestor(GetForegroundWindow(), GA_ROOT) &&
                GetGUIThreadInfo(GetWindowThreadProcessId(owner, nullptr), &info) &&
                info.hwndFocus) {
                present_focus_window(info.hwndFocus, "focus");
            }
        }
        return;
    }
    if (owner != GetAncestor(GetForegroundWindow(), GA_ROOT)) return;

    ControlDesc c;
    c.name = to_utf8(ev.name);
    c.role = (ev.flags & WINE_ACCESS_MENU_SUBMENU) ? "submenu" : "menu item";
    c.value = to_utf8(ev.shortcut);
    if (ev.flags & WINE_ACCESS_MENU_CHECKED) c.states = "checked";
    if (ev.flags & WINE_ACCESS_MENU_DISABLED) {
        if (!c.states.empty()) c.states += ", ";
        c.states += "unavailable";
    }
    std::string key = std::to_string(ev.owner) + ":" + std::to_string(ev.menu) + ":" +
                      std::to_string(ev.item) + ":" + c.name + ":" + c.states;
    if (key == g_lastMenuKey) return;
    g_lastMenuKey = key;
    g_lastMenuOwner = ev.owner;
    send_control_event("menu", c);
}

void handle_text_event(const WineAccessTextEvent &ev) {
    HWND owner = reinterpret_cast<HWND>(static_cast<UINT_PTR>(ev.owner));
    HWND control = reinterpret_cast<HWND>(static_cast<UINT_PTR>(ev.control));
    GUITHREADINFO info{};
    info.cbSize = sizeof(info);
    if (!owner || owner != GetAncestor(GetForegroundWindow(), GA_ROOT) ||
        !GetGUIThreadInfo(GetWindowThreadProcessId(owner, nullptr), &info) ||
        info.hwndFocus != control) {
        return;
    }
    const bool scintilla = (ev.flags & WINE_ACCESS_TEXT_SCINTILLA) != 0;
    const bool readOnly = scintilla ? ((ev.flags & WINE_ACCESS_TEXT_READONLY) != 0)
                                    : ((GetWindowLongPtrW(control, GWL_STYLE) & ES_READONLY) != 0);
    if (!scintilla && (GetWindowLongPtrW(control, GWL_STYLE) & ES_PASSWORD) &&
        ev.kind != WINE_ACCESS_TEXT_PASSWORD) {
        return;
    }

    if (ev.kind == WINE_ACCESS_TEXT_PASSWORD) {
        wchar_t label[256] = {};
        find_control_label(control, label, 256);
        ControlDesc c;
        c.name = to_utf8(label);
        c.role = "edit";
        c.description = "password";
        send_control_event("focus", c);
        return;
    }

    std::string text = to_utf8(ev.text);
    if (ev.kind == WINE_ACCESS_TEXT_FOCUS) {
        wchar_t label[256] = {};
        find_control_label(control, label, 256);
        ControlDesc c;
        c.name = to_utf8(label);
        c.role = readOnly ? "read only edit" : "edit";
        c.value = text.empty() ? "blank" : text;
        send_control_event("focus", c);
        return;
    }

    if (text == " ") text = "space";
    else if (text == "\t") text = "tab";
    else if (text == "\r" || text == "\n" || text == "\r\n") text = "new line";
    else if (text.empty()) text = "blank";

    if (ev.kind == WINE_ACCESS_TEXT_SELECTED) text += " selected";
    else if (ev.kind == WINE_ACCESS_TEXT_UNSELECTED) text += " unselected";
    else if (ev.kind == WINE_ACCESS_TEXT_DELETED) text += " deleted";

    send_speak("edit", text, true);
}

void handle_notification_event(const WineAccessNotificationEvent &ev) {
    DWORD fgPid = 0;
    GetWindowThreadProcessId(GetForegroundWindow(), &fgPid);
    if (fgPid != 0 && ev.process != fgPid) return;
    // NotificationProcessing_ImportantAll (0) and ImportantMostRecent (1) interrupt speech.
    const bool important = (ev.processing == 0 || ev.processing == 1);
    std::string text = to_utf8(ev.text);
    if (text.empty()) {
        if (important) send_cancel("uia");
        return;
    }
    send_speak("uia", text, important);
}

std::string bootstrapper_checkbox_state(UINT state) {
    if (state == 1) return "checked";        // ToggleState_On
    if (state == 2) return "half checked";   // ToggleState_Indeterminate
    return "not checked";
}

void poll_bootstrapper(HWND fg, HWND focus) {
    HWND bootstrapper = (fg && focus == fg && is_bootstrapper_window(fg)) ? fg : nullptr;
    g_bootstrapperReader.observe(bootstrapper);
    if (bootstrapper != g_lastBootstrapperWindow) {
        g_bootstrapperState = {};
        g_lastBootstrapperWindow = bootstrapper;
        g_lastBootstrapperIdentity.clear();
        g_lastBootstrapperName.clear();
        g_lastBootstrapperValue.clear();
        g_lastBootstrapperStates.clear();
    }
    if (!bootstrapper) return;

    // Ask the hook in the wizard's UI thread to copy the focused checkbox
    // state, once it has attached to this reader. One request at a time.
    if (GetPropW(bootstrapper, BOOTSTRAPPER_STATE_READY) == reinterpret_cast<HANDLE>(g_bridgeWindow) &&
        !GetPropW(bootstrapper, BOOTSTRAPPER_STATE_PENDING) &&
        SetPropW(bootstrapper, BOOTSTRAPPER_STATE_PENDING, reinterpret_cast<HANDLE>(1))) {
        if (!PostMessageW(bootstrapper, RegisterWindowMessageW(BOOTSTRAPPER_STATE_MESSAGE), 0, 0)) {
            RemovePropW(bootstrapper, BOOTSTRAPPER_STATE_PENDING);
        }
    }

    BootstrapperControl result;
    if (!g_bootstrapperReader.take(result) || !result.available || result.window != bootstrapper ||
        GetTickCount64() > result.deadline + 1000) {
        return;
    }
    DWORD pid = 0;
    const DWORD tid = GetWindowThreadProcessId(bootstrapper, &pid);
    if (tid != result.thread || pid != result.process) return;

    std::string states = result.states;
    if (result.role == "check box" &&
        g_bootstrapperState.owner == static_cast<ULONGLONG>(reinterpret_cast<UINT_PTR>(bootstrapper)) &&
        GetTickCount64() - g_bootstrapperState.tick < 2000 &&
        to_utf8(g_bootstrapperState.name) == result.name &&
        states.find("checked") == std::string::npos) {
        if (!states.empty()) states += ", ";
        states += bootstrapper_checkbox_state(g_bootstrapperState.state);
        if ((g_bootstrapperState.flags & WINE_ACCESS_BOOTSTRAPPER_DISABLED) &&
            states.find("unavailable") == std::string::npos) {
            states += ", unavailable";
        }
    }

    ControlDesc c;
    const char *type = "focus";
    if (result.identity != g_lastBootstrapperIdentity || result.name != g_lastBootstrapperName) {
        c.name = result.name;
        c.role = result.role;
        c.value = result.value;
        c.states = states;
    } else if (result.value != g_lastBootstrapperValue) {
        type = "value";
        c.value = result.value;
    } else if (states != g_lastBootstrapperStates) {
        type = "state";
        c.states = states;
    } else {
        return;
    }
    g_lastBootstrapperIdentity = result.identity;
    g_lastBootstrapperName = result.name;
    g_lastBootstrapperValue = result.value;
    g_lastBootstrapperStates = states;
    send_control_event(type, c);
}

void poll_foreground_controls() {
    GUITHREADINFO info{};
    info.cbSize = sizeof(info);
    HWND fg = GetForegroundWindow();
    if (!fg || !GetGUIThreadInfo(GetWindowThreadProcessId(fg, nullptr), &info) ||
        (info.flags & GUI_INMENUMODE) || !info.hwndFocus) {
        poll_bootstrapper(nullptr, nullptr);
        return;
    }
    poll_bootstrapper(fg, info.hwndFocus);
    HWND focus = info.hwndFocus;
    wchar_t cls[64] = {};
    if (!GetClassNameW(focus, cls, 64)) return;

    if (wine_access_class_matches(cls, L"ListBox") || wine_access_class_matches(cls, L"ComboLBox")) {
        DWORD_PTR sel = static_cast<DWORD_PTR>(-1);
        if (SendMessageTimeoutW(focus, LB_GETCURSEL, 0, 0, SMTO_ABORTIFHUNG, 100, &sel)) {
            if (focus != g_lastListBox || static_cast<int>(sel) != g_lastListBoxIdx) {
                present_focus_window(focus, "selection");
            }
        }
    } else if (wine_access_class_matches(cls, L"ComboBox") || wine_access_class_matches(cls, L"ComboBoxEx32")) {
        wchar_t text[512] = {};
        get_control_text(focus, text, 512);
        std::string cur = to_utf8(text);
        if (focus != g_lastCombo || cur != g_lastComboVal) {
            present_focus_window(focus, "value");
        }
    }
}

void CALLBACK win_event_proc(HWINEVENTHOOK, DWORD event, HWND hwnd, LONG idObject, LONG, DWORD, DWORD) {
    if (!hwnd || idObject != OBJID_CLIENT) return;
    switch (event) {
        case EVENT_OBJECT_FOCUS:
            present_focus_window(hwnd, "focus");
            break;
        case EVENT_OBJECT_SELECTION:
            present_focus_window(hwnd, "selection");
            break;
        case EVENT_OBJECT_VALUECHANGE:
            present_focus_window(hwnd, "value");
            break;
        case EVENT_SYSTEM_FOREGROUND: {
            wchar_t title[256] = {};
            if (GetWindowTextW(hwnd, title, 256) > 0) {
                ControlDesc c;
                c.name = to_utf8(title);
                c.role = "window";
                send_control_event("focus", c);
            }
            break;
        }
        default:
            break;
    }
}

LRESULT CALLBACK bridge_wnd_proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    if (msg == WM_COPYDATA && lp != 0) {
        const auto *data = reinterpret_cast<const COPYDATASTRUCT *>(lp);
        if (data->dwData == WINE_ACCESS_NOTIFICATION_TAG &&
            data->cbData == sizeof(WineAccessNotificationEvent) &&
            data->lpData && g_notificationEvents.size() < 32) {
            auto ev = *static_cast<const WineAccessNotificationEvent *>(data->lpData);
            ev.text[ARRAYSIZE(ev.text) - 1] = L'\0';
            g_notificationEvents.push_back(ev);
            PostMessageW(hwnd, WINE_ACCESS_MENU_MESSAGE + 2, 0, 0);
            return TRUE;
        }
        if (data->dwData == WINE_ACCESS_MENU_TAG &&
            data->cbData == sizeof(WineAccessMenuEvent) &&
            data->lpData && g_menuEvents.size() < 32) {
            auto ev = *static_cast<const WineAccessMenuEvent *>(data->lpData);
            ev.name[ARRAYSIZE(ev.name) - 1] = L'\0';
            ev.shortcut[ARRAYSIZE(ev.shortcut) - 1] = L'\0';
            ev.title[ARRAYSIZE(ev.title) - 1] = L'\0';
            g_menuEvents.push_back(ev);
            PostMessageW(hwnd, WINE_ACCESS_MENU_MESSAGE, 0, 0);
            return TRUE;
        }
        if (data->dwData == WINE_ACCESS_BOOTSTRAPPER_TAG &&
            data->cbData == sizeof(WineAccessBootstrapperState) && data->lpData) {
            auto ev = *static_cast<const WineAccessBootstrapperState *>(data->lpData);
            ev.name[ARRAYSIZE(ev.name) - 1] = L'\0';
            HWND owner = reinterpret_cast<HWND>(static_cast<UINT_PTR>(ev.owner));
            // Only the wizard the reader is watching; the hook sends from its UI thread.
            if (owner && owner == g_lastBootstrapperWindow && ev.state <= 2) {
                ev.tick = GetTickCount64();
                g_bootstrapperState = ev;
            }
            return TRUE;
        }
        if (data->dwData == WINE_ACCESS_TEXT_TAG &&
            data->cbData == sizeof(WineAccessTextEvent) &&
            data->lpData && g_textEvents.size() < 64) {
            auto ev = *static_cast<const WineAccessTextEvent *>(data->lpData);
            ev.text[ARRAYSIZE(ev.text) - 1] = L'\0';
            ev.title[ARRAYSIZE(ev.title) - 1] = L'\0';
            g_textEvents.push_back(ev);
            PostMessageW(hwnd, WINE_ACCESS_MENU_MESSAGE + 1, 0, 0);
            return TRUE;
        }
        return FALSE;
    }
    if (msg == WINE_ACCESS_MENU_MESSAGE) {
        while (!g_menuEvents.empty()) {
            auto ev = g_menuEvents.front();
            g_menuEvents.pop_front();
            handle_menu_event(ev);
        }
        return 0;
    }
    if (msg == WINE_ACCESS_MENU_MESSAGE + 1) {
        while (!g_textEvents.empty()) {
            auto ev = g_textEvents.front();
            g_textEvents.pop_front();
            handle_text_event(ev);
        }
        return 0;
    }
    if (msg == WINE_ACCESS_MENU_MESSAGE + 2) {
        while (!g_notificationEvents.empty()) {
            auto ev = g_notificationEvents.front();
            g_notificationEvents.pop_front();
            handle_notification_event(ev);
        }
        return 0;
    }
    return DefWindowProcW(hwnd, msg, wp, lp);
}

// Built-in exclusions plus any --exclude-hook-program <name.exe> arguments.
// The 32-bit hook host reads the same list from the environment it inherits.
bool configure_hook_exclusions() {
    for (const wchar_t *name : DEFAULT_HOOK_EXCLUSIONS) {
        wine_access_hook_exclusions_add(&g_exclusions, name);
    }
    int argc = 0;
    LPWSTR *argv = CommandLineToArgvW(GetCommandLineW(), &argc);
    bool valid = true;
    for (int index = 1; argv && index < argc; ++index) {
        if (lstrcmpW(argv[index], L"--exclude-hook-program") != 0) continue;
        if (++index >= argc || !wine_access_hook_exclusions_add(&g_exclusions, argv[index])) {
            valid = false;
            break;
        }
    }
    if (argv) LocalFree(argv);
    if (!valid) return false;

    std::wstring joined;
    for (int index = 0; index < g_exclusions.count; ++index) {
        if (!joined.empty()) joined += L'\n';
        joined += g_exclusions.names[index];
    }
    SetEnvironmentVariableW(L"WINE_ACCESS_EXCLUDE_HOOK_PROGRAMS", joined.empty() ? nullptr : joined.c_str());
    return true;
}

void spawn_host32(HWND bridge) {
    wchar_t dir[4096] = {};
    DWORD n = GetModuleFileNameW(nullptr, dir, 4096);
    if (n == 0 || n >= 4096) return;
    wchar_t *slash = wcsrchr(dir, L'\\');
    if (!slash) slash = wcsrchr(dir, L'/');
    if (!slash) return;
    lstrcpyW(slash + 1, L"wine-access-menu-host32.exe");

    wchar_t cmd[4200] = {};
    std::swprintf(cmd, 4200, L"\"%ls\" %lu %llu", dir,
                  static_cast<unsigned long>(GetCurrentProcessId()),
                  static_cast<unsigned long long>(reinterpret_cast<uintptr_t>(bridge)));
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi{};
    if (CreateProcessW(dir, cmd, nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi)) {
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
    }
}

}  // namespace

int WINAPI WinMain(HINSTANCE instance, HINSTANCE, LPSTR, int) {
    HANDLE mutex = CreateMutexW(nullptr, TRUE, L"Local\\VoxDeckWineAccessHelper");
    if (!mutex || GetLastError() == ERROR_ALREADY_EXISTS) {
        if (mutex) CloseHandle(mutex);
        return 0;
    }

    if (!configure_hook_exclusions()) {
        CloseHandle(mutex);
        return 1;
    }

    InitializeCriticalSection(&g_netLock);
    WSADATA wsa{};
    WSAStartup(MAKEWORD(2, 2), &wsa);
    load_bridge_config();

    WNDCLASSW wc{};
    wc.lpfnWndProc = bridge_wnd_proc;
    wc.hInstance = instance;
    wc.lpszClassName = WINE_ACCESS_MENU_CLASS;
    RegisterClassW(&wc);

    g_bridgeWindow = CreateWindowExW(0, WINE_ACCESS_MENU_CLASS, L"VoxDeckWineAccess",
                                     0, 0, 0, 0, 0, nullptr, nullptr, instance, nullptr);
    if (!g_bridgeWindow) {
        WSACleanup();
        DeleteCriticalSection(&g_netLock);
        CloseHandle(mutex);
        return 1;
    }

    wchar_t dllPath[4096] = {};
    DWORD len = GetModuleFileNameW(nullptr, dllPath, 4096);
    wchar_t *slash = (len > 0 && len < 4096) ? wcsrchr(dllPath, L'\\') : nullptr;
    if (!slash && len > 0 && len < 4096) slash = wcsrchr(dllPath, L'/');
    HMODULE hookMod = nullptr;
    if (slash) {
        lstrcpyW(slash + 1, L"wine-access-menu.dll");
        hookMod = LoadLibraryW(dllPath);
    }
    HOOKPROC menuCb = hookMod ? reinterpret_cast<HOOKPROC>(GetProcAddress(hookMod, "WineAccessMenuHook")) : nullptr;
    HOOKPROC inputCb = hookMod ? reinterpret_cast<HOOKPROC>(GetProcAddress(hookMod, "WineAccessInputHook")) : nullptr;
    WineAccessForegroundHooks hooks{hookMod, menuCb, inputCb, nullptr, nullptr, 0, &g_exclusions};

    g_bootstrapperReader.start();
    spawn_host32(g_bridgeWindow);

    HWINEVENTHOOK evFocus = SetWinEventHook(EVENT_OBJECT_FOCUS, EVENT_OBJECT_FOCUS, nullptr,
                                            win_event_proc, 0, 0, WINEVENT_OUTOFCONTEXT | WINEVENT_SKIPOWNPROCESS);
    HWINEVENTHOOK evSel = SetWinEventHook(EVENT_OBJECT_SELECTION, EVENT_OBJECT_SELECTION, nullptr,
                                          win_event_proc, 0, 0, WINEVENT_OUTOFCONTEXT | WINEVENT_SKIPOWNPROCESS);
    HWINEVENTHOOK evVal = SetWinEventHook(EVENT_OBJECT_VALUECHANGE, EVENT_OBJECT_VALUECHANGE, nullptr,
                                          win_event_proc, 0, 0, WINEVENT_OUTOFCONTEXT | WINEVENT_SKIPOWNPROCESS);
    HWINEVENTHOOK evFg = SetWinEventHook(EVENT_SYSTEM_FOREGROUND, EVENT_SYSTEM_FOREGROUND, nullptr,
                                         win_event_proc, 0, 0, WINEVENT_OUTOFCONTEXT | WINEVENT_SKIPOWNPROCESS);

    SetTimer(g_bridgeWindow, POLL_TIMER_ID, POLL_INTERVAL_MS, nullptr);

    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        if (msg.message == WM_TIMER && msg.wParam == POLL_TIMER_ID) {
            wine_access_update_hooks(&hooks, FALSE);
            poll_foreground_controls();
        }
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }

    KillTimer(g_bridgeWindow, POLL_TIMER_ID);
    if (evFocus) UnhookWinEvent(evFocus);
    if (evSel) UnhookWinEvent(evSel);
    if (evVal) UnhookWinEvent(evVal);
    if (evFg) UnhookWinEvent(evFg);
    wine_access_release_hooks(&hooks);
    g_bootstrapperReader.stop();
    if (hookMod) FreeLibrary(hookMod);
    DestroyWindow(g_bridgeWindow);
    EnterCriticalSection(&g_netLock);
    close_socket_locked();
    LeaveCriticalSection(&g_netLock);
    WSACleanup();
    DeleteCriticalSection(&g_netLock);
    CloseHandle(mutex);
    return 0;
}
