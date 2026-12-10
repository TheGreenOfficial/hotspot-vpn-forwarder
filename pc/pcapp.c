/* VPN Forwarder - Windows companion. One button, lives in the system tray.
 * Finds the phone automatically (it is this PC's gateway on the phone's hotspot),
 * switches the Windows proxy to it, and shows the IP the internet sees. */
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <windows.h>
#include <iphlpapi.h>
#include <wininet.h>
#include <shellapi.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>

#define PORT 8282
#define ID_BTN 1
#define WM_STATE (WM_APP + 1)
#define WM_TRAY  (WM_APP + 2)
#define CMD_OPEN 101
#define CMD_TOGGLE 102
#define CMD_EXIT 103
#define KEY "Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"

static HWND hMain, hBtn, hStatus, hSub;
static HFONT fBig, fMid, fSmall;
static HBRUSH bgBrush;
static HICON hIconBig, hIconSmall;
static volatile int wantOn = 0;      /* user pressed TURN ON; we keep it working / restore it */
static volatile int lostSince = 0;
static NOTIFYICONDATAA nid;
static UINT wmTaskbar;
static char gw[64];
static char exitIp[64];
static volatile int phoneUp = 0, proxyOn = 0, proxyOther = 0, exitState = 0; /* 0 unknown 1 ok 2 failed */
static volatile int quitting = 0;

/* ---------- networking helpers ---------- */
static SOCKET dial(const char *ip, int ms) {
    SOCKET s = socket(AF_INET, SOCK_STREAM, 0);
    if (s == INVALID_SOCKET) return INVALID_SOCKET;
    u_long nb = 1; ioctlsocket(s, FIONBIO, &nb);
    struct sockaddr_in a; memset(&a, 0, sizeof a);
    a.sin_family = AF_INET; a.sin_port = htons(PORT); a.sin_addr.s_addr = inet_addr(ip);
    connect(s, (struct sockaddr *)&a, sizeof a);
    fd_set w; FD_ZERO(&w); FD_SET(s, &w);
    struct timeval tv = { ms / 1000, (ms % 1000) * 1000 };
    if (select(0, NULL, &w, NULL, &tv) <= 0) { closesocket(s); return INVALID_SOCKET; }
    nb = 0; ioctlsocket(s, FIONBIO, &nb);
    return s;
}

static int reachable(const char *ip) {
    SOCKET s = dial(ip, 700);
    if (s == INVALID_SOCKET) return 0;
    closesocket(s);
    return 1;
}

static void findPhone(void) {
    char cand[16][64]; int n = 0;
    ULONG len = 0; GetAdaptersInfo(NULL, &len);
    IP_ADAPTER_INFO *a = (IP_ADAPTER_INFO *)malloc(len ? len : 1);
    if (a && GetAdaptersInfo(a, &len) == NO_ERROR) {
        for (IP_ADAPTER_INFO *p = a; p && n < 16; p = p->Next) {
            const char *g = p->GatewayList.IpAddress.String;
            if (g[0] && strcmp(g, "0.0.0.0") != 0) { strncpy(cand[n], g, 63); cand[n][63] = 0; n++; }
        }
    }
    free(a);
    phoneUp = 0; gw[0] = 0;
    for (int i = 0; i < n; i++) if (reachable(cand[i])) { strcpy(gw, cand[i]); phoneUp = 1; return; }
    if (n) strcpy(gw, cand[0]);
}

/* ask the phone's proxy for our public IP: proves internet works THROUGH the phone/VPN */
static void testExit(void) {
    exitIp[0] = 0;
    SOCKET s = dial(gw, 1500);
    if (s == INVALID_SOCKET) { exitState = 2; return; }
    DWORD to = 9000; setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (char *)&to, sizeof to);
    const char *req = "GET http://api.ipify.org/ HTTP/1.1\r\nHost: api.ipify.org\r\nConnection: close\r\n\r\n";
    send(s, req, (int)strlen(req), 0);
    char buf[1024]; int tot = 0, n;
    while (tot < (int)sizeof buf - 1 && (n = recv(s, buf + tot, sizeof buf - 1 - tot, 0)) > 0) tot += n;
    buf[tot] = 0; closesocket(s);
    char *body = strstr(buf, "\r\n\r\n");
    if (strncmp(buf, "HTTP/1.1 200", 12) == 0 && body) {
        body += 4; while (*body == ' ' || *body == '\r' || *body == '\n') body++;
        int i = 0; while (body[i] && body[i] != '\r' && body[i] != '\n' && i < 60) { exitIp[i] = body[i]; i++; }
        exitIp[i] = 0;
        exitState = i > 0 ? 1 : 2;
    } else exitState = 2;
}

