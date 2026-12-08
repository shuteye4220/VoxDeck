/*
 * VoxDeck Windows PE SAPI 5 COM Speech Bridge (32-bit & 64-bit sapi.dll)
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Drop-in COM implementation of CLSID_SpVoice (ISpVoice + IDispatch), a silent
 * CLSID_SpMemoryStream for games that render speech into memory before playing it, and
 * minimal SpObjectToken/Category enumerators that forwards SAPI 5 speech calls over
 * localhost TCP JSON-lines (127.0.0.1:VOXDECK_SPEECH_PORT) to VoxDeck's
 * Android Speech Bridge -> SandFly / BackTalk / Android TextToSpeech.
 */

#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <objbase.h>
#include <oaidl.h>
#include <oleauto.h>
#include <unknwn.h>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cmath>
#include <cstdarg>
#include <new>
#include <string>
#include <vector>

namespace {

constexpr int DEFAULT_PORT = 3458;
constexpr DWORD SOCKET_TIMEOUT_MS = 250;

// SAPI 5 CLSIDs and IIDs
// CLSID_SpVoice: {96749377-3391-11D2-9EE3-00C04F797396}
static const GUID CLSID_SpVoice_Local =
    {0x96749377, 0x3391, 0x11D2, {0x9E, 0xE3, 0x00, 0xC0, 0x4F, 0x79, 0x73, 0x96}};
// IID_ISpVoice: {6C44DF74-72B9-4992-A1EC-EF996E0422D4}
static const GUID IID_ISpVoice_Local =
    {0x6C44DF74, 0x72B9, 0x4992, {0xA1, 0xEC, 0xEF, 0x99, 0x6E, 0x04, 0x22, 0xD4}};
// IID_ISpEventSource: {BE7A9CCE-5F9E-11D2-960F-00C04F8EE628}
static const GUID IID_ISpEventSource_Local =
    {0xBE7A9CCE, 0x5F9E, 0x11D2, {0x96, 0x0F, 0x00, 0xC0, 0x4F, 0x8E, 0xE6, 0x28}};
// IID_ISpNotifySource: {5EFF4AEF-8487-11D2-961C-00C04F8EE628}
static const GUID IID_ISpNotifySource_Local =
    {0x5EFF4AEF, 0x8487, 0x11D2, {0x96, 0x1C, 0x00, 0xC0, 0x4F, 0x8E, 0xE6, 0x28}};
// IID_ISpeechVoice (Dispatch): {269316D8-57BD-11D2-9EEE-00C04F797396}
static const GUID IID_ISpeechVoice_Local =
    {0x269316D8, 0x57BD, 0x11D2, {0x9E, 0xEE, 0x00, 0xC0, 0x4F, 0x79, 0x73, 0x96}};

// CLSID_SpMemoryStream: {5FB7EF7D-DFF4-468A-B6B7-2FCBD188F994}
static const GUID CLSID_SpMemoryStream_Local =
    {0x5FB7EF7D, 0xDFF4, 0x468A, {0xB6, 0xB7, 0x2F, 0xCB, 0xD1, 0x88, 0xF9, 0x94}};
// IID_ISpeechBaseStream: {6450336F-7D49-4CED-8097-49D6DEE37294}
static const GUID IID_ISpeechBaseStream_Local =
    {0x6450336F, 0x7D49, 0x4CED, {0x80, 0x97, 0x49, 0xD6, 0xDE, 0xE3, 0x72, 0x94}};
// IID_ISpeechMemoryStream: {EEB14B68-808B-4ABE-A5EA-B51DA7588008}
static const GUID IID_ISpeechMemoryStream_Local =
    {0xEEB14B68, 0x808B, 0x4ABE, {0xA5, 0xEA, 0xB5, 0x1D, 0xA7, 0x58, 0x80, 0x08}};
// IID_ISpeechAudioFormat: {E6E9C590-3E18-40E3-8299-061F98BDE7C7}
static const GUID IID_ISpeechAudioFormat_Local =
    {0xE6E9C590, 0x3E18, 0x40E3, {0x82, 0x99, 0x06, 0x1F, 0x98, 0xBD, 0xE7, 0xC7}};

// SAPI speak flags
constexpr DWORD SPF_PURGEBEFORESPEAK = (1u << 1);
constexpr DWORD SPF_IS_XML = (1u << 3);

// ISpeechVoice DISPIDs, as in SAPI's type library (sapiaut.idl). Callers built against that type
// library use these numbers directly, without asking GetIDsOfNames.
constexpr DISPID DISPID_SVStatus = 1;
constexpr DISPID DISPID_SVVoice = 2;
constexpr DISPID DISPID_SVAudioOutput = 3;
constexpr DISPID DISPID_SVAudioOutputStream = 4;
constexpr DISPID DISPID_SVRate = 5;
constexpr DISPID DISPID_SVVolume = 6;
constexpr DISPID DISPID_SVAllowFormatChanges = 7;
constexpr DISPID DISPID_SVEventInterests = 8;
constexpr DISPID DISPID_SVPriority = 9;
constexpr DISPID DISPID_SVAlertBoundary = 10;
constexpr DISPID DISPID_SVSyncSpeakTimeout = 11;
constexpr DISPID DISPID_SVSpeak = 12;
constexpr DISPID DISPID_SVSpeakStream = 13;
constexpr DISPID DISPID_SVPause = 14;
constexpr DISPID DISPID_SVResume = 15;
constexpr DISPID DISPID_SVSkip = 16;
constexpr DISPID DISPID_SVGetVoices = 17;
constexpr DISPID DISPID_SVGetAudioOutputs = 18;
constexpr DISPID DISPID_SVWaitUntilDone = 19;
constexpr DISPID DISPID_SVSpeakCompleteEvent = 20;
constexpr DISPID DISPID_SVIsUISupported = 21;
constexpr DISPID DISPID_SVDisplayUI = 22;
// Members VoxDeck doesn't model. Accepting them (instead of failing the whole script call) lets
// games that set up voices, audio formats or output streams carry on to Speak.
constexpr DISPID DISPID_VoxDeckIgnored = 1999;

struct DispName { const wchar_t *name; DISPID id; };
constexpr DispName kVoiceNames[] = {
    {L"Status", DISPID_SVStatus}, {L"Voice", DISPID_SVVoice}, {L"AudioOutput", DISPID_SVAudioOutput},
    {L"AudioOutputStream", DISPID_SVAudioOutputStream}, {L"Rate", DISPID_SVRate}, {L"Volume", DISPID_SVVolume},
    {L"AllowAudioOutputFormatChangesOnNextSet", DISPID_SVAllowFormatChanges},
    {L"EventInterests", DISPID_SVEventInterests}, {L"Priority", DISPID_SVPriority},
    {L"AlertBoundary", DISPID_SVAlertBoundary}, {L"SynchronousSpeakTimeout", DISPID_SVSyncSpeakTimeout},
    {L"Speak", DISPID_SVSpeak}, {L"SpeakStream", DISPID_SVSpeakStream}, {L"Pause", DISPID_SVPause},
    {L"Resume", DISPID_SVResume}, {L"Skip", DISPID_SVSkip}, {L"GetVoices", DISPID_SVGetVoices},
    {L"GetAudioOutputs", DISPID_SVGetAudioOutputs}, {L"WaitUntilDone", DISPID_SVWaitUntilDone},
    {L"SpeakCompleteEvent", DISPID_SVSpeakCompleteEvent}, {L"IsUISupported", DISPID_SVIsUISupported},
    {L"DisplayUI", DISPID_SVDisplayUI},
};

// Stand-in voice token / token list / voice status (late-bound only)
constexpr DISPID DISPID_VICount = 1;
constexpr DISPID DISPID_VIItem = 2;
constexpr DISPID DISPID_VIGetDescription = 3;
constexpr DISPID DISPID_VIId = 4;
constexpr DISPID DISPID_VIGetAttribute = 5;
constexpr DISPID DISPID_VIRunningState = 6;
constexpr DISPID DISPID_VIStreamNumber = 7;
constexpr DispName kInfoNames[] = {
    {L"Count", DISPID_VICount}, {L"Item", DISPID_VIItem}, {L"GetDescription", DISPID_VIGetDescription},
    {L"Id", DISPID_VIId}, {L"GetAttribute", DISPID_VIGetAttribute}, {L"RunningState", DISPID_VIRunningState},
    {L"CurrentStreamNumber", DISPID_VIStreamNumber}, {L"LastStreamNumberQueued", DISPID_VIStreamNumber},
    {L"_NewEnum", DISPID_NEWENUM},
};

// ISpeechBaseStream / ISpeechMemoryStream / ISpeechAudioFormat DISPIDs
constexpr DISPID DISPID_SBSFormat = 1;
constexpr DISPID DISPID_SBSRead = 2;
constexpr DISPID DISPID_SBSWrite = 3;
constexpr DISPID DISPID_SBSSeek = 4;
constexpr DISPID DISPID_SMSSetData = 100;
constexpr DISPID DISPID_SMSGetData = 101;
constexpr DISPID DISPID_SAFType = 1;
constexpr DISPID DISPID_SAFGuid = 2;
constexpr DISPID DISPID_SAFGetWaveFormatEx = 3;
constexpr DISPID DISPID_SAFSetWaveFormatEx = 4;

CRITICAL_SECTION g_lock;
BOOL g_lockInit = FALSE;
BOOL g_wsaInit = FALSE;
SOCKET g_sock = INVALID_SOCKET;
int g_port = DEFAULT_PORT;
char g_token[128] = {};
LONG g_moduleRefs = 0;

void load_config() {
    char buf[128] = {};
    DWORD n = GetEnvironmentVariableA("VOXDECK_SPEECH_PORT", buf, sizeof(buf));
    if (n > 0 && n < sizeof(buf)) {
        int p = std::atoi(buf);
        if (p > 0 && p <= 65535) g_port = p;
    }
    n = GetEnvironmentVariableA("VOXDECK_SPEECH_TOKEN", g_token, sizeof(g_token));
    if (n == 0 || n >= sizeof(g_token)) g_token[0] = '\0';
}

// Diagnostics for the Wine log (channel "debugstr"). Capped so a chatty game can't flood the log.
LONG g_traceBudget = 800;
void trace(const char *fmt, ...) {
    if (InterlockedDecrement(&g_traceBudget) < 0) return;
    char buf[400];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    OutputDebugStringA(buf);
}

/** Logs an interface request that isn't plain IUnknown/IDispatch, so the log shows how a game talks to SAPI. */
void trace_iid(const char *who, REFIID riid, HRESULT hr) {
    if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_IDispatch)) return;
    trace("voxdeck-sapi: %s asked for interface {%08lX-%04X-%04X-%02X%02X-%02X%02X%02X%02X%02X%02X}: %s\n",
          who, static_cast<unsigned long>(riid.Data1), riid.Data2, riid.Data3,
          riid.Data4[0], riid.Data4[1], riid.Data4[2], riid.Data4[3], riid.Data4[4], riid.Data4[5],
          riid.Data4[6], riid.Data4[7], SUCCEEDED(hr) ? "given" : "not supported");
}

