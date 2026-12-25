using System.Drawing;
using System.Windows;
using Microsoft.Win32;
using Forms = System.Windows.Forms;

namespace OmniBud.Windows;

internal static class Program
{
    private static Mutex? _singleInstanceMutex;

    [STAThread]
    static void Main()
    {
        _singleInstanceMutex = new Mutex(true, "OmniBud.Windows.SingleInstance", out var createdNew);
        if (!createdNew) return;

        // Host WPF flyout cleanly alongside WinForms NotifyIcon / NativeWindow hotkeys.
        var wpfApp = new System.Windows.Application
        {
            ShutdownMode = ShutdownMode.OnExplicitShutdown
        };

        using var context = new OmniBudTrayContext(wpfApp);

        AppDomain.CurrentDomain.ProcessExit += (_, _) => context.EmergencyRestoreSpeakers();
        AppDomain.CurrentDomain.UnhandledException += (_, _) => context.EmergencyRestoreSpeakers();

        wpfApp.Run();
    }
}

internal sealed class OmniBudTrayContext : IDisposable
{
    private const string RunKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string RunValueName = "OmniBud";

    private readonly System.Windows.Application _wpfApp;
    private readonly AppConfig _config;
    private readonly EndpointController _endpointController;
    private readonly AudioStreamer _audioStreamer;
    private readonly WebSocketServer _wsServer;
    private readonly DiscoveryService _discovery;
    private readonly HotkeyManager _hotkeyManager;
    private readonly TrayFlyoutWindow _flyout;
    private readonly Forms.NotifyIcon _trayIcon;
    private readonly Icon _idleIcon;
    private readonly Icon _activeIcon;
    private readonly System.Threading.Timer _perAppRefreshTimer;
    private AudioSwitchingMode _currentMode;