/* ---------- Windows proxy ---------- */
static void readProxy(void) {
    HKEY k; DWORD en = 0, sz = sizeof en; char srv[256] = ""; DWORD ssz = sizeof srv;
    proxyOn = proxyOther = 0;
    if (RegOpenKeyExA(HKEY_CURRENT_USER, KEY, 0, KEY_READ, &k) != ERROR_SUCCESS) return;
    RegQueryValueExA(k, "ProxyEnable", NULL, NULL, (BYTE *)&en, &sz);
    RegQueryValueExA(k, "ProxyServer", NULL, NULL, (BYTE *)srv, &ssz);
    RegCloseKey(k);
    if (en) { if (strstr(srv, ":8282")) proxyOn = 1; else proxyOther = 1; }
}

static void notifyIE(void) {
    InternetSetOptionA(NULL, INTERNET_OPTION_SETTINGS_CHANGED, NULL, 0);
    InternetSetOptionA(NULL, INTERNET_OPTION_REFRESH, NULL, 0);
}

static void setProxy(int on) {
    HKEY k;
    if (RegOpenKeyExA(HKEY_CURRENT_USER, KEY, 0, KEY_SET_VALUE, &k) != ERROR_SUCCESS) return;
    DWORD en = on ? 1 : 0;
    if (on) {
        char srv[96]; sprintf(srv, "%s:%d", gw, PORT);
        const char *bypass = "localhost;127.*;10.*;172.16.*;172.17.*;172.18.*;172.19.*;172.2*;172.30.*;172.31.*;192.168.*;<local>";
        RegSetValueExA(k, "ProxyServer", 0, REG_SZ, (const BYTE *)srv, (DWORD)strlen(srv) + 1);
        RegSetValueExA(k, "ProxyOverride", 0, REG_SZ, (const BYTE *)bypass, (DWORD)strlen(bypass) + 1);
        RegDeleteValueA(k, "AutoConfigURL");
    }
    RegSetValueExA(k, "ProxyEnable", 0, REG_DWORD, (const BYTE *)&en, sizeof en);
    RegCloseKey(k);
    notifyIE();
}

static int currentServerMatches(void) {
    HKEY k; char srv[256] = ""; DWORD ssz = sizeof srv; char want[96];
    sprintf(want, "%s:%d", gw, PORT);
    if (RegOpenKeyExA(HKEY_CURRENT_USER, KEY, 0, KEY_READ, &k) != ERROR_SUCCESS) return 1;
    RegQueryValueExA(k, "ProxyServer", NULL, NULL, (BYTE *)srv, &ssz);
    RegCloseKey(k);
    return strcmp(srv, want) == 0;
}

static DWORD WINAPI worker(LPVOID p) {
    int loop = 0;
    for (;;) {
        findPhone(); readProxy();
        /* phone's hotspot address changed (VPN start can do that)? follow it automatically */
        if (proxyOn && phoneUp && !currentServerMatches()) { setProxy(1); readProxy(); }
        if (phoneUp) { if (loop % 4 == 0) testExit(); } else { exitState = 0; exitIp[0] = 0; }
        /* never leave the PC without internet: if the phone stops answering, switch the proxy off by itself
           and switch it back on the moment the phone answers again */
        if (wantOn) {
            if (!phoneUp) {
                if (!lostSince) lostSince = (int)(GetTickCount() / 1000);
                if (proxyOn && (int)(GetTickCount() / 1000) - lostSince >= 6) { setProxy(0); readProxy(); }
            } else {
                lostSince = 0;
                if (!proxyOn) { setProxy(1); readProxy(); }
            }
        }
        loop++;
        PostMessage(hMain, WM_STATE, 0, 0);
        Sleep(1500);
    }
    return 0;
}

/* ---------- tray ---------- */
static void trayAdd(void) {
    memset(&nid, 0, sizeof nid);
    nid.cbSize = sizeof nid; nid.hWnd = hMain; nid.uID = 1;
    nid.uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP;
    nid.uCallbackMessage = WM_TRAY;
    nid.hIcon = hIconSmall ? hIconSmall : LoadIcon(NULL, IDI_APPLICATION);
    strcpy(nid.szTip, "VPN Forwarder");
    Shell_NotifyIconA(NIM_ADD, &nid);
}

static void trayTip(const char *t) {
    strncpy(nid.szTip, t, sizeof nid.szTip - 1); nid.szTip[sizeof nid.szTip - 1] = 0;
    nid.uFlags = NIF_TIP; Shell_NotifyIconA(NIM_MODIFY, &nid);
}

