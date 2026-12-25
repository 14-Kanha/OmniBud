using System.Diagnostics;
using System.Runtime.InteropServices;
using Windows.Media.Control;

namespace OmniBud.Windows;

/// <summary>
/// Registers global Windows hotkeys (Ctrl+Alt+Space/Right/Left) via Win32 RegisterHotKey
/// and optionally forwards hardware media keys to Android when no local Windows media session is playing.
/// </summary>
public sealed class HotkeyManager : NativeWindow, IDisposable
{
    private const int WmHotkey = 0x0312;
    private const uint ModAlt = 0x0001;
    private const uint ModControl = 0x0002;
    private const uint ModNoRepeat = 0x4000;

    private const int HotkeyPlayPause = 1;
    private const int HotkeyNext = 2;
    private const int HotkeyPrevious = 3;

    private const int WhKeyboardLl = 13;
    private const int WmKeyDown = 0x0100;
    private const int WmSysKeyDown = 0x0104;

    private const int VkMediaNextTrack = 0xB0;
    private const int VkMediaPrevTrack = 0xB1;
    private const int VkMediaPlayPause = 0xB3;

    private readonly Func<bool> _shouldForwardMediaKeys;
    private readonly Func<bool> _hotkeysEnabled;
    private readonly LowLevelKeyboardProc _hookProc;
    private IntPtr _keyboardHook = IntPtr.Zero;
    private GlobalSystemMediaTransportControlsSessionManager? _gsmtcManager;
    private volatile bool _localWindowsMediaPlaying;
    private bool _disposed;

    public event Action<string>? MediaCommandTriggered;

    public HotkeyManager(Func<bool> shouldForwardMediaKeys, Func<bool>? hotkeysEnabled = null)
    {
        _shouldForwardMediaKeys = shouldForwardMediaKeys;
        _hotkeysEnabled = hotkeysEnabled ?? (() => true);
        _hookProc = HookCallback;

        CreateHandle(new CreateParams());
        RegisterHotKey(Handle, HotkeyPlayPause, ModControl | ModAlt | ModNoRepeat, (uint)Keys.Space);
        RegisterHotKey(Handle, HotkeyNext, ModControl | ModAlt | ModNoRepeat, (uint)Keys.Right);
        RegisterHotKey(Handle, HotkeyPrevious, ModControl | ModAlt | ModNoRepeat, (uint)Keys.Left);

        InstallMediaKeyHook();
        _ = InitGsmtcWatcherAsync();
    }

    private async Task InitGsmtcWatcherAsync()
    {
        try
        {
            _gsmtcManager = await GlobalSystemMediaTransportControlsSessionManager.RequestAsync();
            _gsmtcManager.SessionsChanged += (_, _) => UpdateLocalMediaState();
            _gsmtcManager.CurrentSessionChanged += (_, _) => UpdateLocalMediaState();
            UpdateLocalMediaState();

            // Periodically refresh local playing state without blocking WH_KEYBOARD_LL hook thread.
            while (!_disposed)
            {
                await Task.Delay(1000).ConfigureAwait(false);
                UpdateLocalMediaState();
            }
        }
        catch
        {
            _localWindowsMediaPlaying = false;
        }
    }

    private void UpdateLocalMediaState()
    {
        try
        {
            var manager = _gsmtcManager;
            if (manager == null)
            {
                _localWindowsMediaPlaying = false;
                return;
            }

            foreach (var session in manager.GetSessions())
            {
                var info = session.GetPlaybackInfo();
                if (info?.PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing)
                {
                    _localWindowsMediaPlaying = true;
                    return;
                }
            }
            _localWindowsMediaPlaying = false;
        }
        catch
        {
            _localWindowsMediaPlaying = false;
        }
    }

    private void InstallMediaKeyHook()
    {
        try
        {
            using var curProcess = Process.GetCurrentProcess();
            using var curModule = curProcess.MainModule;
            var moduleHandle = GetModuleHandle(curModule?.ModuleName);
            _keyboardHook = SetWindowsHookEx(WhKeyboardLl, _hookProc, moduleHandle, 0);
        }
        catch
        {
            _keyboardHook = IntPtr.Zero;
        }
    }

    private IntPtr HookCallback(int nCode, IntPtr wParam, IntPtr lParam)
    {
        if (nCode >= 0 &&
            (wParam == (IntPtr)WmKeyDown || wParam == (IntPtr)WmSysKeyDown) &&
            _shouldForwardMediaKeys() &&
            !_localWindowsMediaPlaying)
        {
            var vkCode = Marshal.ReadInt32(lParam);
            var cmd = vkCode switch
            {
                VkMediaPlayPause => "play_pause",
                VkMediaNextTrack => "next",
                VkMediaPrevTrack => "previous",
                _ => null
            };

            if (cmd != null)
            {
                // Dispatch off the low-level hook thread to avoid OS hook timeouts.
                ThreadPool.QueueUserWorkItem(_ => MediaCommandTriggered?.Invoke(cmd));
                return (IntPtr)1;
            }
        }

        return CallNextHookEx(_keyboardHook, nCode, wParam, lParam);
    }

    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WmHotkey && _hotkeysEnabled())
        {
            var cmd = m.WParam.ToInt32() switch
            {
                HotkeyPlayPause => "play_pause",
                HotkeyNext => "next",
                HotkeyPrevious => "previous",
                _ => null
            };
            if (cmd != null)
            {
                MediaCommandTriggered?.Invoke(cmd);
            }
        }
        base.WndProc(ref m);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;

        try
        {
            UnregisterHotKey(Handle, HotkeyPlayPause);
            UnregisterHotKey(Handle, HotkeyNext);
            UnregisterHotKey(Handle, HotkeyPrevious);
        }
        catch { }

        if (_keyboardHook != IntPtr.Zero)
        {
            try { UnhookWindowsHookEx(_keyboardHook); } catch { }
            _keyboardHook = IntPtr.Zero;
        }

        DestroyHandle();
    }

    private delegate IntPtr LowLevelKeyboardProc(int nCode, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool UnregisterHotKey(IntPtr hWnd, int id);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr SetWindowsHookEx(int idHook, LowLevelKeyboardProc lpfn, IntPtr hMod, uint dwThreadId);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool UnhookWindowsHookEx(IntPtr hhk);

    [DllImport("user32.dll")]
    private static extern IntPtr CallNextHookEx(IntPtr hhk, int nCode, IntPtr wParam, IntPtr lParam);

    [DllImport("kernel32.dll", CharSet = CharSet.Auto)]
    private static extern IntPtr GetModuleHandle(string? lpModuleName);
}