    public OmniBudTrayContext(System.Windows.Application wpfApp)
    {
        _wpfApp = wpfApp;
        _config = AppConfig.Load();
        _endpointController = new EndpointController();
        _currentMode = _endpointController.ResolveStartupMode(_config.PreferredSwitchingMode);
        var hasCable = _endpointController.IsVbCableAvailable();

        ApplyStartWithWindows(_config.StartWithWindows);

        _idleIcon = TrayIconRenderer.CreateTrayIcon(active: false, size: 32);
        _activeIcon = TrayIconRenderer.CreateTrayIcon(active: true, size: 32);

        _audioStreamer = new AudioStreamer(_endpointController);
        _wsServer = new WebSocketServer(_config);
        _discovery = new DiscoveryService(_config.PcId, Environment.MachineName);
        _hotkeyManager = new HotkeyManager(
            shouldForwardMediaKeys: () => _config.ForwardHardwareMediaKeys && _wsServer.IsClientConnected,
            hotkeysEnabled: () => _config.GlobalHotkeysEnabled && _wsServer.IsClientConnected);

        _flyout = new TrayFlyoutWindow(
            _config.StreamGain,
            _currentMode,
            hasCable,
            _config.AutoDuckingEnabled,
            _config.GlobalHotkeysEnabled,
            _config.ForwardHardwareMediaKeys,
            _config.StartWithWindows,
            _config.PerAppRoutingEnabled,
            _config.RoutedAppProcessNames);

        _perAppRefreshTimer = new System.Threading.Timer(_ =>
        {
            if (_audioStreamer.IsStreaming && _config.PerAppRoutingEnabled && _currentMode == AudioSwitchingMode.VirtualCable)
            {
                _endpointController.UpdatePerAppRoutes(_config.RoutedAppProcessNames);
            }
        }, null, 2000, 2000);

        // Wire WPF flyout events
        _flyout.MediaCommandRequested += cmd => _ = _wsServer.SendMediaCommandAsync(cmd);
        _flyout.PcStreamGainChanged += gain =>
        {
            _config.StreamGain = Math.Clamp(gain, 0f, 1f);
            _config.Save();
            _ = _wsServer.SendStreamGainAsync(_config.StreamGain);
        };
        _flyout.PhoneVolumeChanged += vol => _ = _wsServer.SendPhoneVolumeAsync(vol);
        _flyout.AutoDuckingChanged += enabled =>
        {
            _config.AutoDuckingEnabled = enabled;
            _config.Save();
            _ = _wsServer.SendAutoDuckingAsync(enabled);
        };
        _flyout.GlobalHotkeysChanged += enabled =>
        {
            _config.GlobalHotkeysEnabled = enabled;
            _config.Save();
        };
        _flyout.SwitchingModeSelected += SwitchMode;
        _flyout.PerAppRoutingToggled += enabled =>
        {
            _config.PerAppRoutingEnabled = enabled;
            _config.Save();
            if (_audioStreamer.IsStreaming && _wsServer.ConnectedClientIp != null)
                StartStreaming(_wsServer.ConnectedClientIp, ProtocolConstants.AudioUdpPort);
        };
        _flyout.RoutedAppsChanged += apps =>
        {
            _config.RoutedAppProcessNames = apps;
            _config.Save();
            if (_audioStreamer.IsStreaming && _config.PerAppRoutingEnabled)
                _endpointController.UpdatePerAppRoutes(_config.RoutedAppProcessNames);
        };
        _flyout.RefreshAppsRequested += () =>
            _flyout.UpdateAudioApps(_endpointController.GetActiveAudioApps(), _config.RoutedAppProcessNames);
        _flyout.ForwardMediaKeysChanged += enabled =>
        {
            _config.ForwardHardwareMediaKeys = enabled;
            _config.Save();
        };
        _flyout.StartWithWindowsChanged += enabled =>
        {
            _config.StartWithWindows = enabled;
            _config.Save();
            ApplyStartWithWindows(enabled);
        };
        _flyout.QuickSwitchRequested += wantTws =>
        {
            if (wantTws)
            {
                if (_wsServer.IsTwsConnected && _wsServer.ConnectedClientIp != null)
                {
                    _ = _wsServer.SendSwitchOutputAsync("tws");
                    StartStreaming(_wsServer.ConnectedClientIp, ProtocolConstants.AudioUdpPort);
                }
            }
            else
            {
                _ = _wsServer.SendSwitchOutputAsync("laptop");
                StopStreaming("switched_to_laptop", notifyClient: true);
            }
        };

        // Wire Hotkeys & AudioStreamer
        _hotkeyManager.MediaCommandTriggered += cmd => _ = _wsServer.SendMediaCommandAsync(cmd);
        _audioStreamer.AudioLevelChanged += level => _flyout.SetAudioLevel(level);
        _audioStreamer.SilenceWarningChanged += active =>
        {
            _flyout.ShowSilenceWarning(active);
            _ = _wsServer.SendSilenceWarningAsync(active);
        };
        _audioStreamer.StreamError += msg =>
        {
            _flyout.ShowError(msg);
            StopStreaming("error", notifyClient: true);
        };

        // Wire WebSocketServer events
        _wsServer.ServerError += msg => _flyout.ShowError(msg);
        _wsServer.PairingPinGenerated += pin => _flyout.ShowPairingPin(pin);
        _wsServer.PairingCleared += () => _flyout.ShowPairingPin(null);
        _wsServer.LatencyUpdated += ms => _flyout.SetLatencyMs(ms);
        _wsServer.ClientAuthenticated += name =>
        {
            UpdateStatus($"Connected: {name}", _audioStreamer.IsStreaming);
            _ = _wsServer.SendSwitchingModeAsync(_currentMode, _endpointController.IsVbCableAvailable());
            _ = _wsServer.SendStreamGainAsync(_config.StreamGain);
            _ = _wsServer.SendAutoDuckingAsync(_config.AutoDuckingEnabled);
        };
        _wsServer.TwsStateChanged += (connected, _) =>
        {
            if (!connected && _audioStreamer.IsStreaming)
            {
                StopStreaming("tws_disconnected", notifyClient: true);
            }
            else
            {
                var status = _wsServer.IsClientConnected ? $"Connected: {_wsServer.ConnectedDeviceName}" : "Waiting for phone on LAN...";
                UpdateStatus(status, _audioStreamer.IsStreaming);
            }
        };
        _wsServer.ClientDisconnected += reason =>
        {
            StopStreaming(reason, notifyClient: false);
            UpdateStatus("Waiting for phone on LAN...", false);
        };
        _wsServer.HeartbeatTimedOut += () =>
        {
            StopStreaming("heartbeat_timeout", notifyClient: false);
            UpdateStatus("Heartbeat timeout — speakers active", false);
        };
        _wsServer.StartStreamRequested += (ip, udpPort, _) => StartStreaming(ip, udpPort);
        _wsServer.StopStreamRequested += reason => StopStreaming(reason, notifyClient: true);
        _wsServer.PhoneMediaUpdated += state => _flyout.UpdatePhoneMedia(state);

        // Dynamic 5-pill System Tray Icon & Context Menu
        var menu = new Forms.ContextMenuStrip();
        menu.Items.Add("Open OmniBud Flyout", null, (_, _) => _flyout.Dispatcher.BeginInvoke(_flyout.ShowNearTray));
        menu.Items.Add("Switch to Laptop Speakers", null, (_, _) =>
        {
            _ = _wsServer.SendSwitchOutputAsync("laptop");
            StopStreaming("switched_to_laptop", notifyClient: true);
        });
        menu.Items.Add(new Forms.ToolStripSeparator());
        menu.Items.Add("Exit", null, (_, _) => _wpfApp.Shutdown());

        _trayIcon = new Forms.NotifyIcon
        {
            Icon = _idleIcon,
            Text = "OmniBud — Standby",
            Visible = true,
            ContextMenuStrip = menu
        };
        _trayIcon.MouseClick += (_, e) =>
        {
            if (e.Button == Forms.MouseButtons.Left)
            {
                _flyout.Dispatcher.BeginInvoke(() =>
                {
                    if (_flyout.IsVisible) _flyout.Hide();
                    else _flyout.ShowNearTray();
                });
            }
        };

        _wsServer.Start();
        _discovery.Start();
    }

