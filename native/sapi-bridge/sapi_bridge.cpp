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
#include <string>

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

// SAPI IDispatch DISPIDs
constexpr DISPID DISPID_SVSpeak = 12;
constexpr DISPID DISPID_SVRate = 4;
constexpr DISPID DISPID_SVVolume = 5;
constexpr DISPID DISPID_SVPause = 17;
constexpr DISPID DISPID_SVResume = 18;
constexpr DISPID DISPID_SVSkip = 19;
constexpr DISPID DISPID_SVWaitUntilDone = 25;
// Members VoxDeck doesn't model. Accepting them (instead of failing the whole script call) lets
// games that set up voices, audio formats or output streams carry on to Speak.
constexpr DISPID DISPID_SVAudioOutputStream = 1001;
constexpr DISPID DISPID_VoxDeckIgnored = 1999;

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

void close_socket_locked() {
    if (g_sock != INVALID_SOCKET) {
        closesocket(g_sock);
        g_sock = INVALID_SOCKET;
    }
}

bool ensure_connected_locked() {
    if (!g_wsaInit) {
        WSADATA wsa{};
        if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) return false;
        g_wsaInit = TRUE;
        load_config();
    }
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

void send_line(const std::string &line) {
    if (!g_lockInit) return;
    EnterCriticalSection(&g_lock);
    for (int attempt = 0; attempt < 2; ++attempt) {
        if (!ensure_connected_locked()) break;
        const char *p = line.c_str();
        int rem = static_cast<int>(line.size());
        bool ok = true;
        while (rem > 0) {
            int sent = send(g_sock, p, rem, 0);
            if (sent <= 0) { ok = false; break; }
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

void bridge_speak(const wchar_t *wtext, DWORD flags, long sapiRate, unsigned short sapiVol) {
    const bool purge = (flags & SPF_PURGEBEFORESPEAK) != 0;
    const bool isXml = (flags & SPF_IS_XML) != 0;
    std::string text = to_utf8(wtext);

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

class VoxDeckSpVoice final : public ISpVoiceBinary, public IDispatch {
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
            *ppv = static_cast<IDispatch *>(this);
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
    HRESULT STDMETHODCALLTYPE SetOutput(IUnknown *, BOOL) override { return S_OK; }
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
        ULONG num = static_cast<ULONG>(InterlockedIncrement(&m_streamNum));
        if (pulStreamNumber) *pulStreamNumber = num;
        bridge_speak(pwcs, dwFlags, m_rate, m_volume);
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE SpeakStream(void *, DWORD, ULONG *pulStreamNumber) override {
        ULONG num = static_cast<ULONG>(InterlockedIncrement(&m_streamNum));
        if (pulStreamNumber) *pulStreamNumber = num;
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE GetStatus(void *pStatus, LPWSTR *ppszLastBookmark) override {
        if (pStatus) {
            std::memset(pStatus, 0, 56);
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

    // IDispatch (supports VB6 / BGT / Scripting CreateObject("SAPI.SpVoice"))
    HRESULT STDMETHODCALLTYPE GetTypeInfoCount(UINT *pctinfo) override {
        if (pctinfo) *pctinfo = 0;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetTypeInfo(UINT, LCID, ITypeInfo **ppTInfo) override {
        if (ppTInfo) *ppTInfo = nullptr;
        return E_NOTIMPL;
    }
    HRESULT STDMETHODCALLTYPE GetIDsOfNames(REFIID, LPOLESTR *rgszNames, UINT cNames, LCID, DISPID *rgDispId) override {
        if (!rgszNames || !rgDispId || cNames == 0) return E_INVALIDARG;
        for (UINT i = 0; i < cNames; ++i) rgDispId[i] = DISPID_UNKNOWN;
        if (lstrcmpiW(rgszNames[0], L"Speak") == 0) { rgDispId[0] = DISPID_SVSpeak; return S_OK; }
        if (lstrcmpiW(rgszNames[0], L"Rate") == 0) { rgDispId[0] = DISPID_SVRate; return S_OK; }
        if (lstrcmpiW(rgszNames[0], L"Volume") == 0) { rgDispId[0] = DISPID_SVVolume; return S_OK; }
        if (lstrcmpiW(rgszNames[0], L"Pause") == 0) { rgDispId[0] = DISPID_SVPause; return S_OK; }
        if (lstrcmpiW(rgszNames[0], L"Resume") == 0) { rgDispId[0] = DISPID_SVResume; return S_OK; }
        if (lstrcmpiW(rgszNames[0], L"Skip") == 0) { rgDispId[0] = DISPID_SVSkip; return S_OK; }
        if (lstrcmpiW(rgszNames[0], L"WaitUntilDone") == 0) { rgDispId[0] = DISPID_SVWaitUntilDone; return S_OK; }
        if (lstrcmpiW(rgszNames[0], L"AudioOutputStream") == 0) { rgDispId[0] = DISPID_SVAudioOutputStream; return S_OK; }
        rgDispId[0] = DISPID_VoxDeckIgnored;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Invoke(DISPID dispIdMember, REFIID, LCID, WORD wFlags,
                                     DISPPARAMS *pDispParams, VARIANT *pVarResult, EXCEPINFO *, UINT *) override {
        if (pVarResult) VariantInit(pVarResult);
        switch (dispIdMember) {
            case DISPID_SVSpeak: {
                const wchar_t *text = nullptr;
                DWORD flags = 0;
                if (pDispParams && pDispParams->cArgs >= 1) {
                    // Arguments in DISPPARAMS are in reverse order
                    VARIANT &textArg = pDispParams->rgvarg[pDispParams->cArgs - 1];
                    if (textArg.vt == VT_BSTR) text = textArg.bstrVal;
                    if (pDispParams->cArgs >= 2) {
                        VARIANT &flagArg = pDispParams->rgvarg[pDispParams->cArgs - 2];
                        if (flagArg.vt == VT_I4) flags = static_cast<DWORD>(flagArg.lVal);
                        else if (flagArg.vt == VT_I2) flags = static_cast<DWORD>(flagArg.iVal);
                    }
                }
                ULONG streamNum = 0;
                Speak(text, flags, &streamNum);
                if (pVarResult) { pVarResult->vt = VT_I4; pVarResult->lVal = static_cast<LONG>(streamNum); }
                return S_OK;
            }
            case DISPID_SVRate: {
                if ((wFlags & DISPATCH_PROPERTYPUT) && pDispParams && pDispParams->cArgs >= 1) {
                    VARIANT &arg = pDispParams->rgvarg[0];
                    if (arg.vt == VT_I4) SetRate(arg.lVal);
                    else if (arg.vt == VT_I2) SetRate(arg.iVal);
                } else if (pVarResult) {
                    pVarResult->vt = VT_I4;
                    pVarResult->lVal = m_rate;
                }
                return S_OK;
            }
            case DISPID_SVVolume: {
                if ((wFlags & DISPATCH_PROPERTYPUT) && pDispParams && pDispParams->cArgs >= 1) {
                    VARIANT &arg = pDispParams->rgvarg[0];
                    if (arg.vt == VT_I4) SetVolume(static_cast<USHORT>(arg.lVal));
                    else if (arg.vt == VT_I2) SetVolume(static_cast<USHORT>(arg.iVal));
                } else if (pVarResult) {
                    pVarResult->vt = VT_I4;
                    pVarResult->lVal = m_volume;
                }
                return S_OK;
            }
            case DISPID_SVPause: return Pause();
            case DISPID_SVResume: return Resume();
            case DISPID_SVSkip: return Skip(L"Sentence", 1, nullptr);
            case DISPID_SVWaitUntilDone:
                if (pVarResult) { pVarResult->vt = VT_BOOL; pVarResult->boolVal = VARIANT_TRUE; }
                return S_OK;
            case DISPID_SVAudioOutputStream:
                // Games point output at a memory stream to play the audio themselves. VoxDeck sends
                // the text to the screen reader instead, so just keep the stream for reads.
                if ((wFlags & (DISPATCH_PROPERTYPUT | DISPATCH_PROPERTYPUTREF)) && pDispParams && pDispParams->cArgs >= 1) {
                    VARIANT &arg = pDispParams->rgvarg[0];
                    IUnknown *next = (arg.vt == VT_DISPATCH) ? static_cast<IUnknown *>(arg.pdispVal)
                                   : (arg.vt == VT_UNKNOWN) ? arg.punkVal : nullptr;
                    if (next) next->AddRef();
                    if (m_outputStream) m_outputStream->Release();
                    m_outputStream = next;
                } else if (pVarResult && m_outputStream) {
                    IDispatch *disp = nullptr;
                    if (SUCCEEDED(m_outputStream->QueryInterface(IID_IDispatch, reinterpret_cast<void **>(&disp)))) {
                        pVarResult->vt = VT_DISPATCH;
                        pVarResult->pdispVal = disp;
                    }
                }
                return S_OK;
            default:
                // Unmodelled member: succeed with an empty result rather than abort the caller.
                return S_OK;
        }
    }

private:
    LONG m_ref;
    long m_rate;
    USHORT m_volume;
    int m_priority;
    ULONG m_timeout;
    LONG m_streamNum;
    HANDLE m_doneEvent;
    IUnknown *m_outputStream;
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
    HRESULT query(REFIID riid, const GUID &own, void **ppv) {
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

/** ISpeechAudioFormat: remembers the type a game sets and otherwise does nothing. */
class VoxDeckAudioFormat final : public VoxDeckDispatchBase<ISpeechAudioFormatBinary> {
public:
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void **ppv) override {
        return query(riid, IID_ISpeechAudioFormat_Local, ppv);
    }
    HRESULT STDMETHODCALLTYPE get_Type(long *t) override { if (t) *t = m_type; return S_OK; }
    HRESULT STDMETHODCALLTYPE put_Type(long t) override { m_type = t; return S_OK; }
    HRESULT STDMETHODCALLTYPE get_Guid(BSTR *g) override {
        if (g) *g = SysAllocString(L"{C31ADBAE-527F-4FF5-A230-F62BB61FF70C}"); // SPDFID_WaveFormatEx
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE put_Guid(BSTR) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE GetWaveFormatEx(IDispatch **w) override { if (w) *w = nullptr; return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE SetWaveFormatEx(IDispatch *) override { return S_OK; }

    HRESULT STDMETHODCALLTYPE GetIDsOfNames(REFIID, LPOLESTR *names, UINT count, LCID, DISPID *ids) override {
        if (!names || !ids || count == 0) return E_INVALIDARG;
        for (UINT i = 0; i < count; ++i) ids[i] = DISPID_UNKNOWN;
        if (lstrcmpiW(names[0], L"Type") == 0) ids[0] = DISPID_SAFType;
        else if (lstrcmpiW(names[0], L"Guid") == 0) ids[0] = DISPID_SAFGuid;
        else if (lstrcmpiW(names[0], L"GetWaveFormatEx") == 0) ids[0] = DISPID_SAFGetWaveFormatEx;
        else if (lstrcmpiW(names[0], L"SetWaveFormatEx") == 0) ids[0] = DISPID_SAFSetWaveFormatEx;
        else ids[0] = DISPID_VoxDeckIgnored;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Invoke(DISPID id, REFIID, LCID, WORD flags, DISPPARAMS *params,
                                     VARIANT *result, EXCEPINFO *, UINT *) override {
        if (result) VariantInit(result);
        if (id == DISPID_SAFType) {
            if ((flags & DISPATCH_PROPERTYPUT) && params && params->cArgs >= 1) {
                VARIANT v;
                VariantInit(&v);
                if (SUCCEEDED(VariantChangeType(&v, &params->rgvarg[0], 0, VT_I4))) m_type = v.lVal;
            } else if (result) {
                result->vt = VT_I4;
                result->lVal = m_type;
            }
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
        if (IsEqualIID(riid, IID_ISpeechBaseStream_Local)) return query(IID_IDispatch, IID_IDispatch, ppv);
        return query(riid, IID_ISpeechMemoryStream_Local, ppv);
    }
    HRESULT STDMETHODCALLTYPE get_Format(ISpeechAudioFormatBinary **f) override {
        if (!f) return E_POINTER;
        if (!m_format) m_format = new VoxDeckAudioFormat();
        m_format->AddRef();
        *f = m_format;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE putref_Format(ISpeechAudioFormatBinary *) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE Read(VARIANT *buffer, long, long *bytesRead) override {
        if (bytesRead) *bytesRead = 0;
        return buffer ? make_empty_byte_array(buffer) : S_OK;
    }
    HRESULT STDMETHODCALLTYPE Write(VARIANT buffer, long *bytesWritten) override {
        long n = 0;
        if ((buffer.vt & VT_ARRAY) && buffer.parray) {
            LONG lo = 0, hi = -1;
            SafeArrayGetLBound(buffer.parray, 1, &lo);
            SafeArrayGetUBound(buffer.parray, 1, &hi);
            n = hi - lo + 1;
        }
        if (bytesWritten) *bytesWritten = n > 0 ? n : 0;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Seek(VARIANT, long, VARIANT *newPos) override {
        if (newPos) {
            VariantInit(newPos);
            newPos->vt = VT_I4;
            newPos->lVal = 0;
        }
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetData(VARIANT) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE GetData(VARIANT *data) override { return make_empty_byte_array(data); }

    HRESULT STDMETHODCALLTYPE GetIDsOfNames(REFIID, LPOLESTR *names, UINT count, LCID, DISPID *ids) override {
        if (!names || !ids || count == 0) return E_INVALIDARG;
        for (UINT i = 0; i < count; ++i) ids[i] = DISPID_UNKNOWN;
        if (lstrcmpiW(names[0], L"Format") == 0) ids[0] = DISPID_SBSFormat;
        else if (lstrcmpiW(names[0], L"Read") == 0) ids[0] = DISPID_SBSRead;
        else if (lstrcmpiW(names[0], L"Write") == 0) ids[0] = DISPID_SBSWrite;
        else if (lstrcmpiW(names[0], L"Seek") == 0) ids[0] = DISPID_SBSSeek;
        else if (lstrcmpiW(names[0], L"SetData") == 0) ids[0] = DISPID_SMSSetData;
        else if (lstrcmpiW(names[0], L"GetData") == 0) ids[0] = DISPID_SMSGetData;
        else ids[0] = DISPID_VoxDeckIgnored;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Invoke(DISPID id, REFIID, LCID, WORD flags, DISPPARAMS *params,
                                     VARIANT *result, EXCEPINFO *, UINT *) override {
        if (result) VariantInit(result);
        switch (id) {
            case DISPID_SBSFormat:
                if (result && !(flags & (DISPATCH_PROPERTYPUT | DISPATCH_PROPERTYPUTREF))) {
                    ISpeechAudioFormatBinary *f = nullptr;
                    get_Format(&f);
                    result->vt = VT_DISPATCH;
                    result->pdispVal = f;
                }
                return S_OK;
            case DISPID_SBSRead: {
                // Read(Buffer, NumberOfBytes) returns bytes read; Buffer is ByRef (last arg first).
                if (params && params->cArgs >= 2) {
                    VARIANT &buf = params->rgvarg[params->cArgs - 1];
                    if ((buf.vt & VT_BYREF) && (buf.vt & ~VT_BYREF) == VT_VARIANT && buf.pvarVal) {
                        VariantClear(buf.pvarVal);
                        make_empty_byte_array(buf.pvarVal);
                    }
                }
                if (result) { result->vt = VT_I4; result->lVal = 0; }
                return S_OK;
            }
            case DISPID_SBSWrite: {
                long written = 0;
                if (params && params->cArgs >= 1) Write(params->rgvarg[params->cArgs - 1], &written);
                if (result) { result->vt = VT_I4; result->lVal = written; }
                return S_OK;
            }
            case DISPID_SBSSeek:
                if (result) { result->vt = VT_I4; result->lVal = 0; }
                return S_OK;
            case DISPID_SMSGetData:
                return result ? make_empty_byte_array(result) : S_OK;
            default:
                return S_OK;
        }
    }

private:
    VoxDeckAudioFormat *m_format = nullptr;
};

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