static void showMain(void) { ShowWindow(hMain, SW_SHOW); ShowWindow(hMain, SW_RESTORE); SetForegroundWindow(hMain); }

static void toggleProxy(void) {
    if (proxyOn || proxyOther) { wantOn = 0; setProxy(0); }
    else if (phoneUp) { wantOn = 1; setProxy(1); }
    readProxy(); SendMessage(hMain, WM_STATE, 0, 0);
}

static void doExit(void) {
    quitting = 1; wantOn = 0;
    if (proxyOn || proxyOther) setProxy(0);     /* never leave Windows pointing at a phone that is gone */
    Shell_NotifyIconA(NIM_DELETE, &nid);
    DestroyWindow(hMain);
}

static void refreshUi(void) {
    const char *st; char sub[400];
    int off = proxyOn || proxyOther;
    if (off && phoneUp && exitState == 1) { st = "VPN is ON for this PC"; sprintf(sub, "The internet sees you as:\r\n%s", exitIp); }
    else if (off && phoneUp && exitState == 2) { st = "Connected, but no internet"; strcpy(sub, "Phone found, but the internet isn't answering through it.\r\nIs the VPN connected on the phone?"); }
    else if (off && phoneUp) { st = "Checking..."; strcpy(sub, "Testing your connection through the phone."); }
    else if (wantOn && !phoneUp) { st = "Phone not reachable"; strcpy(sub, "Your internet was switched back to normal.\r\nIt reconnects by itself when the phone answers."); }
    else if (off)           { st = "Phone not found!"; strcpy(sub, "Proxy is ON but the phone isn't answering.\r\nPress the button to turn it OFF."); }
    else if (phoneUp)       { st = "Phone found"; strcpy(sub, "Press the button to use your phone's VPN."); }
    else                    { st = "Looking for your phone..."; strcpy(sub, "1. Connect this PC to your phone's hotspot\r\n2. Open the phone app and press START"); }
    SetWindowTextA(hStatus, st);
    SetWindowTextA(hSub, sub);
    EnableWindow(hBtn, proxyOn || proxyOther || phoneUp);
    InvalidateRect(hBtn, NULL, TRUE);
    char tip[64];
    sprintf(tip, "VPN Forwarder - %s", st); trayTip(tip);
}

