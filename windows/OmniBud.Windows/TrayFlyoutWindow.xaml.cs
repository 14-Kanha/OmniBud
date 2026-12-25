using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Shapes;
using System.Windows.Threading;
using WpfBrush = System.Windows.Media.Brush;
using WpfCheckBox = System.Windows.Controls.CheckBox;
using WpfColor = System.Windows.Media.Color;
using WpfRectangle = System.Windows.Shapes.Rectangle;

namespace OmniBud.Windows;

/// <summary>
/// Borderless 360x480 OLED-black WPF system tray flyout featuring OmniBud's animated
/// two-tone 5-pill visualizer, tactile sliders, phone media deck, and routing controls.
/// </summary>
public partial class TrayFlyoutWindow : Window
{
    private static readonly WpfBrush EmeraldBrush = new SolidColorBrush(WpfColor.FromRgb(0x04, 0x72, 0x4D));
    private static readonly WpfBrush MintBrush = new SolidColorBrush(WpfColor.FromRgb(0xB8, 0xDB, 0xD9));
    private static readonly WpfBrush SlateBrush = new SolidColorBrush(WpfColor.FromRgb(0x58, 0x6F, 0x7C));
    private static readonly WpfBrush SlateIdleBrush = new SolidColorBrush(WpfColor.FromArgb(0x80, 0x58, 0x6F, 0x7C));
    private static readonly WpfBrush WhiteBrush = new SolidColorBrush(WpfColor.FromRgb(0xF4, 0xF4, 0xF9));
    private static readonly WpfBrush MutedBrush = new SolidColorBrush(WpfColor.FromRgb(0x9E, 0xB0, 0xB8));
    private static readonly WpfBrush ElevatedBrush = new SolidColorBrush(WpfColor.FromRgb(0x16, 0x1D, 0x20));

    private static readonly double[] PillXOff = { -2, -1, 0, 1, 2 };
    private static readonly double[] PillBaseHeights = { 0.52, 0.80, 0.94, 0.80, 0.52 };
    private static readonly double[] PillSplits = { 0.66, 0.38, 0.55, 0.56, 0.38 };
    private static readonly WpfBrush[] PillTopActive = { EmeraldBrush, MintBrush, EmeraldBrush, SlateBrush, MintBrush };
    private static readonly WpfBrush[] PillBotActive = { MintBrush, SlateBrush, MintBrush, WhiteBrush, EmeraldBrush };

    private readonly DispatcherTimer _vizTimer;
    private readonly Border[] _pillClips = new Border[5];
    private readonly WpfRectangle[] _pillBottoms = new WpfRectangle[5];
    private readonly Border[] _pillTops = new Border[5];

    private double _vizPhase;
    private volatile float _audioLevel;
    private bool _isStreaming;
    private bool _twsConnected;
    private int _latencyMs;
    private bool _suppressEvents;
    private bool _allowClose;
    private bool _showingSettings;
    private List<string> _selectedApps = new();

    public event Action<string>? MediaCommandRequested;
    public event Action<float>? PcStreamGainChanged;
    public event Action<float>? PhoneVolumeChanged;
    public event Action<bool>? AutoDuckingChanged;
    public event Action<bool>? GlobalHotkeysChanged;
    public event Action<AudioSwitchingMode>? SwitchingModeSelected;
    public event Action<bool>? PerAppRoutingToggled;
    public event Action<List<string>>? RoutedAppsChanged;
    public event Action? RefreshAppsRequested;
    public event Action<bool>? ForwardMediaKeysChanged;
    public event Action<bool>? StartWithWindowsChanged;
    public event Action<bool>? QuickSwitchRequested;

