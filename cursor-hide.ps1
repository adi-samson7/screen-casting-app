# Hides the mouse pointer while it's still, on this PC and in the cast, until stdin closes. server.js starts it while a
# cast runs.
#
# Why this way: the screen capture (Chromium) draws the pointer itself, from its own copy of the pointer's image, which it
# re-reads only when the pointer changes to another one. Measured:
#   - a window hiding the pointer with "cursor: none" (like a full-screen video player): the arrow is still in the capture;
#   - a window with a transparent pointer under the mouse: nothing is drawn;
#   - a transparent window kept under the pointer also caught clicks (Chromium ignored the copies sent on), so nothing
#     stays under the pointer here.
# How: after a few seconds without movement (and no button held), the standard pointers are made transparent, and a tiny
# invisible window is flashed under the pointer for 0.15 s. That change makes the capture re-read the pointer, now
# transparent. On the next movement the user's pointers are put back and the window is flashed again, so the capture
# re-reads the real pointer. The user's pointers always come back: when the cast ends, when Nav Cast exits or crashes
# (stdin closes), on an error, and at Nav Cast's start (-Restore), in case this process was killed while they were hidden.
param([int]$IdleMs = 3000, [switch]$Restore)

Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using System.Threading;

public static class NavCastPointer {
    delegate IntPtr WndProc(IntPtr h, uint msg, IntPtr w, IntPtr l);
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct WNDCLASSEX { public uint cbSize, style; public WndProc lpfnWndProc; public int cbClsExtra, cbWndExtra;
        public IntPtr hInstance, hIcon, hCursor, hbrBackground; public string lpszMenuName, lpszClassName; public IntPtr hIconSm; }
    [StructLayout(LayoutKind.Sequential)] public struct POINT { public int X, Y; }
    [StructLayout(LayoutKind.Sequential)] struct MSG { public IntPtr hwnd; public uint message; public IntPtr wParam, lParam; public uint time; public POINT pt; }

    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern ushort RegisterClassEx(ref WNDCLASSEX c);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern IntPtr CreateWindowEx(uint ex, string cls, string name, uint style,
        int x, int y, int w, int h, IntPtr parent, IntPtr menu, IntPtr inst, IntPtr param);
    [DllImport("user32.dll")] static extern IntPtr DefWindowProc(IntPtr h, uint msg, IntPtr w, IntPtr l);
    [DllImport("user32.dll")] static extern bool SetLayeredWindowAttributes(IntPtr h, uint key, byte alpha, uint flags);
    [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr h, IntPtr after, int x, int y, int w, int hgt, uint flags);
    [DllImport("user32.dll")] static extern bool ShowWindow(IntPtr h, int cmd);
    [DllImport("user32.dll")] static extern bool GetCursorPos(out POINT p);
    [DllImport("user32.dll")] static extern IntPtr CreateCursor(IntPtr inst, int x, int y, int w, int h, byte[] andMask, byte[] xorMask);
    [DllImport("user32.dll")] static extern bool SetSystemCursor(IntPtr cursor, uint id);
    [DllImport("user32.dll")] static extern bool SystemParametersInfo(uint action, uint param, IntPtr pv, uint winIni);
    [DllImport("user32.dll")] static extern int GetMessage(out MSG m, IntPtr h, uint min, uint max);
    [DllImport("user32.dll")] static extern bool TranslateMessage(ref MSG m);
    [DllImport("user32.dll")] static extern IntPtr DispatchMessage(ref MSG m);
    [DllImport("user32.dll")] static extern IntPtr SetTimer(IntPtr h, IntPtr id, uint ms, IntPtr fn);
    [DllImport("user32.dll")] static extern void PostQuitMessage(int code);
    [DllImport("user32.dll")] static extern short GetAsyncKeyState(int key);
    [DllImport("user32.dll")] static extern bool SetProcessDPIAware();
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)] static extern IntPtr GetModuleHandle(string name);

    const uint WS_POPUP = 0x80000000, WS_EX_LAYERED = 0x80000, WS_EX_TOPMOST = 0x8, WS_EX_TOOLWINDOW = 0x80, WS_EX_NOACTIVATE = 0x8000000;
    const uint WM_MOUSEACTIVATE = 0x21, WM_TIMER = 0x113, WM_LBUTTONDOWN = 0x201, WM_RBUTTONDOWN = 0x204, WM_MBUTTONDOWN = 0x207,
        WM_MOUSEWHEEL = 0x20A, WM_XBUTTONDOWN = 0x20B, WM_MOUSEHWHEEL = 0x20E;
    const uint SWP_NOACTIVATE = 0x10, SWP_SHOWWINDOW = 0x40;
    const int SIZE = 8, TICK_MS = 50, FLASH_TICKS = 3;          // the flash: 3 x 50 ms = 0.15 s, several captured frames
    static readonly IntPtr HWND_TOPMOST = new IntPtr(-1);
    // the standard pointers: arrow, text, busy, cross, up arrow, the four resize arrows, move, not allowed, hand,
    // arrow + busy, help
    static readonly uint[] Ids = { 32512, 32513, 32514, 32515, 32516, 32642, 32643, 32644, 32645, 32646, 32648, 32649, 32650, 32651 };
    static readonly WndProc proc = Proc;                          // kept referenced: Windows calls it
    static byte[] andMask, xorMask;
    static IntPtr win;
    static bool hidden;
    static volatile bool stop;
    static int flashLeft;
    static POINT still;
    static DateTime stillSince;
    static int idleMs;

    static IntPtr Transparent() { return CreateCursor(GetModuleHandle(null), 0, 0, 32, 32, andMask, xorMask); }

    // SPI_SETCURSORS: reload the user's own pointer scheme from their settings
    public static void ShowPointers() { SystemParametersInfo(0x57, 0, IntPtr.Zero, 0); }
    static void HidePointers() { foreach (var id in Ids) SetSystemCursor(Transparent(), id); }   // SetSystemCursor takes ownership

    static void Flash(POINT p) {
        SetWindowPos(win, HWND_TOPMOST, p.X - SIZE / 2, p.Y - SIZE / 2, SIZE, SIZE, SWP_NOACTIVATE | SWP_SHOWWINDOW);
        flashLeft = FLASH_TICKS;
    }
    static void EndFlash() { flashLeft = 0; ShowWindow(win, 0); }

    static bool ButtonHeld() {
        foreach (int vk in new[] { 1, 2, 4, 5, 6 }) if ((GetAsyncKeyState(vk) & 0x8000) != 0) return true;   // L, R, middle, X1, X2
        return false;
    }

    static IntPtr Proc(IntPtr h, uint msg, IntPtr w, IntPtr l) {
        switch (msg) {
            case WM_MOUSEACTIVATE: return new IntPtr(3);          // MA_NOACTIVATE: never take the focus
            case WM_LBUTTONDOWN: case WM_RBUTTONDOWN: case WM_MBUTTONDOWN: case WM_XBUTTONDOWN:
            case WM_MOUSEWHEEL: case WM_MOUSEHWHEEL: EndFlash(); return IntPtr.Zero;   // clicked in the 0.15 s: step aside
            case WM_TIMER: Tick(); return IntPtr.Zero;
        }
        return DefWindowProc(h, msg, w, l);
    }

    static void Tick() {
        if (stop) { EndFlash(); if (hidden) { ShowPointers(); hidden = false; } PostQuitMessage(0); return; }
        if (flashLeft > 0 && --flashLeft == 0) ShowWindow(win, 0);
        POINT p; GetCursorPos(out p);
        if (p.X != still.X || p.Y != still.Y) {
            still = p; stillSince = DateTime.UtcNow;
            if (hidden) { ShowPointers(); hidden = false; Flash(p); Console.WriteLine("shown"); }
        } else if (!hidden && (DateTime.UtcNow - stillSince).TotalMilliseconds > idleMs && !ButtonHeld()) {
            HidePointers(); hidden = true; Flash(p); Console.WriteLine("hidden");
        }
    }

    public static void Run(int idle) {
        idleMs = idle;
        SetProcessDPIAware();                                     // pointer and window positions in the same (real) pixels
        andMask = new byte[128];                                  // 32 x 32, 1 bit per pixel: all 1 = fully transparent
        for (int i = 0; i < andMask.Length; i++) andMask[i] = 0xFF;
        xorMask = new byte[128];
        IntPtr inst = GetModuleHandle(null);
        var wc = new WNDCLASSEX();
        wc.cbSize = (uint)Marshal.SizeOf(typeof(WNDCLASSEX));
        wc.lpfnWndProc = proc;
        wc.hInstance = inst;
        wc.hCursor = Transparent();
        wc.lpszClassName = "NavCastPointerFlash";
        RegisterClassEx(ref wc);
        win = CreateWindowEx(WS_EX_LAYERED | WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE, wc.lpszClassName, "",
            WS_POPUP, 0, 0, SIZE, SIZE, IntPtr.Zero, IntPtr.Zero, inst, IntPtr.Zero);
        SetLayeredWindowAttributes(win, 0, 1, 2);                 // LWA_ALPHA, 1/255: invisible
        var reader = new Thread(() => { try { while (Console.In.Read() != -1) { } } catch { } stop = true; });
        reader.IsBackground = true;
        reader.Start();
        GetCursorPos(out still);
        stillSince = DateTime.UtcNow;
        SetTimer(win, new IntPtr(1), TICK_MS, IntPtr.Zero);
        try {
            MSG m;
            while (GetMessage(out m, IntPtr.Zero, 0, 0) > 0) { TranslateMessage(ref m); DispatchMessage(ref m); }
        } finally {
            if (hidden) ShowPointers();
        }
    }
}
'@

if ($Restore) { [NavCastPointer]::ShowPointers(); exit }
[NavCastPointer]::Run($IdleMs)