static LRESULT CALLBACK proc(HWND h, UINT m, WPARAM w, LPARAM l) {
    if (m == wmTaskbar) { trayAdd(); return 0; }       /* explorer restarted */
    switch (m) {
    case WM_CREATE: {
        hMain = h;
        bgBrush = CreateSolidBrush(RGB(245, 247, 250));
        fBig = CreateFontA(-30, 0, 0, 0, FW_BOLD, 0, 0, 0, 0, 0, 0, CLEARTYPE_QUALITY, 0, "Segoe UI");
        fMid = CreateFontA(-20, 0, 0, 0, FW_SEMIBOLD, 0, 0, 0, 0, 0, 0, CLEARTYPE_QUALITY, 0, "Segoe UI");
        fSmall = CreateFontA(-15, 0, 0, 0, FW_NORMAL, 0, 0, 0, 0, 0, 0, CLEARTYPE_QUALITY, 0, "Segoe UI");
        hStatus = CreateWindowA("STATIC", "", WS_CHILD | WS_VISIBLE | SS_CENTER, 10, 18, 350, 30, h, NULL, NULL, NULL);
        hBtn = CreateWindowA("BUTTON", "", WS_CHILD | WS_VISIBLE | BS_OWNERDRAW, 40, 62, 290, 90, h, (HMENU)ID_BTN, NULL, NULL);
        hSub = CreateWindowA("STATIC", "", WS_CHILD | WS_VISIBLE | SS_CENTER, 15, 172, 340, 70, h, NULL, NULL, NULL);
        SendMessage(hStatus, WM_SETFONT, (WPARAM)fMid, TRUE);
        SendMessage(hSub, WM_SETFONT, (WPARAM)fSmall, TRUE);
        trayAdd();
        CreateThread(NULL, 0, worker, NULL, 0, NULL);
        return 0; }
    case WM_STATE: refreshUi(); return 0;
    case WM_COMMAND:
        if (LOWORD(w) == ID_BTN || LOWORD(w) == CMD_TOGGLE) toggleProxy();
        else if (LOWORD(w) == CMD_OPEN) showMain();
        else if (LOWORD(w) == CMD_EXIT) doExit();
        return 0;
    case WM_SYSCOMMAND:
        if ((w & 0xFFF0) == SC_MINIMIZE) { ShowWindow(h, SW_HIDE); return 0; }   /* minimize -> tray */
        break;
    case WM_CLOSE:
        if (!quitting) { doExit(); return 0; }                                  /* X = really close */
        break;
    case WM_TRAY:
        if (l == WM_LBUTTONUP || l == WM_LBUTTONDBLCLK) showMain();
        else if (l == WM_RBUTTONUP) {
            HMENU mn = CreatePopupMenu();
            AppendMenuA(mn, MF_STRING, CMD_OPEN, "Open");
            AppendMenuA(mn, MF_STRING, CMD_TOGGLE, (proxyOn || proxyOther) ? "Turn OFF" : "Turn ON");
            AppendMenuA(mn, MF_SEPARATOR, 0, NULL);
            AppendMenuA(mn, MF_STRING, CMD_EXIT, "Exit");
            POINT pt; GetCursorPos(&pt);
            SetForegroundWindow(h);
            TrackPopupMenu(mn, TPM_RIGHTBUTTON, pt.x, pt.y, 0, h, NULL);
            PostMessage(h, WM_NULL, 0, 0);
            DestroyMenu(mn);
        }
        return 0;
    case WM_DRAWITEM: {
        DRAWITEMSTRUCT *d = (DRAWITEMSTRUCT *)l;
        int off = proxyOn || proxyOther;
        COLORREF c = !(off || phoneUp) ? RGB(120, 128, 140) : off ? RGB(220, 70, 70) : RGB(30, 190, 150);
        HBRUSH b = CreateSolidBrush(c); FillRect(d->hDC, &d->rcItem, b); DeleteObject(b);
        SetBkMode(d->hDC, TRANSPARENT); SetTextColor(d->hDC, RGB(255, 255, 255));
        SelectObject(d->hDC, fBig);
        const char *t = !(off || phoneUp) ? "WAITING..." : off ? "TURN OFF" : "TURN ON";
        DrawTextA(d->hDC, t, -1, &d->rcItem, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
        return TRUE; }
    case WM_CTLCOLORSTATIC: SetBkColor((HDC)w, RGB(245, 247, 250)); SetTextColor((HDC)w, RGB(30, 41, 59)); return (LRESULT)bgBrush;
    case WM_DESTROY: PostQuitMessage(0); return 0;
    }
    return DefWindowProc(h, m, w, l);
}

int WINAPI WinMain(HINSTANCE hi, HINSTANCE hp, LPSTR cmd, int show) {
    HANDLE mx = CreateMutexA(NULL, TRUE, "VpnForwarderPcSingleton");
    if (GetLastError() == ERROR_ALREADY_EXISTS) {             /* already running in the tray: bring it up */
        HWND o = FindWindowA("VpnFwdPc", NULL);
        if (o) { ShowWindow(o, SW_SHOW); ShowWindow(o, SW_RESTORE); SetForegroundWindow(o); }
        return 0;
    }
    WSADATA wd; WSAStartup(MAKEWORD(2, 2), &wd);
    wmTaskbar = RegisterWindowMessageA("TaskbarCreated");
    WNDCLASSA wc; memset(&wc, 0, sizeof wc);
    wc.lpfnWndProc = proc; wc.hInstance = hi; wc.lpszClassName = "VpnFwdPc";
    wc.hCursor = LoadCursor(NULL, IDC_ARROW); wc.hbrBackground = CreateSolidBrush(RGB(245, 247, 250));
    hIconBig = (HICON)LoadImageA(hi, MAKEINTRESOURCEA(1), IMAGE_ICON, GetSystemMetrics(SM_CXICON), GetSystemMetrics(SM_CYICON), 0);
    hIconSmall = (HICON)LoadImageA(hi, MAKEINTRESOURCEA(1), IMAGE_ICON, GetSystemMetrics(SM_CXSMICON), GetSystemMetrics(SM_CYSMICON), 0);
    wc.hIcon = hIconBig;
    RegisterClassA(&wc);
    int W = 385, H = 300;
    HWND h = CreateWindowA("VpnFwdPc", "VPN Forwarder", WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX,
        (GetSystemMetrics(SM_CXSCREEN) - W) / 2, (GetSystemMetrics(SM_CYSCREEN) - H) / 2, W, H, NULL, NULL, hi, NULL);
    SendMessage(h, WM_SETICON, ICON_SMALL, (LPARAM)hIconSmall);
    SendMessage(h, WM_SETICON, ICON_BIG, (LPARAM)hIconBig);
    ShowWindow(h, show); UpdateWindow(h);
    MSG m; while (GetMessage(&m, NULL, 0, 0)) { TranslateMessage(&m); DispatchMessage(&m); }
    ReleaseMutex(mx);
    return 0;
}