    private void StartStreaming(System.Net.IPAddress clientIp, int udpPort)
    {
        if (!_wsServer.IsTwsConnected)
        {
            _ = _wsServer.SendStreamStoppedAsync("tws_not_connected");
            UpdateStatus($"Connected: {_wsServer.ConnectedDeviceName}", false);
            return;
        }

        try
        {
            var (sessionId, effectiveMode) = _audioStreamer.Start(
                clientIp,
                udpPort,
                _currentMode,
                _config.PerAppRoutingEnabled,
                _config.RoutedAppProcessNames);
            _currentMode = effectiveMode;
            _flyout.SetSwitchingModeUi(effectiveMode, _endpointController.IsVbCableAvailable());
            _flyout.ShowError(null);
            _ = _wsServer.SendStreamStartedAsync(sessionId, effectiveMode);
            _ = _wsServer.SendStreamGainAsync(_config.StreamGain);

            UpdateStatus($"TWS: {_wsServer.ConnectedTwsName ?? "Connected"}", true);
        }
        catch (Exception ex)
        {
            _endpointController.RestoreSpeakers();
            _flyout.ShowError($"Stream start failed: {ex.Message}");
            _ = _wsServer.SendStreamStoppedAsync("error");
        }
    }

    private void StopStreaming(string reason, bool notifyClient)
    {
        _audioStreamer.Stop();
        _endpointController.RestoreSpeakers();
        _flyout.ShowSilenceWarning(false);
        if (notifyClient) _ = _wsServer.SendStreamStoppedAsync(reason);

        var status = _wsServer.IsClientConnected ? $"Connected: {_wsServer.ConnectedDeviceName}" : "Waiting for phone on LAN...";
        UpdateStatus(status, false);
    }

    private void SwitchMode(AudioSwitchingMode requestedMode)
    {
        var hasCable = _endpointController.IsVbCableAvailable();
        if (requestedMode == AudioSwitchingMode.VirtualCable && !hasCable)
        {
            _flyout.ShowError("VB-Cable is not installed. Download from vb-audio.com/Cable/.");
            _flyout.SetSwitchingModeUi(AudioSwitchingMode.EndpointMute, false);
            return;
        }

        _currentMode = requestedMode;
        _config.PreferredSwitchingMode = requestedMode;
        _config.Save();
        _flyout.ShowError(null);
        _flyout.ShowSilenceWarning(false);
        _flyout.SetSwitchingModeUi(requestedMode, hasCable);
        _ = _wsServer.SendSwitchingModeAsync(requestedMode, hasCable);

        if (_audioStreamer.IsStreaming && _wsServer.ConnectedClientIp != null)
            StartStreaming(_wsServer.ConnectedClientIp, ProtocolConstants.AudioUdpPort);
    }

    private static void ApplyStartWithWindows(bool enabled)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: true);
            if (key == null) return;
            if (enabled && !string.IsNullOrEmpty(Environment.ProcessPath))
                key.SetValue(RunValueName, $"\"{Environment.ProcessPath}\"");
            else
                key.DeleteValue(RunValueName, throwOnMissingValue: false);
        }
        catch { }
    }

    private void UpdateStatus(string text, bool isStreaming)
    {
        _flyout.UpdateStatus(text, isStreaming, _wsServer.IsTwsConnected, _wsServer.ConnectedTwsName);
        _trayIcon.Icon = isStreaming ? _activeIcon : _idleIcon;
        _trayIcon.Text = text.Length <= 63 ? text : text[..63];
    }

    public void EmergencyRestoreSpeakers()
    {
        try { _audioStreamer.Stop(); } catch { }
        try { _endpointController.RestoreSpeakers(); } catch { }
    }

    public void Dispose()
    {
        _perAppRefreshTimer.Dispose();
        EmergencyRestoreSpeakers();
        _trayIcon.Visible = false;
        _trayIcon.Dispose();
        _idleIcon.Dispose();
        _activeIcon.Dispose();
        _hotkeyManager.Dispose();
        _discovery.Dispose();
        _wsServer.Dispose();
        _audioStreamer.Dispose();
        _endpointController.Dispose();
        _flyout.AllowFinalClose();
        _flyout.Close();
    }
}
