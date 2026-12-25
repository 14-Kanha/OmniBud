using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;

namespace OmniBud.Windows;

/// <summary>
/// Manages user-space Windows Core Audio switching between Endpoint Mute Mode and Virtual Cable Mode (VB-Cable),
/// including optional per-app routing (selected apps -> VB-Cable, other apps remain on laptop speakers).
/// Guarantees physical speaker unmute/restoration on stop, TWS disconnect, heartbeat timeout, or process exit.
/// </summary>
public sealed class EndpointController : IDisposable
{
    private readonly object _sync = new();
    private readonly MMDeviceEnumerator _enumerator = new();

    private string? _mutedDeviceId;
    private string? _previousDefaultDeviceId;
    private AudioSwitchingMode? _activeMode;
    private bool _perAppRoutingActive;
    private string? _activeCableDeviceId;
    private readonly HashSet<int> _routedPids = new();
    private bool _disposed;

    public bool IsVbCableAvailable()
    {
        using var cable = FindVbCableRenderDevice();
        return cable != null;
    }

    public MMDevice? FindVbCableRenderDevice()
    {
        try
        {
            foreach (var device in _enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
            {
                if (IsVirtualCableDevice(device))
                    return device;
                device.Dispose();
            }
        }
        catch { }
        return null;
    }

    private static bool IsVirtualCableDevice(MMDevice device)
    {
        var name = device.FriendlyName;
        return (name.Contains("CABLE Input", StringComparison.OrdinalIgnoreCase) &&
                name.Contains("VB-Audio", StringComparison.OrdinalIgnoreCase)) ||
               name.Equals("CABLE Input", StringComparison.OrdinalIgnoreCase);
    }

    private MMDevice? FindFallbackPhysicalSpeaker()
    {
        try
        {
            foreach (var device in _enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
            {
                if (!IsVirtualCableDevice(device))
                    return device;
                device.Dispose();
            }
        }
        catch { }
        return null;
    }

    public AudioSwitchingMode ResolveStartupMode(AudioSwitchingMode? preferred)
    {
        var hasCable = IsVbCableAvailable();
        if (preferred == AudioSwitchingMode.VirtualCable && hasCable)
            return AudioSwitchingMode.VirtualCable;
        if (preferred == AudioSwitchingMode.EndpointMute)
            return AudioSwitchingMode.EndpointMute;
        return hasCable ? AudioSwitchingMode.VirtualCable : AudioSwitchingMode.EndpointMute;
    }

    public List<AudioAppInfo> GetActiveAudioApps()
    {
        var apps = new Dictionary<string, AudioAppInfo>(StringComparer.OrdinalIgnoreCase);
        var selfPid = Environment.ProcessId;

        void CollectFrom(MMDevice? device)
        {
            if (device == null) return;
            try
            {
                var sessions = device.AudioSessionManager.Sessions;
                for (var i = 0; i < sessions.Count; i++)
                {
                    var s = sessions[i];
                    if (s.IsSystemSoundsSession) continue;
                    var pid = (int)s.GetProcessID;
                    if (pid <= 0 || pid == selfPid) continue;

                    var procName = AudioPolicyConfigInterop.GetFriendlyProcessName(pid);
                    if (procName.StartsWith("pid-", StringComparison.Ordinal)) continue;

                    var display = string.IsNullOrWhiteSpace(s.DisplayName) ? procName : s.DisplayName;
                    apps.TryAdd(procName, new AudioAppInfo(pid, procName, display));
                }
            }
            catch { }
        }

        try
        {
            using var defaultDev = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
            CollectFrom(defaultDev);
        }
        catch { }

        try
        {
            using var cable = FindVbCableRenderDevice();
            CollectFrom(cable);
        }
        catch { }

        return apps.Values.OrderBy(a => a.DisplayName, StringComparer.OrdinalIgnoreCase).ToList();
    }

    public (MMDevice CaptureDevice, AudioSwitchingMode EffectiveMode) ActivateStreaming(
        AudioSwitchingMode requestedMode,
        bool perAppRoutingEnabled = false,
        IReadOnlyCollection<string>? targetProcessNames = null)
    {
        lock (_sync)
        {
            RestoreSpeakersLocked();

            if (requestedMode == AudioSwitchingMode.VirtualCable)
            {
                var cable = FindVbCableRenderDevice();
                if (cable != null)
                {
                    _activeCableDeviceId = cable.ID;
                    _activeMode = AudioSwitchingMode.VirtualCable;

                    if (perAppRoutingEnabled)
                    {
                        _perAppRoutingActive = true;
                        ApplyPerAppRoutesLocked(targetProcessNames ?? Array.Empty<string>());
                        return (cable, AudioSwitchingMode.VirtualCable);
                    }

                    using var currentDefault = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                    if (!IsVirtualCableDevice(currentDefault))
                    {
                        _previousDefaultDeviceId = currentDefault.ID;
                        TrySetDefaultEndpoint(cable.ID);
                    }
                    else
                    {
                        using var physical = FindFallbackPhysicalSpeaker();
                        if (physical != null) _previousDefaultDeviceId = physical.ID;
                    }
                    return (cable, AudioSwitchingMode.VirtualCable);
                }
            }

            // Endpoint Mute Mode: mute the physical render endpoint at AudioEndpointVolume level.
            var defaultRender = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
            _mutedDeviceId = defaultRender.ID;
            defaultRender.AudioEndpointVolume.Mute = true;
            _activeMode = AudioSwitchingMode.EndpointMute;
            return (defaultRender, AudioSwitchingMode.EndpointMute);
        }
    }

    public void UpdatePerAppRoutes(IReadOnlyCollection<string> targetProcessNames)
    {
        lock (_sync)
        {
            if (!_perAppRoutingActive || string.IsNullOrEmpty(_activeCableDeviceId))
                return;
            ApplyPerAppRoutesLocked(targetProcessNames);
        }
    }

    private void ApplyPerAppRoutesLocked(IReadOnlyCollection<string> targetProcessNames)
    {
        var cableId = _activeCableDeviceId;
        if (string.IsNullOrEmpty(cableId)) return;

        var wanted = new HashSet<string>(targetProcessNames, StringComparer.OrdinalIgnoreCase);
        var active = GetActiveAudioApps();
        var shouldRoutePids = new HashSet<int>();

        foreach (var app in active)
        {
            if (wanted.Contains(app.ProcessName))
            {
                shouldRoutePids.Add(app.ProcessId);
                if (_routedPids.Add(app.ProcessId))
                {
                    AudioPolicyConfigInterop.TrySetProcessRenderEndpoint(app.ProcessId, cableId);
                }
            }
        }

        foreach (var pid in _routedPids.ToList())
        {
            if (!shouldRoutePids.Contains(pid))
            {
                AudioPolicyConfigInterop.TrySetProcessRenderEndpoint(pid, string.Empty);
                _routedPids.Remove(pid);
            }
        }
    }

    public bool HasActiveSessionPeak(MMDevice device)
    {
        try
        {
            var sessions = device.AudioSessionManager.Sessions;
            for (var i = 0; i < sessions.Count; i++)
            {
                var session = sessions[i];
                if (session.State == NAudio.CoreAudioApi.Interfaces.AudioSessionState.AudioSessionStateActive &&
                    session.AudioMeterInformation.MasterPeakValue > 0.002f)
                {
                    return true;
                }
            }
        }
        catch { }
        return false;
    }

    public void RestoreSpeakers()
    {
        lock (_sync)
        {
            RestoreSpeakersLocked();
        }
    }

    private void RestoreSpeakersLocked()
    {
        // 1. Restore any per-app routed PIDs back to Windows default endpoint.
        if (_routedPids.Count > 0)
        {
            foreach (var pid in _routedPids)
            {
                AudioPolicyConfigInterop.TrySetProcessRenderEndpoint(pid, string.Empty);
            }
            _routedPids.Clear();
        }
        _perAppRoutingActive = false;
        _activeCableDeviceId = null;

        // 2. Restore default playback device if switched to VB-Cable (or still stuck on VB-Cable).
        if (!string.IsNullOrEmpty(_previousDefaultDeviceId))
        {
            TrySetDefaultEndpoint(_previousDefaultDeviceId);
            ForceUnmuteDeviceById(_previousDefaultDeviceId);
            _previousDefaultDeviceId = null;
        }
        else if (_activeMode == AudioSwitchingMode.VirtualCable)
        {
            try
            {
                using var current = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                if (IsVirtualCableDevice(current))
                {
                    using var physical = FindFallbackPhysicalSpeaker();
                    if (physical != null)
                    {
                        TrySetDefaultEndpoint(physical.ID);
                        ForceUnmuteDeviceById(physical.ID);
                    }
                }
            }
            catch { }
        }

        // 3. ALWAYS explicitly unmute the muted endpoint AND current default multimedia/console endpoint.
        //    Prevents sticky mute when an earlier run exited unexpectedly.
        if (!string.IsNullOrEmpty(_mutedDeviceId))
        {
            ForceUnmuteDeviceById(_mutedDeviceId);
            _mutedDeviceId = null;
        }

        if (_activeMode == AudioSwitchingMode.EndpointMute)
        {
            try
            {
                using var multimedia = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                multimedia.AudioEndpointVolume.Mute = false;
            }
            catch { }
            try
            {
                using var console = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Console);
                console.AudioEndpointVolume.Mute = false;
            }
            catch { }
        }

        _activeMode = null;
    }

    private void ForceUnmuteDeviceById(string deviceId)
    {
        try
        {
            using var dev = _enumerator.GetDevice(deviceId);
            dev.AudioEndpointVolume.Mute = false;
        }
        catch { }
    }

    private static void TrySetDefaultEndpoint(string deviceId)
    {
        try
        {
            var policyConfig = (IPolicyConfig)new PolicyConfigClient();
            policyConfig.SetDefaultEndpoint(deviceId, ERole.eConsole);
            policyConfig.SetDefaultEndpoint(deviceId, ERole.eMultimedia);
            policyConfig.SetDefaultEndpoint(deviceId, ERole.eCommunications);
            Marshal.ReleaseComObject(policyConfig);
        }
        catch { }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        RestoreSpeakers();
        _enumerator.Dispose();
    }

    private enum ERole
    {
        eConsole = 0,
        eMultimedia = 1,
        eCommunications = 2
    }

    [ComImport]
    [Guid("870AF99C-171D-4F9E-AF0D-E63DF40C2BC9")]
    private class PolicyConfigClient
    {
    }

    [ComImport]
    [Guid("F8679F50-850A-41CF-9C72-430F290290C8")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IPolicyConfig
    {
        int GetMixFormat([MarshalAs(UnmanagedType.LPWStr)] string deviceName, out IntPtr format);
        int GetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string deviceName, int isDefault, out IntPtr format);
        int ResetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string deviceName);
        int SetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string deviceName, IntPtr endpointFormat, IntPtr mixFormat);
        int GetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string deviceName, int isDefault, out long defaultPeriod, out long minPeriod);
        int SetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string deviceName, ref long period);
        int GetShareMode([MarshalAs(UnmanagedType.LPWStr)] string deviceName, out IntPtr mode);
        int SetShareMode([MarshalAs(UnmanagedType.LPWStr)] string deviceName, IntPtr mode);
        int GetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string deviceName, int store, IntPtr key, out IntPtr value);
        int SetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string deviceName, int store, IntPtr key, IntPtr value);
        int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string deviceName, ERole role);
        int SetEndpointVisibility([MarshalAs(UnmanagedType.LPWStr)] string deviceName, int isVisible);
    }
}