    public TrayFlyoutWindow(
        float initialGain,
        AudioSwitchingMode initialMode,
        bool vbCableAvailable,
        bool autoDuckingEnabled,
        bool globalHotkeysEnabled,
        bool forwardMediaKeys,
        bool startWithWindows,
        bool perAppRoutingEnabled,
        List<string> routedApps)
    {
        InitializeComponent();
        BuildFivePillVisualizer();

        _selectedApps = routedApps.ToList();

        PcVolSlider.Value = Math.Round(Math.Clamp(initialGain, 0f, 1f) * 100);
        PcVolLabel.Text = $"{(int)PcVolSlider.Value}%";
        AutoDuckingCheck.IsChecked = autoDuckingEnabled;
        HotkeysCheck.IsChecked = globalHotkeysEnabled;
        ForwardMediaKeysCheck.IsChecked = forwardMediaKeys;
        StartWithWindowsCheck.IsChecked = startWithWindows;
        ModeCombo.SelectedIndex = initialMode == AudioSwitchingMode.VirtualCable ? 1 : 0;
        PerAppCheck.IsChecked = perAppRoutingEnabled;
        PerAppCheck.IsEnabled = vbCableAvailable && initialMode == AudioSwitchingMode.VirtualCable;
        PerAppBox.Visibility = perAppRoutingEnabled && PerAppCheck.IsEnabled ? Visibility.Visible : Visibility.Collapsed;

        // Wire controls
        PrevBtn.Click += (_, _) => MediaCommandRequested?.Invoke("previous");
        PlayPauseBtn.Click += (_, _) => MediaCommandRequested?.Invoke("play_pause");
        NextBtn.Click += (_, _) => MediaCommandRequested?.Invoke("next");
        SwitchCableBannerBtn.Click += (_, _) => SwitchingModeSelected?.Invoke(AudioSwitchingMode.VirtualCable);
        QuickSwitchBtn.Click += (_, _) => QuickSwitchRequested?.Invoke(!_isStreaming);
        SettingsToggleBtn.Click += (_, _) => ToggleSettingsView();
        RefreshAppsBtn.Click += (_, _) => RefreshAppsRequested?.Invoke();

        PcVolSlider.ValueChanged += (_, e) =>
        {
            PcVolLabel.Text = $"{(int)Math.Round(e.NewValue)}%";
            if (!_suppressEvents) PcStreamGainChanged?.Invoke((float)(e.NewValue / 100.0));
        };
        PhoneVolSlider.ValueChanged += (_, e) =>
        {
            PhoneVolLabel.Text = $"{(int)Math.Round(e.NewValue)}%";
            if (!_suppressEvents) PhoneVolumeChanged?.Invoke((float)(e.NewValue / 100.0));
        };

        AutoDuckingCheck.Checked += (_, _) => { if (!_suppressEvents) AutoDuckingChanged?.Invoke(true); };
        AutoDuckingCheck.Unchecked += (_, _) => { if (!_suppressEvents) AutoDuckingChanged?.Invoke(false); };
        HotkeysCheck.Checked += (_, _) => { if (!_suppressEvents) GlobalHotkeysChanged?.Invoke(true); };
        HotkeysCheck.Unchecked += (_, _) => { if (!_suppressEvents) GlobalHotkeysChanged?.Invoke(false); };
        ForwardMediaKeysCheck.Checked += (_, _) => { if (!_suppressEvents) ForwardMediaKeysChanged?.Invoke(true); };
        ForwardMediaKeysCheck.Unchecked += (_, _) => { if (!_suppressEvents) ForwardMediaKeysChanged?.Invoke(false); };
        StartWithWindowsCheck.Checked += (_, _) => { if (!_suppressEvents) StartWithWindowsChanged?.Invoke(true); };
        StartWithWindowsCheck.Unchecked += (_, _) => { if (!_suppressEvents) StartWithWindowsChanged?.Invoke(false); };

        ModeCombo.SelectionChanged += (_, _) =>
        {
            if (_suppressEvents) return;
            var mode = ModeCombo.SelectedIndex == 1 ? AudioSwitchingMode.VirtualCable : AudioSwitchingMode.EndpointMute;
            SwitchingModeSelected?.Invoke(mode);
        };
        PerAppCheck.Checked += (_, _) =>
        {
            PerAppBox.Visibility = PerAppCheck.IsEnabled ? Visibility.Visible : Visibility.Collapsed;
            if (!_suppressEvents) { PerAppRoutingToggled?.Invoke(true); RefreshAppsRequested?.Invoke(); }
        };
        PerAppCheck.Unchecked += (_, _) =>
        {
            PerAppBox.Visibility = Visibility.Collapsed;
            if (!_suppressEvents) PerAppRoutingToggled?.Invoke(false);
        };

        Deactivated += (_, _) => Hide();

        _vizTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(33) };
        _vizTimer.Tick += (_, _) => AnimateVisualizerFrame();
        UpdateVisualizerStatic();
    }

    private void BuildFivePillVisualizer()
    {
        const double side = 34.0;
        const double barW = side * 0.12;
        const double pitch = side * 0.19;
        var cx = side / 2.0;

        for (var i = 0; i < 5; i++)
        {
            var inner = new Grid();
            var bot = new WpfRectangle { Fill = SlateBrush };
            var top = new Border
            {
                Background = SlateBrush,
                CornerRadius = new CornerRadius(barW / 2.0),
                VerticalAlignment = VerticalAlignment.Top,
                Margin = new Thickness(0, -barW * 0.2, 0, 0)
            };
            inner.Children.Add(bot);
            inner.Children.Add(top);

            var pill = new Border
            {
                Width = barW,
                CornerRadius = new CornerRadius(barW / 2.0),
                ClipToBounds = true,
                Child = inner
            };
            Canvas.SetLeft(pill, cx + PillXOff[i] * pitch - barW / 2.0);
            LogoCanvas.Children.Add(pill);

            _pillClips[i] = pill;
            _pillBottoms[i] = bot;
            _pillTops[i] = top;
        }
    }

    private void AnimateVisualizerFrame()
    {
        if (!_isStreaming || !IsVisible)
        {
            UpdateVisualizerStatic();
            return;
        }

        _vizPhase += 0.14;
        const double side = 34.0;
        var cy = side / 2.0;
        var level = _audioLevel;

        for (var i = 0; i < 5; i++)
        {
            var wave = Math.Sin(_vizPhase + i * 1.15) * 0.5 + 0.5;
            var energy = 0.25 + level * 0.75;
            var h = side * Math.Clamp(PillBaseHeights[i] * (0.76 + 0.24 * wave * energy), 0.28, 0.96);

            _pillClips[i].Height = h;
            Canvas.SetTop(_pillClips[i], cy - h / 2.0);
            _pillBottoms[i].Fill = PillBotActive[i];
            _pillTops[i].Background = PillTopActive[i];
            var split = Math.Clamp(PillSplits[i] + Math.Sin(_vizPhase + i * 0.9) * 0.05 * (0.4 + level), 0.22, 0.78);
            _pillTops[i].Height = Math.Max(4.2, h * split) + 0.9;
        }
    }

    private void UpdateVisualizerStatic()
    {
        const double side = 34.0;
        var cy = side / 2.0;
        for (var i = 0; i < 5; i++)
        {
            var h = side * PillBaseHeights[i];
            _pillClips[i].Height = h;
            Canvas.SetTop(_pillClips[i], cy - h / 2.0);
            _pillBottoms[i].Fill = _isStreaming ? PillBotActive[i] : SlateBrush;
            _pillTops[i].Background = _isStreaming ? PillTopActive[i] : SlateBrush;
            _pillTops[i].Height = Math.Max(4.2, h * PillSplits[i]) + 0.9;
        }
    }

    public void SetAudioLevel(float level) => _audioLevel = Math.Clamp(level, 0f, 1f);

    public void SetLatencyMs(int latencyMs)
    {
        _latencyMs = latencyMs;
        RunOnUi(RefreshStatusChrome);
    }

    private void ToggleSettingsView()
    {
        _showingSettings = !_showingSettings;
        MainViewPanel.Visibility = _showingSettings ? Visibility.Collapsed : Visibility.Visible;
        SettingsViewPanel.Visibility = _showingSettings ? Visibility.Visible : Visibility.Collapsed;
        SettingsToggleBtn.Content = _showingSettings ? "DONE" : "SETTINGS";
        if (_showingSettings) RefreshAppsRequested?.Invoke();
    }

    public void ShowNearTray()
    {
        RefreshAppsRequested?.Invoke();
        var workArea = SystemParameters.WorkArea;
        Left = workArea.Right - Width - 12;
        Top = Math.Max(workArea.Top + 12, workArea.Bottom - Height - 12);
        Show();
        Activate();
        if (_isStreaming) _vizTimer.Start();
        else UpdateVisualizerStatic();
    }

    public void UpdateStatus(string text, bool isStreaming, bool twsConnected, string? twsName)
    {
        RunOnUi(() =>
        {
            _isStreaming = isStreaming;
            _twsConnected = twsConnected;
            SubStatusText.Text = twsConnected
                ? $"TWS: {(twsName ?? "BLUETOOTH").ToUpperInvariant()}"
                : text.ToUpperInvariant();
            RefreshStatusChrome();
        });
    }

    private void RefreshStatusChrome()
    {
        if (_isStreaming)
        {
            StatusPill.Background = EmeraldBrush;
            StatusPill.BorderBrush = EmeraldBrush;
            StatusPillText.Foreground = WhiteBrush;
            StatusPillText.Text = _latencyMs > 0 ? $"CONNECTED • {_latencyMs} MS" : "CONNECTED • TWS";
            MediaCard.BorderBrush = EmeraldBrush;
            MixerCard.BorderBrush = EmeraldBrush;

            QuickSwitchBtn.IsEnabled = true;
            QuickSwitchBtn.Content = "SWITCH TO LAPTOP SPEAKERS";
            QuickSwitchBtn.Background = ElevatedBrush;
            QuickSwitchBtn.BorderBrush = SlateBrush;
            if (IsVisible && !_vizTimer.IsEnabled) _vizTimer.Start();
        }
        else
        {
            StatusPill.Background = ElevatedBrush;
            StatusPill.BorderBrush = SlateBrush;
            StatusPillText.Foreground = MutedBrush;
            StatusPillText.Text = "STANDBY • SPEAKERS";
            MediaCard.BorderBrush = SlateIdleBrush;
            MixerCard.BorderBrush = SlateIdleBrush;
            _vizTimer.Stop();
            UpdateVisualizerStatic();

            if (_twsConnected)
            {
                QuickSwitchBtn.IsEnabled = true;
                QuickSwitchBtn.Content = "SWITCH TO TWS";
                QuickSwitchBtn.Background = EmeraldBrush;
                QuickSwitchBtn.BorderBrush = EmeraldBrush;
            }
            else
            {
                QuickSwitchBtn.IsEnabled = false;
                QuickSwitchBtn.Content = "NO TWS CONNECTED";
                QuickSwitchBtn.Background = ElevatedBrush;
                QuickSwitchBtn.BorderBrush = SlateIdleBrush;
            }
        }
    }

    public void UpdateAudioApps(List<AudioAppInfo> apps, List<string> selectedProcessNames)
    {
        RunOnUi(() =>
        {
            _selectedApps = selectedProcessNames.ToList();
            var selectedSet = new HashSet<string>(selectedProcessNames, StringComparer.OrdinalIgnoreCase);

            _suppressEvents = true;
            AppListStack.Children.Clear();
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

            void AddRow(string procName, string label)
            {
                var cb = new WpfCheckBox
                {
                    Content = label,
                    Tag = procName,
                    IsChecked = selectedSet.Contains(procName),
                    Foreground = WhiteBrush,
                    Margin = new Thickness(0, 2, 0, 2),
                    Style = (Style)FindResource("OmniSwitch")
                };
                cb.Checked += OnAppCheckChanged;
                cb.Unchecked += OnAppCheckChanged;
                AppListStack.Children.Add(cb);
            }

            foreach (var app in apps)
            {
                seen.Add(app.ProcessName);
                var label = string.Equals(app.DisplayName, app.ProcessName, StringComparison.OrdinalIgnoreCase)
                    ? app.ProcessName
                    : $"{app.DisplayName} ({app.ProcessName})";
                AddRow(app.ProcessName, label);
            }
            foreach (var saved in selectedProcessNames)
            {
                if (seen.Add(saved)) AddRow(saved, saved);
            }
            _suppressEvents = false;
        });
    }

    private void OnAppCheckChanged(object sender, RoutedEventArgs e)
    {
        if (_suppressEvents) return;
        var chosen = new List<string>();
        foreach (var child in AppListStack.Children)
        {
            if (child is WpfCheckBox cb && cb.IsChecked == true && cb.Tag is string name)
                chosen.Add(name);
        }
        _selectedApps = chosen;
        RoutedAppsChanged?.Invoke(chosen);
    }

    public void ShowPairingPin(string? pin)
    {
        RunOnUi(() =>
        {
            PinBanner.Visibility = string.IsNullOrEmpty(pin) ? Visibility.Collapsed : Visibility.Visible;
            PinValueText.Text = pin ?? "----";
            if (!string.IsNullOrEmpty(pin)) ShowNearTray();
        });
    }

    public void ShowSilenceWarning(bool active)
    {
        RunOnUi(() =>
        {
            SilenceBanner.Visibility = active ? Visibility.Visible : Visibility.Collapsed;
            if (active) ShowNearTray();
        });
    }

    public void ShowError(string? message)
    {
        RunOnUi(() =>
        {
            ErrorText.Text = message ?? string.Empty;
            ErrorBanner.Visibility = string.IsNullOrWhiteSpace(message) ? Visibility.Collapsed : Visibility.Visible;
        });
    }

    public void SetSwitchingModeUi(AudioSwitchingMode mode, bool vbCableAvailable)
    {
        RunOnUi(() =>
        {
            _suppressEvents = true;
            ModeCombo.SelectedIndex = mode == AudioSwitchingMode.VirtualCable ? 1 : 0;
            PerAppCheck.IsEnabled = vbCableAvailable && mode == AudioSwitchingMode.VirtualCable;
            PerAppBox.Visibility = PerAppCheck.IsChecked == true && PerAppCheck.IsEnabled
                ? Visibility.Visible
                : Visibility.Collapsed;
            _suppressEvents = false;
        });
    }

    public void UpdatePhoneMedia(PhoneMediaState state)
    {
        RunOnUi(() =>
        {
            TrackTitleText.Text = string.IsNullOrWhiteSpace(state.Title) ? "No phone media" : state.Title;
            TrackArtistText.Text = string.IsNullOrWhiteSpace(state.Artist) ? "Unknown artist" : state.Artist;
            PlayPauseBtn.Content = state.IsPlaying ? "PAUSE" : "PLAY";

            _suppressEvents = true;
            var vol = (int)Math.Round(Math.Clamp(state.PhoneMediaVolume, 0f, 1f) * 100);
            PhoneVolSlider.Value = vol;
            PhoneVolLabel.Text = $"{vol}%";
            _suppressEvents = false;

            if (!string.IsNullOrWhiteSpace(state.AlbumArtBase64))
            {
                try
                {
                    var bytes = Convert.FromBase64String(state.AlbumArtBase64);
                    using var ms = new System.IO.MemoryStream(bytes);
                    var bmp = new BitmapImage();
                    bmp.BeginInit();
                    bmp.CacheOption = BitmapCacheOption.OnLoad;
                    bmp.StreamSource = ms;
                    bmp.EndInit();
                    bmp.Freeze();
                    AlbumArtImage.Source = bmp;
                }
                catch { }
            }
            else
            {
                AlbumArtImage.Source = null;
            }
        });
    }

    public void AllowFinalClose() => _allowClose = true;

    protected override void OnClosing(System.ComponentModel.CancelEventArgs e)
    {
        if (!_allowClose)
        {
            e.Cancel = true;
            Hide();
            return;
        }
        _vizTimer.Stop();
        base.OnClosing(e);
    }

    private void RunOnUi(Action action)
    {
        if (Dispatcher.CheckAccess()) action();
        else Dispatcher.BeginInvoke(action);
    }
}