void close_socket_locked() {
    if (g_sock != INVALID_SOCKET) {
        closesocket(g_sock);
        g_sock = INVALID_SOCKET;
    }
}

bool ensure_connected_locked() {
    if (!g_wsaInit) {
        WSADATA wsa{};
        if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) {
            trace("voxdeck-sapi: WSAStartup failed\n");
            return false;
        }
        g_wsaInit = TRUE;
        load_config();
    }
    if (g_sock != INVALID_SOCKET) return true;

    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) {
        trace("voxdeck-sapi: socket() failed (error %d)\n", WSAGetLastError());
        return false;
    }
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
        trace("voxdeck-sapi: cannot reach VoxDeck speech on port %d (error %d, token %s)\n",
              g_port, WSAGetLastError(), g_token[0] ? "set" : "missing");
        closesocket(s);
        return false;
    }
    trace("voxdeck-sapi: connected to VoxDeck speech on port %d\n", g_port);
    g_sock = s;
    return true;
}

void send_line(const std::string &line) {
    if (!g_lockInit) {
        trace("voxdeck-sapi: not initialised, speech dropped\n");
        return;
    }
    EnterCriticalSection(&g_lock);
    for (int attempt = 0; attempt < 2; ++attempt) {
        if (!ensure_connected_locked()) break;
        const char *p = line.c_str();
        int rem = static_cast<int>(line.size());
        bool ok = true;
        while (rem > 0) {
            int sent = send(g_sock, p, rem, 0);
            if (sent <= 0) {
                trace("voxdeck-sapi: send failed (error %d)\n", WSAGetLastError());
                ok = false;
                break;
            }
            p += sent;
            rem -= sent;
        }
        if (ok) break;
        close_socket_locked();
    }
    LeaveCriticalSection(&g_lock);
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

/** COM name lookup shared by the stand-ins; unknown names map to DISPID_VoxDeckIgnored. */
template <size_t N>
HRESULT lookup_names(const char *who, const DispName (&table)[N], LPOLESTR *names, UINT count, DISPID *ids) {
    if (!names || !ids || count == 0) return E_INVALIDARG;
    for (UINT i = 0; i < count; ++i) ids[i] = DISPID_UNKNOWN;
    ids[0] = DISPID_VoxDeckIgnored;
    for (const DispName &entry : table) {
        if (lstrcmpiW(names[0], entry.name) == 0) { ids[0] = entry.id; break; }
    }
    trace("voxdeck-sapi: %s.%s%s\n", who, to_utf8(names[0]).c_str(),
          ids[0] == DISPID_VoxDeckIgnored ? " (ignored)" : "");
    return S_OK;
}

/** Positional argument `index` (0 = first) of an IDispatch call, or null when it wasn't passed. */
VARIANT *dispatch_arg(DISPPARAMS *p, UINT index) {
    if (!p || !p->rgvarg || p->cNamedArgs > p->cArgs) return nullptr;
    const UINT positional = p->cArgs - p->cNamedArgs;
    if (index >= positional) return nullptr;
    VARIANT *v = &p->rgvarg[p->cArgs - 1 - index];
    if (v->vt == VT_ERROR && v->scode == DISP_E_PARAMNOTFOUND) return nullptr; // omitted optional
    return v;
}

/** The value of a property put (always rgvarg[0]). */
VARIANT *put_value(DISPPARAMS *p) {
    return (p && p->rgvarg && p->cArgs >= 1) ? &p->rgvarg[0] : nullptr;
}

/** Any number-like argument (VT_I2, VT_R8, by-reference, in a VARIANT, a numeric string) as a long. */
bool arg_long(VARIANT *in, long &out) {
    if (!in) return false;
    VARIANT v;
    VariantInit(&v);
    if (FAILED(VariantChangeType(&v, in, 0, VT_I4))) return false;
    out = v.lVal;
    return true;
}

/** Any argument as text. `out` must be released with VariantClear. */
bool arg_text(VARIANT *in, VARIANT &out) {
    VariantInit(&out);
    if (!in) return false;
    return SUCCEEDED(VariantChangeType(&out, in, 0, VT_BSTR)) && out.vt == VT_BSTR;
}

/** An object argument (by value or by reference), AddRef'd, or null. */
IUnknown *arg_object(VARIANT *in) {
    if (!in) return nullptr;
    VARIANT v;
    VariantInit(&v);
    if (FAILED(VariantCopyInd(&v, in))) return nullptr;
    IUnknown *obj = nullptr;
    if ((v.vt == VT_DISPATCH || v.vt == VT_UNKNOWN) && v.punkVal) {
        obj = v.punkVal;
        obj->AddRef();
    }
    VariantClear(&v);
    return obj;
}

void set_long(VARIANT *res, long value) {
    if (res) { res->vt = VT_I4; res->lVal = value; }
}
void set_bool(VARIANT *res, bool value) {
    if (res) { res->vt = VT_BOOL; res->boolVal = value ? VARIANT_TRUE : VARIANT_FALSE; }
}
void set_text(VARIANT *res, const wchar_t *value) {
    if (!res) return;
    res->bstrVal = SysAllocString(value);
    res->vt = res->bstrVal ? VT_BSTR : VT_EMPTY;
}

/**
 * True for warm-up text a game renders only to measure or slice, never to say: the alphabet or
 * digits in order, forwards or backwards ("a b c d ...", "zyxw...", "0 1 2 ... 9"). Real game text
 * almost never holds 8 letters or 10 digits in sequence.
 */
bool looks_like_calibration(const wchar_t *text) {
    if (!text) return false;
    int run = 1, step = 0;
    wchar_t prev = 0;
    for (const wchar_t *p = text; *p; ++p) {
        wchar_t c = *p;
        if (c >= L'A' && c <= L'Z') c = static_cast<wchar_t>(c - L'A' + L'a');
        const bool letter = c >= L'a' && c <= L'z', digit = c >= L'0' && c <= L'9';
        if (!letter && !digit) continue; // separators don't break a run
        const bool sameClass = prev && ((letter && prev >= L'a' && prev <= L'z') || (digit && prev >= L'0' && prev <= L'9'));
        const int d = sameClass ? static_cast<int>(c) - static_cast<int>(prev) : 0;
        if ((d == 1 || d == -1) && (step == 0 || d == step)) {
            ++run;
            step = d;
        } else if (d == 1 || d == -1) {
            run = 2; // direction changed: "...x y z y x..." starts a new run
            step = d;
        } else {
            run = 1;
            step = 0;
        }
        if ((letter && run >= 8) || (digit && run >= 10)) return true;
        prev = c;
    }
    return false;
}

void bridge_speak(const wchar_t *wtext, DWORD flags, long sapiRate, unsigned short sapiVol) {
    const bool purge = (flags & SPF_PURGEBEFORESPEAK) != 0;
    const bool isXml = (flags & SPF_IS_XML) != 0;
    std::string text = to_utf8(wtext);
    trace("voxdeck-sapi: sending %u bytes of text (flags %lu)\n", static_cast<unsigned>(text.size()),
          static_cast<unsigned long>(flags));

    if (text.empty()) {
        if (purge) {
            std::string msg = "{\"op\":\"cancel\",\"source\":\"sapi\"";
            if (g_token[0] != '\0') msg += ",\"token\":\"" + json_escape(g_token) + "\"";
            msg += "}\n";
            send_line(msg);
        }
        return;
    }

    // Map SAPI rate (-10..+10) to multiplier (~0.4..2.5) and volume (0..100) to (0.0..1.0)
    double rateMult = std::pow(1.12, static_cast<double>(sapiRate));
    if (rateMult < 0.25) rateMult = 0.25;
    if (rateMult > 4.0) rateMult = 4.0;
    double volFloat = static_cast<double>(sapiVol) / 100.0;
    if (volFloat < 0.0) volFloat = 0.0;
    if (volFloat > 1.0) volFloat = 1.0;

    char numBuf[128];
    std::snprintf(numBuf, sizeof(numBuf), ",\"rate\":%.2f,\"volume\":%.2f", rateMult, volFloat);

    std::string msg = "{\"op\":\"";
    msg += isXml ? "ssml" : "speak";
    msg += "\",\"source\":\"sapi\"";
    if (g_token[0] != '\0') msg += ",\"token\":\"" + json_escape(g_token) + "\"";
    msg += ",\"interrupt\":";
    msg += purge ? "true" : "false";
    msg += numBuf;
    msg += ",\"text\":\"";
    msg += json_escape(text);
    msg += "\"}\n";
    send_line(msg);
}

// Binary-compatible ISpVoice vtable (inherits ISpEventSource -> ISpNotifySource -> IUnknown)
struct ISpVoiceBinary : public IUnknown {
    // ISpNotifySource (7 methods)
    virtual HRESULT STDMETHODCALLTYPE SetNotifySink(void *) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetNotifyWindowMessage(HWND, UINT, WPARAM, LPARAM) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetNotifyCallbackFunction(void *, WPARAM, LPARAM) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetNotifyCallbackInterface(void *, WPARAM, LPARAM) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetNotifyWin32Event() = 0;
    virtual HRESULT STDMETHODCALLTYPE WaitForNotifyEvent(DWORD) = 0;
    virtual HANDLE STDMETHODCALLTYPE GetNotifyEventHandle() = 0;
    // ISpEventSource (3 methods)
    virtual HRESULT STDMETHODCALLTYPE SetInterest(ULONGLONG, ULONGLONG) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetEvents(ULONG, void *, ULONG *) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetInfo(void *) = 0;
    // ISpVoice (27 methods)
    virtual HRESULT STDMETHODCALLTYPE SetOutput(IUnknown *, BOOL) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetOutputObjectToken(void **) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetOutputStream(void **) = 0;
    virtual HRESULT STDMETHODCALLTYPE Pause() = 0;
    virtual HRESULT STDMETHODCALLTYPE Resume() = 0;
    virtual HRESULT STDMETHODCALLTYPE SetVoice(void *) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetVoice(void **) = 0;
    virtual HRESULT STDMETHODCALLTYPE Speak(LPCWSTR, DWORD, ULONG *) = 0;
    virtual HRESULT STDMETHODCALLTYPE SpeakStream(void *, DWORD, ULONG *) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetStatus(void *, LPWSTR *) = 0;
    virtual HRESULT STDMETHODCALLTYPE Skip(LPCWSTR, long, ULONG *) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetPriority(int) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetPriority(int *) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetAlertBoundary(int) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetAlertBoundary(int *) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetRate(long) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetRate(long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetVolume(USHORT) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetVolume(USHORT *) = 0;
    virtual HRESULT STDMETHODCALLTYPE WaitUntilDone(ULONG) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetSyncSpeakTimeout(ULONG) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetSyncSpeakTimeout(ULONG *) = 0;
    virtual HANDLE STDMETHODCALLTYPE SpeakCompleteEvent() = 0;
    virtual HRESULT STDMETHODCALLTYPE IsUISupported(LPCWSTR, void *, ULONG, BOOL *) = 0;
    virtual HRESULT STDMETHODCALLTYPE DisplayUI(HWND, LPCWSTR, LPCWSTR, void *, ULONG) = 0;
};

// Binary-compatible ISpeechVoice: the automation (dual) interface, vtable order from sapiaut.idl.
// Names carry an sv_ prefix so they don't collide with ISpVoice's; only the order matters.
struct ISpeechVoiceBinary : public IDispatch {
    virtual HRESULT STDMETHODCALLTYPE sv_get_Status(IDispatch **) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_get_Voice(IDispatch **) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_putref_Voice(IDispatch *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_get_AudioOutput(IDispatch **) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_putref_AudioOutput(IDispatch *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_get_AudioOutputStream(IDispatch **) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_putref_AudioOutputStream(IDispatch *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_get_Rate(long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_put_Rate(long) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_get_Volume(long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_put_Volume(long) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_put_AllowFormatChanges(VARIANT_BOOL) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_get_AllowFormatChanges(VARIANT_BOOL *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_get_EventInterests(long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_put_EventInterests(long) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_put_Priority(long) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_get_Priority(long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_put_AlertBoundary(long) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_get_AlertBoundary(long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_put_SyncSpeakTimeout(long) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_get_SyncSpeakTimeout(long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_Speak(BSTR, long, long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_SpeakStream(IDispatch *, long, long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_Pause() = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_Resume() = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_Skip(BSTR, long, long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_GetVoices(BSTR, BSTR, IDispatch **) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_GetAudioOutputs(BSTR, BSTR, IDispatch **) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_WaitUntilDone(long, VARIANT_BOOL *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_SpeakCompleteEvent(long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_IsUISupported(BSTR, const VARIANT *, VARIANT_BOOL *) = 0;
    virtual HRESULT STDMETHODCALLTYPE sv_DisplayUI(long, BSTR, BSTR, const VARIANT *) = 0;
};

/** Late-bound stand-in for voice tokens, token lists and voice status. Defined further down. */
IDispatch *new_voice_info();
/** The stand-in for SAPI's default audio output (a stream with a Format). Defined further down. */
IUnknown *new_default_output();
/** If `output` is one of VoxDeck's memory streams, append stand-in audio for `text` to it. */
void render_into_output(IUnknown *output, const wchar_t *text, long sapiRate, bool silent);
/** True if `output` is a memory stream the game made (not the stand-in sound card). */
bool is_memory_output(IUnknown *output);
extern const GUID IID_VoxDeckStreamInternal;

class VoxDeckSpVoice final : public ISpVoiceBinary, public ISpeechVoiceBinary {
public:
    VoxDeckSpVoice() : m_ref(1), m_rate(0), m_volume(100), m_priority(0), m_timeout(10000), m_streamNum(0), m_outputStream(nullptr) {
        InterlockedIncrement(&g_moduleRefs);
        m_doneEvent = CreateEventW(nullptr, TRUE, TRUE, nullptr);
    }

    ~VoxDeckSpVoice() {
        if (m_doneEvent) CloseHandle(m_doneEvent);
        if (m_outputStream) m_outputStream->Release();
        InterlockedDecrement(&g_moduleRefs);
    }

    // IUnknown
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void **ppv) override {
        HRESULT hr = query_voice(riid, ppv);
        trace_iid("SpVoice", riid, hr);
        return hr;
    }
    HRESULT query_voice(REFIID riid, void **ppv) {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (IsEqualIID(riid, IID_IUnknown) ||
            IsEqualIID(riid, IID_ISpVoice_Local) ||
            IsEqualIID(riid, IID_ISpEventSource_Local) ||
            IsEqualIID(riid, IID_ISpNotifySource_Local)) {
            *ppv = static_cast<ISpVoiceBinary *>(this);
            AddRef();
            return S_OK;
        }
        if (IsEqualIID(riid, IID_IDispatch) || IsEqualIID(riid, IID_ISpeechVoice_Local)) {
            *ppv = static_cast<ISpeechVoiceBinary *>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    ULONG STDMETHODCALLTYPE AddRef() override {
        return static_cast<ULONG>(InterlockedIncrement(&m_ref));
    }

    ULONG STDMETHODCALLTYPE Release() override {
        ULONG r = static_cast<ULONG>(InterlockedDecrement(&m_ref));
        if (r == 0) delete this;
        return r;
    }

    // ISpNotifySource
    HRESULT STDMETHODCALLTYPE SetNotifySink(void *) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE SetNotifyWindowMessage(HWND, UINT, WPARAM, LPARAM) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE SetNotifyCallbackFunction(void *, WPARAM, LPARAM) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE SetNotifyCallbackInterface(void *, WPARAM, LPARAM) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE SetNotifyWin32Event() override { return S_OK; }
    HRESULT STDMETHODCALLTYPE WaitForNotifyEvent(DWORD) override { return S_OK; }
    HANDLE STDMETHODCALLTYPE GetNotifyEventHandle() override { return m_doneEvent; }

    // ISpEventSource
    HRESULT STDMETHODCALLTYPE SetInterest(ULONGLONG, ULONGLONG) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE GetEvents(ULONG, void *, ULONG *fetched) override {
        if (fetched) *fetched = 0;
        return S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE GetInfo(void *info) override {
        if (info) std::memset(info, 0, 24);
        return S_OK;
    }

    // ISpVoice
    HRESULT STDMETHODCALLTYPE SetOutput(IUnknown *, BOOL) override {
        trace("voxdeck-sapi: SpVoice SetOutput (early-bound)\n");
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetOutputObjectToken(void **pp) override {
        if (pp) *pp = nullptr;
        return S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE GetOutputStream(void **pp) override {
        if (pp) *pp = nullptr;
        return S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Pause() override { return S_OK; }
    HRESULT STDMETHODCALLTYPE Resume() override { return S_OK; }
    HRESULT STDMETHODCALLTYPE SetVoice(void *) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE GetVoice(void **pp) override {
        if (pp) *pp = nullptr;
        return S_FALSE;
    }

    HRESULT STDMETHODCALLTYPE Speak(LPCWSTR pwcs, DWORD dwFlags, ULONG *pulStreamNumber) override {
        trace("voxdeck-sapi: SpVoice Speak called\n");
        ULONG num = static_cast<ULONG>(InterlockedIncrement(&m_streamNum));
        if (pulStreamNumber) *pulStreamNumber = num;
        // A warm-up string rendered into memory is the game's own calibration: give it audio, but
        // don't read it aloud.
        // Its stand-in audio is pure silence of the right length, since games may play it back.
        const bool warmUp = m_outputStream && looks_like_calibration(pwcs) && is_memory_output(m_outputStream);
        if (warmUp) {
            trace("voxdeck-sapi: warm-up text rendered to memory as silence, not spoken\n");
        } else {
            bridge_speak(pwcs, dwFlags, m_rate, m_volume);
        }
        render_into_output(m_outputStream, pwcs, m_rate, warmUp);
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE SpeakStream(void *, DWORD, ULONG *pulStreamNumber) override {
        trace("voxdeck-sapi: SpVoice SpeakStream called (no text to send)\n");
        ULONG num = static_cast<ULONG>(InterlockedIncrement(&m_streamNum));
        if (pulStreamNumber) *pulStreamNumber = num;
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE GetStatus(void *pStatus, LPWSTR *ppszLastBookmark) override {
        if (pStatus) {
            std::memset(pStatus, 0, 52); // sizeof(SPVOICESTATUS)
            // dwRunningState = SPRS_DONE (1) at offset 12
            uint32_t *fields = reinterpret_cast<uint32_t *>(pStatus);
            fields[0] = static_cast<uint32_t>(m_streamNum);
            fields[3] = 1; // SPRS_DONE
        }
        if (ppszLastBookmark) *ppszLastBookmark = nullptr;
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE Skip(LPCWSTR, long, ULONG *pulNumSkipped) override {
        bridge_speak(nullptr, SPF_PURGEBEFORESPEAK, m_rate, m_volume);
        if (pulNumSkipped) *pulNumSkipped = 1;
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE SetPriority(int p) override { m_priority = p; return S_OK; }
    HRESULT STDMETHODCALLTYPE GetPriority(int *p) override { if (p) *p = m_priority; return S_OK; }
    HRESULT STDMETHODCALLTYPE SetAlertBoundary(int) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE GetAlertBoundary(int *p) override { if (p) *p = 0; return S_OK; }
    HRESULT STDMETHODCALLTYPE SetRate(long r) override {
        if (r < -10) r = -10;
        if (r > 10) r = 10;
        m_rate = r;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetRate(long *r) override { if (r) *r = m_rate; return S_OK; }
    HRESULT STDMETHODCALLTYPE SetVolume(USHORT v) override { m_volume = (v > 100) ? 100 : v; return S_OK; }
    HRESULT STDMETHODCALLTYPE GetVolume(USHORT *v) override { if (v) *v = m_volume; return S_OK; }
    HRESULT STDMETHODCALLTYPE WaitUntilDone(ULONG) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE SetSyncSpeakTimeout(ULONG t) override { m_timeout = t; return S_OK; }
    HRESULT STDMETHODCALLTYPE GetSyncSpeakTimeout(ULONG *t) override { if (t) *t = m_timeout; return S_OK; }
    HANDLE STDMETHODCALLTYPE SpeakCompleteEvent() override { return m_doneEvent; }
    HRESULT STDMETHODCALLTYPE IsUISupported(LPCWSTR, void *, ULONG, BOOL *sup) override {
        if (sup) *sup = FALSE;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE DisplayUI(HWND, LPCWSTR, LPCWSTR, void *, ULONG) override { return S_OK; }

    // ISpeechVoice, early-bound. Objects VoxDeck can't give a real vtable for return E_NOTIMPL
    // rather than an object the caller would crash on.
    HRESULT STDMETHODCALLTYPE sv_get_Status(IDispatch **o) override { if (o) *o = nullptr; return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE sv_get_Voice(IDispatch **o) override { if (o) *o = nullptr; return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE sv_putref_Voice(IDispatch *) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_get_AudioOutput(IDispatch **o) override { if (o) *o = nullptr; return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE sv_putref_AudioOutput(IDispatch *) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_get_AudioOutputStream(IDispatch **o) override {
        if (!o) return E_POINTER;
        *o = nullptr;
        ensure_output();
        if (m_outputStream) m_outputStream->QueryInterface(IID_IDispatch, reinterpret_cast<void **>(o));
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE sv_putref_AudioOutputStream(IDispatch *stream) override {
        // Games point output at a memory stream to play the audio themselves. VoxDeck sends the
        // text to the screen reader instead, so the stream is only kept for reads.
        if (stream) stream->AddRef();
        if (m_outputStream) m_outputStream->Release();
        m_outputStream = stream;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE sv_get_Rate(long *r) override { return GetRate(r); }
    HRESULT STDMETHODCALLTYPE sv_put_Rate(long r) override { return SetRate(r); }
    HRESULT STDMETHODCALLTYPE sv_get_Volume(long *v) override { if (v) *v = m_volume; return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_put_Volume(long v) override {
        return SetVolume(static_cast<USHORT>(v < 0 ? 0 : (v > 100 ? 100 : v)));
    }
    HRESULT STDMETHODCALLTYPE sv_put_AllowFormatChanges(VARIANT_BOOL) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_get_AllowFormatChanges(VARIANT_BOOL *a) override { if (a) *a = VARIANT_TRUE; return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_get_EventInterests(long *e) override { if (e) *e = m_eventInterests; return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_put_EventInterests(long e) override { m_eventInterests = e; return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_put_Priority(long p) override { m_priority = static_cast<int>(p); return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_get_Priority(long *p) override { if (p) *p = m_priority; return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_put_AlertBoundary(long b) override { m_alertBoundary = b; return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_get_AlertBoundary(long *b) override { if (b) *b = m_alertBoundary; return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_put_SyncSpeakTimeout(long t) override { m_timeout = static_cast<ULONG>(t); return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_get_SyncSpeakTimeout(long *t) override { if (t) *t = static_cast<long>(m_timeout); return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_Speak(BSTR text, long flags, long *streamNum) override {
        trace("voxdeck-sapi: Speak (early-bound), %u characters, flags %ld\n",
              text ? static_cast<unsigned>(SysStringLen(text)) : 0u, flags);
        ULONG n = 0;
        Speak(text, static_cast<DWORD>(flags), &n);
        if (streamNum) *streamNum = static_cast<long>(n);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE sv_SpeakStream(IDispatch *, long, long *streamNum) override {
        ULONG n = 0;
        SpeakStream(nullptr, 0, &n);
        if (streamNum) *streamNum = static_cast<long>(n);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE sv_Pause() override { return Pause(); }
    HRESULT STDMETHODCALLTYPE sv_Resume() override { return Resume(); }
    HRESULT STDMETHODCALLTYPE sv_Skip(BSTR type, long items, long *skipped) override {
        ULONG n = 0;
        Skip(type, items, &n);
        if (skipped) *skipped = static_cast<long>(n);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE sv_GetVoices(BSTR, BSTR, IDispatch **o) override { if (o) *o = nullptr; return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE sv_GetAudioOutputs(BSTR, BSTR, IDispatch **o) override { if (o) *o = nullptr; return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE sv_WaitUntilDone(long, VARIANT_BOOL *done) override { if (done) *done = VARIANT_TRUE; return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_SpeakCompleteEvent(long *h) override {
        if (h) *h = static_cast<long>(reinterpret_cast<INT_PTR>(m_doneEvent));
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE sv_IsUISupported(BSTR, const VARIANT *, VARIANT_BOOL *s) override { if (s) *s = VARIANT_FALSE; return S_OK; }
    HRESULT STDMETHODCALLTYPE sv_DisplayUI(long, BSTR, BSTR, const VARIANT *) override { return S_OK; }

    // IDispatch, late-bound (VB6 / BGT / Python / CreateObject("SAPI.SpVoice")).
    HRESULT STDMETHODCALLTYPE GetTypeInfoCount(UINT *pctinfo) override {
        if (pctinfo) *pctinfo = 0;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetTypeInfo(UINT, LCID, ITypeInfo **ppTInfo) override {
        if (ppTInfo) *ppTInfo = nullptr;
        return E_NOTIMPL;
    }
    HRESULT STDMETHODCALLTYPE GetIDsOfNames(REFIID, LPOLESTR *rgszNames, UINT cNames, LCID, DISPID *rgDispId) override {
        return lookup_names("SpVoice", kVoiceNames, rgszNames, cNames, rgDispId);
    }
    HRESULT STDMETHODCALLTYPE Invoke(DISPID id, REFIID, LCID, WORD wFlags,
                                     DISPPARAMS *p, VARIANT *res, EXCEPINFO *, UINT *) override {
        if (res) VariantInit(res);
        const bool put = (wFlags & (DISPATCH_PROPERTYPUT | DISPATCH_PROPERTYPUTREF)) != 0;
        trace("voxdeck-sapi: SpVoice call %ld (%s, %u arguments)\n", static_cast<long>(id),
              put ? "set" : "get/call", p ? p->cArgs : 0u);
        long n = 0;
        switch (id) {
            case DISPID_SVSpeak: {
                VARIANT *textArg = dispatch_arg(p, 0);
                VARIANT text;
                const bool haveText = arg_text(textArg, text);
                long flags = 0;
                arg_long(dispatch_arg(p, 1), flags);
                trace("voxdeck-sapi: Speak, %u arguments, text type %d -> %u characters, flags %ld\n",
                      p ? p->cArgs : 0u, textArg ? static_cast<int>(textArg->vt) : -1,
                      haveText ? static_cast<unsigned>(SysStringLen(text.bstrVal)) : 0u, flags);
                ULONG streamNum = 0;
                Speak(haveText ? text.bstrVal : nullptr, static_cast<DWORD>(flags), &streamNum);
                VariantClear(&text);
                set_long(res, static_cast<long>(streamNum));
                return S_OK;
            }
            case DISPID_SVRate:
                if (put) { if (arg_long(put_value(p), n)) SetRate(n); }
                else set_long(res, m_rate);
                return S_OK;
            case DISPID_SVVolume:
                if (put) { if (arg_long(put_value(p), n)) sv_put_Volume(n); }
                else set_long(res, m_volume);
                return S_OK;
            case DISPID_SVAudioOutputStream:
                if (put) {
                    IUnknown *next = arg_object(put_value(p)); // already AddRef'd
                    if (m_outputStream) m_outputStream->Release();
                    m_outputStream = next;
                } else if (res && ensure_output()) {
                    IDispatch *disp = nullptr;
                    if (SUCCEEDED(m_outputStream->QueryInterface(IID_IDispatch, reinterpret_cast<void **>(&disp)))) {
                        res->vt = VT_DISPATCH;
                        res->pdispVal = disp;
                    }
                }
                return S_OK;
            case DISPID_SVStatus:
            case DISPID_SVVoice:
            case DISPID_SVAudioOutput:
            case DISPID_SVGetVoices:
            case DISPID_SVGetAudioOutputs:
                // Setting a voice or output is accepted and ignored; reading one gets a stand-in token
                // (or token list) so `voice.Voice = voice.GetVoices().Item(0)` keeps working.
                if (!put && res) {
                    res->pdispVal = new_voice_info();
                    if (res->pdispVal) res->vt = VT_DISPATCH;
                }
                return S_OK;
            case DISPID_SVAllowFormatChanges:
                if (!put) set_bool(res, true);
                return S_OK;
            case DISPID_SVEventInterests:
                if (put) arg_long(put_value(p), m_eventInterests);
                else set_long(res, m_eventInterests);
                return S_OK;
            case DISPID_SVPriority:
                if (put) { if (arg_long(put_value(p), n)) m_priority = static_cast<int>(n); }
                else set_long(res, m_priority);
                return S_OK;
            case DISPID_SVAlertBoundary:
                if (put) arg_long(put_value(p), m_alertBoundary);
                else set_long(res, m_alertBoundary);
                return S_OK;
            case DISPID_SVSyncSpeakTimeout:
                if (put) { if (arg_long(put_value(p), n)) m_timeout = static_cast<ULONG>(n); }
                else set_long(res, static_cast<long>(m_timeout));
                return S_OK;
            case DISPID_SVSpeakStream: {
                ULONG streamNum = 0;
                SpeakStream(nullptr, 0, &streamNum);
                set_long(res, static_cast<long>(streamNum));
                return S_OK;
            }
            case DISPID_SVPause: return Pause();
            case DISPID_SVResume: return Resume();
            case DISPID_SVSkip: {
                ULONG skipped = 0;
                Skip(L"Sentence", 1, &skipped);
                set_long(res, static_cast<long>(skipped));
                return S_OK;
            }
            case DISPID_SVWaitUntilDone:
                set_bool(res, true);
                return S_OK;
            case DISPID_SVSpeakCompleteEvent:
                set_long(res, static_cast<long>(reinterpret_cast<INT_PTR>(m_doneEvent)));
                return S_OK;
            case DISPID_SVIsUISupported:
                set_bool(res, false);
                return S_OK;
            default:
                // DisplayUI and unmodelled members: succeed with an empty result rather than abort the caller.
                return S_OK;
        }
    }

private:
    /**
     * Real SAPI starts with output on the sound card and hands that back as a stream object.
     * Games read it to copy its audio format onto their own memory stream
     * (`stream.Format = voice.AudioOutputStream.Format`), so give them an object, not Nothing.
     */
    bool ensure_output() {
        if (!m_outputStream) m_outputStream = new_default_output();
        return m_outputStream != nullptr;
    }

    LONG m_ref;
    long m_rate;
    USHORT m_volume;
    int m_priority;
    ULONG m_timeout;
    LONG m_streamNum;
    HANDLE m_doneEvent;
    IUnknown *m_outputStream;
    long m_eventInterests = 0;
    long m_alertBoundary = 0;
};

// Dual-interface bodies of ISpeechAudioFormat and ISpeechBaseStream/ISpeechMemoryStream, in
// vtable order after IDispatch, so both early-bound (vtable) and late-bound (CreateObject)
// callers work.
struct ISpeechAudioFormatBinary : public IDispatch {
    virtual HRESULT STDMETHODCALLTYPE get_Type(long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE put_Type(long) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_Guid(BSTR *) = 0;
    virtual HRESULT STDMETHODCALLTYPE put_Guid(BSTR) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetWaveFormatEx(IDispatch **) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetWaveFormatEx(IDispatch *) = 0;
};

struct ISpeechMemoryStreamBinary : public IDispatch {
    virtual HRESULT STDMETHODCALLTYPE get_Format(ISpeechAudioFormatBinary **) = 0;
    virtual HRESULT STDMETHODCALLTYPE putref_Format(ISpeechAudioFormatBinary *) = 0;
    virtual HRESULT STDMETHODCALLTYPE Read(VARIANT *, long, long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE Write(VARIANT, long *) = 0;
    virtual HRESULT STDMETHODCALLTYPE Seek(VARIANT, long, VARIANT *) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetData(VARIANT) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetData(VARIANT *) = 0;
};

/** An empty byte array: what a memory stream holds when the speech went to the screen reader. */
HRESULT make_empty_byte_array(VARIANT *out) {
    if (!out) return E_POINTER;
    VariantInit(out);
    SAFEARRAY *arr = SafeArrayCreateVector(VT_UI1, 0, 0);
    if (!arr) return E_OUTOFMEMORY;
    out->vt = VT_ARRAY | VT_UI1;
    out->parray = arr;
    return S_OK;
}

/** A VT_ARRAY|VT_UI1 holding a copy of `size` bytes. */
HRESULT make_byte_array(VARIANT *out, const unsigned char *bytes, size_t size) {
    if (!out) return E_POINTER;
    VariantInit(out);
    if (size > 0x7FFFFFFFu) return E_OUTOFMEMORY;
    SAFEARRAY *arr = SafeArrayCreateVector(VT_UI1, 0, static_cast<ULONG>(size));
    if (!arr) return E_OUTOFMEMORY;
    if (size > 0) {
        void *dst = nullptr;
        if (FAILED(SafeArrayAccessData(arr, &dst))) {
            SafeArrayDestroy(arr);
            return E_FAIL;
        }
        std::memcpy(dst, bytes, size);
        SafeArrayUnaccessData(arr);
    }
    out->vt = VT_ARRAY | VT_UI1;
    out->parray = arr;
    return S_OK;
}

/** Bytes of a one-dimensional byte array argument (by value or by reference). */
bool copy_bytes(VARIANT in, std::vector<unsigned char> &out) {
    VARIANT v;
    VariantInit(&v);
    if (FAILED(VariantCopyInd(&v, &in))) return false;
    bool ok = false;
    if (v.vt == (VT_ARRAY | VT_UI1) && v.parray && SafeArrayGetDim(v.parray) == 1) {
        LONG lo = 0, hi = -1;
        SafeArrayGetLBound(v.parray, 1, &lo);
        SafeArrayGetUBound(v.parray, 1, &hi);
        const long long n = static_cast<long long>(hi) - lo + 1;
        void *src = nullptr;
        if (n >= 0 && n <= 64ll * 1024 * 1024 && SUCCEEDED(SafeArrayAccessData(v.parray, &src))) {
            out.assign(static_cast<unsigned char *>(src), static_cast<unsigned char *>(src) + n);
            SafeArrayUnaccessData(v.parray);
            ok = true;
        }
    }
    VariantClear(&v);
    return ok;
}

/** Shared IDispatch plumbing for the stand-ins below: no type info, names mapped by the class. */
template <typename Base>
class VoxDeckDispatchBase : public Base {
public:
    HRESULT STDMETHODCALLTYPE GetTypeInfoCount(UINT *pctinfo) override {
        if (pctinfo) *pctinfo = 0;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetTypeInfo(UINT, LCID, ITypeInfo **ppTInfo) override {
        if (ppTInfo) *ppTInfo = nullptr;
        return E_NOTIMPL;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return static_cast<ULONG>(InterlockedIncrement(&m_ref)); }
    ULONG STDMETHODCALLTYPE Release() override {
        ULONG r = static_cast<ULONG>(InterlockedDecrement(&m_ref));
        if (r == 0) delete this;
        return r;
    }

protected:
    VoxDeckDispatchBase() : m_ref(1) { InterlockedIncrement(&g_moduleRefs); }
    virtual ~VoxDeckDispatchBase() { InterlockedDecrement(&g_moduleRefs); }
    HRESULT query(REFIID riid, const GUID &own, void **ppv, const char *who) {
        HRESULT hr = query_impl(riid, own, ppv);
        trace_iid(who, riid, hr);
        return hr;
    }
    HRESULT query_impl(REFIID riid, const GUID &own, void **ppv) {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_IDispatch) || IsEqualIID(riid, own)) {
            *ppv = static_cast<Base *>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }

private:
    LONG m_ref;
};

/** PCM layout of a SpeechAudioFormatType (SAFT8kHz8BitMono = 4 ... SAFT48kHz16BitStereo = 39). */
struct PcmFormat {
    long sampleRate = 22050;
    long bits = 16;
    long channels = 1;
    long blockAlign() const { return channels * bits / 8; }
};

PcmFormat pcm_from_type(long type) {
    static constexpr long kRates[] = {8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000};
    PcmFormat f;
    if (type >= 4 && type <= 39) {
        const long index = (type - 4) / 4, variant = (type - 4) % 4;
        f.sampleRate = kRates[index];
        f.bits = (variant & 2) ? 16 : 8;
        f.channels = (variant & 1) ? 2 : 1;
    }
    return f;
}

/**
 * Stand-in for the audio SAPI would have rendered. Games that render speech into memory measure,
 * trim or split that audio, and stall when it's empty. This gives them speech-shaped audio
 * instead: one very quiet 100 Hz burst per word, sized to the word, with pauses between words, at about
 * the length real speech would run. The real speech comes from VoxDeck; this is felt more than heard.
 */
void append_placeholder_speech(std::vector<unsigned char> &out, const wchar_t *text, long sapiRate, const PcmFormat &f,
                               bool silent) {
    constexpr size_t kMaxBytes = 16u * 1024u * 1024u;   // hard cap whatever the format
    constexpr double kMaxSeconds = 30.0;
    constexpr double kAmplitude = 200.0 / 32767.0;     // about -44 dBFS
    constexpr double kTwoPi = 6.283185307179586;
    double speed = std::pow(1.12, static_cast<double>(sapiRate));
    if (speed < 0.25) speed = 0.25;
    if (speed > 4.0) speed = 4.0;
    const double msPerChar = 75.0 / speed, gapMs = 120.0 / speed, edgeMs = 60.0;
    const long frameBytes = f.blockAlign();
    const size_t maxFrames = static_cast<size_t>(kMaxSeconds * static_cast<double>(f.sampleRate));
    size_t written = 0;

    auto emit = [&](double ms, bool tone) {
        size_t frames = static_cast<size_t>(ms * static_cast<double>(f.sampleRate) / 1000.0);
        if (written + frames > maxFrames) frames = maxFrames - written;
        if (out.size() + frames * static_cast<size_t>(frameBytes) > kMaxBytes) return;
        const size_t fade = static_cast<size_t>(f.sampleRate / 100); // 10 ms, no clicks
        for (size_t i = 0; i < frames; ++i) {
            double v = 0.0;
            if (tone && !silent) {
                double env = 1.0;
                if (i < fade) env = static_cast<double>(i) / static_cast<double>(fade);
                else if (frames - i < fade) env = static_cast<double>(frames - i) / static_cast<double>(fade);
                v = kAmplitude * env * std::sin(kTwoPi * 100.0 * static_cast<double>(i) / static_cast<double>(f.sampleRate));
            }
            for (long c = 0; c < f.channels; ++c) {
                if (f.bits == 16) {
                    const int16_t sample = static_cast<int16_t>(std::lround(v * 32767.0));
                    out.push_back(static_cast<unsigned char>(sample & 0xFF));
                    out.push_back(static_cast<unsigned char>((sample >> 8) & 0xFF));
                } else {
                    out.push_back(static_cast<unsigned char>(128 + std::lround(v * 127.0)));
                }
            }
        }
        written += frames;
    };

    emit(edgeMs, false);
    size_t words = 0;
    for (const wchar_t *p = text ? text : L""; *p && written < maxFrames;) {
        while (*p && iswspace(*p)) ++p;
        size_t len = 0;
        while (p[len] && !iswspace(p[len])) ++len;
        if (len == 0) break;
        if (words++ > 0) emit(gapMs, false);
        const double ms = static_cast<double>(len) * msPerChar;
        emit(ms < 120.0 ? 120.0 : ms, true);
        p += len;
    }
    emit(edgeMs, false);
}

/**
 * Late-bound SpWaveFormatEx describing the PCM layout of an audio format type. Values a game sets are kept.
 */
class VoxDeckWaveFormat final : public VoxDeckDispatchBase<IDispatch> {
public:
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void **ppv) override {
        return query(riid, IID_IDispatch, ppv, "SpWaveFormatEx");
    }
    HRESULT STDMETHODCALLTYPE GetIDsOfNames(REFIID, LPOLESTR *names, UINT count, LCID, DISPID *ids) override {
        static constexpr DispName kNames[] = {
            {L"FormatTag", 1}, {L"Channels", 2}, {L"SamplesPerSec", 3}, {L"AvgBytesPerSec", 4},
            {L"BlockAlign", 5}, {L"BitsPerSample", 6}, {L"ExtraData", 7},
        };
        return lookup_names("SpWaveFormatEx", kNames, names, count, ids);
    }
    HRESULT STDMETHODCALLTYPE Invoke(DISPID id, REFIID, LCID, WORD flags, DISPPARAMS *params,
                                     VARIANT *result, EXCEPINFO *, UINT *) override {
        if (result) VariantInit(result);
        if (id < 1 || id > 7) return S_OK;
        if (id == 7) { // ExtraData: no extra bytes for PCM
            if (!(flags & DISPATCH_PROPERTYPUT) && result) return make_empty_byte_array(result);
            return S_OK;
        }
        if (flags & DISPATCH_PROPERTYPUT) arg_long(put_value(params), m_values[id - 1]);
        else set_long(result, m_values[id - 1]);
        return S_OK;
    }

    explicit VoxDeckWaveFormat(long type) {
        const PcmFormat f = pcm_from_type(type);
        m_values[1] = f.channels;
        m_values[2] = f.sampleRate;
        m_values[3] = f.sampleRate * f.blockAlign();
        m_values[4] = f.blockAlign();
        m_values[5] = f.bits;
    }

private:
    // FormatTag, Channels, SamplesPerSec, AvgBytesPerSec, BlockAlign, BitsPerSample
    long m_values[6] = {1, 1, 22050, 44100, 2, 16};
};

IDispatch *new_wave_format(long type) { return new (std::nothrow) VoxDeckWaveFormat(type); }

/** ISpeechAudioFormat: remembers the type a game sets and otherwise does nothing. */
class VoxDeckAudioFormat final : public VoxDeckDispatchBase<ISpeechAudioFormatBinary> {
public:
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void **ppv) override {
        return query(riid, IID_ISpeechAudioFormat_Local, ppv, "SpAudioFormat");
    }
    HRESULT STDMETHODCALLTYPE get_Type(long *t) override { if (t) *t = m_type; return S_OK; }
    HRESULT STDMETHODCALLTYPE put_Type(long t) override { m_type = t; return S_OK; }
    HRESULT STDMETHODCALLTYPE get_Guid(BSTR *g) override {
        if (g) *g = SysAllocString(L"{C31ADBAE-527F-4FF5-A230-F62BB61FF70C}"); // SPDFID_WaveFormatEx
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE put_Guid(BSTR) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE GetWaveFormatEx(IDispatch **w) override {
        if (!w) return E_POINTER;
        *w = new_wave_format(m_type);
        return *w ? S_OK : E_OUTOFMEMORY;
    }
    HRESULT STDMETHODCALLTYPE SetWaveFormatEx(IDispatch *) override { return S_OK; }

    HRESULT STDMETHODCALLTYPE GetIDsOfNames(REFIID, LPOLESTR *names, UINT count, LCID, DISPID *ids) override {
        static constexpr DispName kNames[] = {
            {L"Type", DISPID_SAFType}, {L"Guid", DISPID_SAFGuid},
            {L"GetWaveFormatEx", DISPID_SAFGetWaveFormatEx}, {L"SetWaveFormatEx", DISPID_SAFSetWaveFormatEx},
        };
        return lookup_names("SpAudioFormat", kNames, names, count, ids);
    }
    HRESULT STDMETHODCALLTYPE Invoke(DISPID id, REFIID, LCID, WORD flags, DISPPARAMS *params,
                                     VARIANT *result, EXCEPINFO *, UINT *) override {
        if (result) VariantInit(result);
        if (id == DISPID_SAFType) {
            if (flags & DISPATCH_PROPERTYPUT) {
                arg_long(put_value(params), m_type);
            } else if (result) {
                result->vt = VT_I4;
                result->lVal = m_type;
            }
        } else if (id == DISPID_SAFGetWaveFormatEx && result) {
            result->pdispVal = new_wave_format(m_type);
            if (result->pdispVal) result->vt = VT_DISPATCH;
        } else if (id == DISPID_SAFGuid && result && !(flags & DISPATCH_PROPERTYPUT)) {
            result->vt = VT_BSTR;
            get_Guid(&result->bstrVal);
        }
        return S_OK;
    }

private:
    long m_type = 22; // SAFT22kHz16BitMono, SAPI's default
};

/**
 * CLSID_SpMemoryStream stand-in. Games that call voice.Speak with output pointed here expect to
 * read audio back and play it themselves. VoxDeck's SpVoice already sent the text to the screen
 * reader, so the stream stays empty: the game plays nothing and the speech is still heard.
 */
class VoxDeckSpMemoryStream final : public VoxDeckDispatchBase<ISpeechMemoryStreamBinary> {
public:
    ~VoxDeckSpMemoryStream() override { if (m_format) m_format->Release(); }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void **ppv) override {
        if (IsEqualIID(riid, IID_VoxDeckStreamInternal)) return query_impl(riid, riid, ppv);
        if (IsEqualIID(riid, IID_ISpeechBaseStream_Local)) {
            HRESULT hr = query_impl(IID_IDispatch, IID_IDispatch, ppv);
            trace_iid("SpMemoryStream", riid, hr);
            return hr;
        }
        return query(riid, IID_ISpeechMemoryStream_Local, ppv, "SpMemoryStream");
    }
    HRESULT STDMETHODCALLTYPE get_Format(ISpeechAudioFormatBinary **f) override {
        if (!f) return E_POINTER;
        if (!m_format) m_format = new (std::nothrow) VoxDeckAudioFormat();
        if (!m_format) { *f = nullptr; return E_OUTOFMEMORY; }
        m_format->AddRef();
        *f = m_format;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE putref_Format(ISpeechAudioFormatBinary *format) override {
        // `stream.Format = other.Format`: take on the other format's type.
        long type = 0;
        if (format && SUCCEEDED(format->get_Type(&type))) {
            ISpeechAudioFormatBinary *own = nullptr;
            if (SUCCEEDED(get_Format(&own)) && own) {
                own->put_Type(type);
                own->Release();
            }
        }
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Read(VARIANT *buffer, long count, long *bytesRead) override {
        if (bytesRead) *bytesRead = 0;
        if (!buffer) return S_OK;
        size_t n = 0;
        if (count > 0 && m_pos < m_data.size()) {
            n = m_data.size() - m_pos;
            if (static_cast<size_t>(count) < n) n = static_cast<size_t>(count);
        }
        HRESULT hr = make_byte_array(buffer, m_data.data() + (n ? m_pos : 0), n);
        if (SUCCEEDED(hr)) {
            m_pos += n;
            if (bytesRead) *bytesRead = static_cast<long>(n);
        }
        return hr;
    }
    HRESULT STDMETHODCALLTYPE Write(VARIANT buffer, long *bytesWritten) override {
        if (bytesWritten) *bytesWritten = 0;
        std::vector<unsigned char> bytes;
        if (!copy_bytes(buffer, bytes)) return S_OK;
        if (m_pos > m_data.size()) m_pos = m_data.size();
        if (m_pos + bytes.size() > m_data.size()) m_data.resize(m_pos + bytes.size());
        std::memcpy(m_data.data() + m_pos, bytes.data(), bytes.size());
        m_pos += bytes.size();
        if (bytesWritten) *bytesWritten = static_cast<long>(bytes.size());
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Seek(VARIANT position, long origin, VARIANT *newPos) override {
        long offset = 0;
        arg_long(&position, offset);
        long long base = origin == 1 ? static_cast<long long>(m_pos)
                       : origin == 2 ? static_cast<long long>(m_data.size()) : 0;
        long long target = base + offset;
        if (target < 0) target = 0;
        if (target > static_cast<long long>(m_data.size())) target = static_cast<long long>(m_data.size());
        m_pos = static_cast<size_t>(target);
        if (newPos) {
            VariantInit(newPos);
            newPos->vt = VT_I4;
            newPos->lVal = static_cast<long>(m_pos);
        }
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetData(VARIANT data) override {
        std::vector<unsigned char> bytes;
        if (copy_bytes(data, bytes)) {
            m_data.swap(bytes);
            m_pos = 0;
        }
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetData(VARIANT *data) override {
        return make_byte_array(data, m_data.data(), m_data.size());
    }

    /** Called by SpVoice::Speak when this stream is its output: append stand-in audio for the text. */
    void render_placeholder(const wchar_t *text, long sapiRate, bool silent) {
        if (m_isDefaultOutput) return; // the "sound card": nothing to store
        long type = 22;
        if (m_format) m_format->get_Type(&type);
        append_placeholder_speech(m_data, text, sapiRate, pcm_from_type(type), silent);
        trace("voxdeck-sapi: stand-in audio now %u bytes\n", static_cast<unsigned>(m_data.size()));
    }
    void mark_default_output() { m_isDefaultOutput = true; }
    bool is_default_output() const { return m_isDefaultOutput; }

    HRESULT STDMETHODCALLTYPE GetIDsOfNames(REFIID, LPOLESTR *names, UINT count, LCID, DISPID *ids) override {
        static constexpr DispName kNames[] = {
            {L"Format", DISPID_SBSFormat}, {L"Read", DISPID_SBSRead}, {L"Write", DISPID_SBSWrite},
            {L"Seek", DISPID_SBSSeek}, {L"SetData", DISPID_SMSSetData}, {L"GetData", DISPID_SMSGetData},
        };
        return lookup_names("SpMemoryStream", kNames, names, count, ids);
    }
    HRESULT STDMETHODCALLTYPE Invoke(DISPID id, REFIID, LCID, WORD flags, DISPPARAMS *params,
                                     VARIANT *result, EXCEPINFO *, UINT *) override {
        if (result) VariantInit(result);
        switch (id) {
            case DISPID_SBSFormat:
                if (flags & (DISPATCH_PROPERTYPUT | DISPATCH_PROPERTYPUTREF)) {
                    if (IUnknown *obj = arg_object(put_value(params))) {
                        ISpeechAudioFormatBinary *other = nullptr;
                        if (SUCCEEDED(obj->QueryInterface(IID_ISpeechAudioFormat_Local, reinterpret_cast<void **>(&other)))) {
                            putref_Format(other);
                            other->Release();
                        }
                        obj->Release();
                    }
                } else if (result) {
                    ISpeechAudioFormatBinary *f = nullptr;
                    if (SUCCEEDED(get_Format(&f)) && f) {
                        result->vt = VT_DISPATCH;
                        result->pdispVal = f;
                    }
                }
                return S_OK;
            case DISPID_SBSRead: {
                // Read(Buffer, NumberOfBytes) returns bytes read; Buffer is ByRef (last arg first).
                VARIANT *buf = dispatch_arg(params, 0);
                long count = 0, got = 0;
                arg_long(dispatch_arg(params, 1), count);
                if (buf && buf->vt == (VT_BYREF | VT_VARIANT) && buf->pvarVal) {
                    VariantClear(buf->pvarVal);
                    Read(buf->pvarVal, count, &got);
                }
                if (result) { result->vt = VT_I4; result->lVal = got; }
                return S_OK;
            }
            case DISPID_SBSWrite: {
                long written = 0;
                if (VARIANT *buf = dispatch_arg(params, 0)) Write(*buf, &written);
                if (result) { result->vt = VT_I4; result->lVal = written; }
                return S_OK;
            }
            case DISPID_SBSSeek: {
                VARIANT *pos = dispatch_arg(params, 0);
                long origin = 0;
                arg_long(dispatch_arg(params, 1), origin);
                VARIANT zero;
                VariantInit(&zero);
                zero.vt = VT_I4;
                return Seek(pos ? *pos : zero, origin, result);
            }
            case DISPID_SMSSetData:
                if (VARIANT *data = dispatch_arg(params, 0)) SetData(*data);
                return S_OK;
            case DISPID_SMSGetData:
                return result ? GetData(result) : S_OK;
            default:
                return S_OK;
        }
    }

private:
    VoxDeckAudioFormat *m_format = nullptr;
    std::vector<unsigned char> m_data;
    size_t m_pos = 0;
    bool m_isDefaultOutput = false;
};

/** `For Each` support for the token list. Defined below. */
IUnknown *new_voice_enum(ULONG position);

/**
 * Late-bound stand-in for what SpVoice hands out but VoxDeck doesn't model: the voice token
 * (Voice, Item), the token list (GetVoices: one voice) and the voice status (Status). The game
 * sees one voice, "VoxDeck speech", which is the screen reader or Android TTS.
 */
class VoxDeckVoiceInfo final : public VoxDeckDispatchBase<IDispatch> {
public:
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void **ppv) override {
        return query(riid, IID_IDispatch, ppv, "SpVoiceInfo");
    }
    HRESULT STDMETHODCALLTYPE GetIDsOfNames(REFIID, LPOLESTR *names, UINT count, LCID, DISPID *ids) override {
        return lookup_names("SpVoiceInfo", kInfoNames, names, count, ids);
    }
    HRESULT STDMETHODCALLTYPE Invoke(DISPID id, REFIID, LCID, WORD, DISPPARAMS *params,
                                     VARIANT *result, EXCEPINFO *, UINT *) override {
        if (result) VariantInit(result);
        switch (id) {
            case DISPID_VICount: set_long(result, 1); return S_OK;
            case DISPID_VALUE:   // tokens(0)
            case DISPID_VIItem:
                if (result) {
                    AddRef();
                    result->vt = VT_DISPATCH;
                    result->pdispVal = this;
                }
                return S_OK;
            case DISPID_VIGetDescription: set_text(result, kDescription); return S_OK;
            case DISPID_VIId:
                set_text(result, L"HKEY_LOCAL_MACHINE\\SOFTWARE\\Microsoft\\Speech\\Voices\\Tokens\\VoxDeck");
                return S_OK;
            case DISPID_VIGetAttribute: {
                VARIANT name;
                const wchar_t *value = L"";
                if (arg_text(dispatch_arg(params, 0), name)) {
                    if (lstrcmpiW(name.bstrVal, L"Name") == 0) value = kDescription;
                    else if (lstrcmpiW(name.bstrVal, L"Language") == 0) value = L"409";
                    else if (lstrcmpiW(name.bstrVal, L"Vendor") == 0) value = L"VoxDeck";
                }
                VariantClear(&name);
                set_text(result, value);
                return S_OK;
            }
            case DISPID_VIRunningState: set_long(result, 1); return S_OK; // SRSEDone
            case DISPID_VIStreamNumber: set_long(result, 0); return S_OK;
            case DISPID_NEWENUM:
                if (result) {
                    result->punkVal = new_voice_enum(0);
                    if (result->punkVal) result->vt = VT_UNKNOWN;
                }
                return S_OK;
            default: return S_OK;
        }
    }

private:
    static constexpr const wchar_t *kDescription = L"VoxDeck speech";
};

IDispatch *new_voice_info() { return new (std::nothrow) VoxDeckVoiceInfo(); }

IUnknown *new_default_output() {
    VoxDeckSpMemoryStream *stream = new (std::nothrow) VoxDeckSpMemoryStream();
    if (stream) stream->mark_default_output();
    return static_cast<ISpeechMemoryStreamBinary *>(stream);
}

// Private interface id that only VoxDeck's own memory streams answer to.
// {7A3C5E2B-9D41-4F6A-B8E3-5C1D2A9F0E47}
const GUID IID_VoxDeckStreamInternal = {0x7A3C5E2B, 0x9D41, 0x4F6A, {0xB8, 0xE3, 0x5C, 0x1D, 0x2A, 0x9F, 0x0E, 0x47}};

bool is_memory_output(IUnknown *output) {
    if (!output) return false;
    void *raw = nullptr;
    // Not one of ours: some other stream object the game supplied, which is memory too.
    if (FAILED(output->QueryInterface(IID_VoxDeckStreamInternal, &raw)) || !raw) return true;
    VoxDeckSpMemoryStream *stream = static_cast<VoxDeckSpMemoryStream *>(static_cast<ISpeechMemoryStreamBinary *>(raw));
    const bool memory = !stream->is_default_output();
    stream->Release();
    return memory;
}

void render_into_output(IUnknown *output, const wchar_t *text, long sapiRate, bool silent) {
    if (!output) return;
    void *raw = nullptr;
    if (FAILED(output->QueryInterface(IID_VoxDeckStreamInternal, &raw)) || !raw) return;
    VoxDeckSpMemoryStream *stream = static_cast<VoxDeckSpMemoryStream *>(static_cast<ISpeechMemoryStreamBinary *>(raw));
    stream->render_placeholder(text, sapiRate, silent);
    stream->Release();
}

/** Enumerates the single stand-in voice, for `For Each token In voice.GetVoices()`. */
class VoxDeckVoiceEnum final : public IEnumVARIANT {
public:
    explicit VoxDeckVoiceEnum(ULONG position) : m_ref(1), m_pos(position) { InterlockedIncrement(&g_moduleRefs); }
    ~VoxDeckVoiceEnum() { InterlockedDecrement(&g_moduleRefs); }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void **ppv) override {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_IEnumVARIANT)) {
            *ppv = static_cast<IEnumVARIANT *>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return static_cast<ULONG>(InterlockedIncrement(&m_ref)); }
    ULONG STDMETHODCALLTYPE Release() override {
        ULONG r = static_cast<ULONG>(InterlockedDecrement(&m_ref));
        if (r == 0) delete this;
        return r;
    }
    HRESULT STDMETHODCALLTYPE Next(ULONG count, VARIANT *items, ULONG *fetched) override {
        ULONG n = 0;
        if (items) {
            while (n < count && m_pos < kCount) {
                VariantInit(&items[n]);
                IDispatch *token = new_voice_info();
                if (!token) break;
                items[n].vt = VT_DISPATCH;
                items[n].pdispVal = token;
                ++n;
                ++m_pos;
            }
        }
        if (fetched) *fetched = n;
        return n == count ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Skip(ULONG count) override {
        const ULONG left = kCount - m_pos;
        m_pos += (count < left) ? count : left;
        return count <= left ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Reset() override { m_pos = 0; return S_OK; }
    HRESULT STDMETHODCALLTYPE Clone(IEnumVARIANT **out) override {
        if (!out) return E_POINTER;
        *out = new (std::nothrow) VoxDeckVoiceEnum(m_pos);
        return *out ? S_OK : E_OUTOFMEMORY;
    }

private:
    static constexpr ULONG kCount = 1;
    LONG m_ref;
    ULONG m_pos;
};

IUnknown *new_voice_enum(ULONG position) { return new (std::nothrow) VoxDeckVoiceEnum(position); }

template <typename Product>
class VoxDeckClassFactory final : public IClassFactory {
public:
    VoxDeckClassFactory() : m_ref(1) { InterlockedIncrement(&g_moduleRefs); }
    ~VoxDeckClassFactory() { InterlockedDecrement(&g_moduleRefs); }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void **ppv) override {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_IClassFactory)) {
            *ppv = static_cast<IClassFactory *>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return static_cast<ULONG>(InterlockedIncrement(&m_ref)); }
    ULONG STDMETHODCALLTYPE Release() override {
        ULONG r = static_cast<ULONG>(InterlockedDecrement(&m_ref));
        if (r == 0) delete this;
        return r;
    }
    HRESULT STDMETHODCALLTYPE CreateInstance(IUnknown *outer, REFIID riid, void **ppv) override {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (outer) return CLASS_E_NOAGGREGATION;
        auto *object = new Product();
        HRESULT hr = object->QueryInterface(riid, ppv);
        object->Release();
        return hr;
    }
    HRESULT STDMETHODCALLTYPE LockServer(BOOL lock) override {
        if (lock) InterlockedIncrement(&g_moduleRefs);
        else InterlockedDecrement(&g_moduleRefs);
        return S_OK;
    }

private:
    LONG m_ref;
};

} // namespace

extern "C" {

BOOL WINAPI DllMain(HINSTANCE hinst, DWORD reason, LPVOID) {
    if (reason == DLL_PROCESS_ATTACH) {
        DisableThreadLibraryCalls(hinst);
        InitializeCriticalSection(&g_lock);
        g_lockInit = TRUE;
        load_config();
    } else if (reason == DLL_PROCESS_DETACH) {
        if (g_lockInit) {
            EnterCriticalSection(&g_lock);
            close_socket_locked();
            if (g_wsaInit) { WSACleanup(); g_wsaInit = FALSE; }
            LeaveCriticalSection(&g_lock);
            DeleteCriticalSection(&g_lock);
            g_lockInit = FALSE;
        }
    }
    return TRUE;
}

__declspec(dllexport) HRESULT WINAPI DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID *ppv) {
    if (!ppv) return E_POINTER;
    *ppv = nullptr;
    IClassFactory *factory = nullptr;
    if (IsEqualCLSID(rclsid, CLSID_SpVoice_Local)) {
        factory = new VoxDeckClassFactory<VoxDeckSpVoice>();
    } else if (IsEqualCLSID(rclsid, CLSID_SpMemoryStream_Local)) {
        factory = new VoxDeckClassFactory<VoxDeckSpMemoryStream>();
    }
    if (factory) {
        HRESULT hr = factory->QueryInterface(riid, ppv);
        factory->Release();
        return hr;
    }
    return CLASS_E_CLASSNOTAVAILABLE;
}

__declspec(dllexport) HRESULT WINAPI DllCanUnloadNow(void) {
    return g_moduleRefs == 0 ? S_OK : S_FALSE;
}

__declspec(dllexport) HRESULT WINAPI DllRegisterServer(void) { return S_OK; }
__declspec(dllexport) HRESULT WINAPI DllUnregisterServer(void) { return S_OK; }

} // extern "C"
