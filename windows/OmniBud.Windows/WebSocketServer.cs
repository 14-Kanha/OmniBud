using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace OmniBud.Windows;

/// <summary>
/// WebSocket control server on port 49153 using TcpListener + RFC 6455 upgrade + WebSocket.CreateFromStream
/// (zero HttpListener URL ACL / admin elevation required). Supports 4-digit PIN pairing, persisted token auth,
/// and a strict 3,000 ms heartbeat fail-safe watchdog (3 missed 1,000 ms pings).
/// </summary>
public sealed class WebSocketServer : IDisposable
{
    private const string WsMagicGuid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private readonly AppConfig _config;
    private readonly TcpListener _listener = new(IPAddress.Any, ProtocolConstants.ControlWebSocketPort);
    private readonly CancellationTokenSource _cts = new();
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private readonly System.Threading.Timer _watchdogTimer;

    private WebSocket? _activeSocket;
    private IPAddress? _activeClientIp;
    private bool _isAuthenticated;
    private long _lastHeartbeatTickMs;
    private string? _pendingPin;
    private string? _pendingDeviceId;
    private string? _pendingDeviceName;
    private DateTimeOffset _pendingPinExpiresAt;
    private int _pinFailureCount;
    private bool _disposed;

    public bool IsClientConnected => _activeSocket?.State == WebSocketState.Open && _isAuthenticated;
    public IPAddress? ConnectedClientIp => _activeClientIp;
    public string? ConnectedDeviceName { get; private set; }
    public bool IsTwsConnected { get; private set; }
    public string? ConnectedTwsName { get; private set; }
    public int LastLatencyMs { get; private set; }
    public string? ActivePairingPin => _pendingPin;

    public event Action<string>? ClientAuthenticated;
    public event Action<string>? ClientDisconnected;
    public event Action<string>? PairingPinGenerated;
    public event Action? PairingCleared;
    public event Action<bool, string?>? TwsStateChanged;
    public event Action<int>? LatencyUpdated;
    public event Action<IPAddress, int, int>? StartStreamRequested; // ip, udpPort, jitterMs
    public event Action<string>? StopStreamRequested;
    public event Action<PhoneMediaState>? PhoneMediaUpdated;
    public event Action? HeartbeatTimedOut;
    public event Action<string>? ServerError;

    public WebSocketServer(AppConfig config)
    {
        _config = config;
        _listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        _watchdogTimer = new System.Threading.Timer(OnWatchdogTick, null, Timeout.Infinite, Timeout.Infinite);
    }

    public void Start()
    {
        try
        {
            _listener.Start();
            _watchdogTimer.Change(500, 500);
            _ = Task.Run(() => AcceptLoopAsync(_cts.Token));
        }
        catch (SocketException ex)
        {
            ServerError?.Invoke(
                $"Cannot bind TCP port {ProtocolConstants.ControlWebSocketPort}: {ex.Message}");
        }
    }

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await _listener.AcceptTcpClientAsync(ct);
            }
            catch
            {
                break;
            }

            _ = Task.Run(() => HandleClientAsync(client, ct), ct);
        }
    }

    private async Task HandleClientAsync(TcpClient client, CancellationToken ct)
    {
        WebSocket? socket = null;
        var remoteIp = (client.Client.RemoteEndPoint as IPEndPoint)?.Address;
        if (remoteIp != null && remoteIp.IsIPv4MappedToIPv6)
            remoteIp = remoteIp.MapToIPv4();

        try
        {
            client.NoDelay = true;
            var stream = client.GetStream();
            if (!await TryPerformWebSocketHandshakeAsync(stream, ct))
            {
                client.Close();
                return;
            }

            socket = WebSocket.CreateFromStream(
                stream,
                isServer: true,
                subProtocol: null,
                keepAliveInterval: TimeSpan.Zero);

            // Replace any prior stale socket cleanly.
            var previous = Interlocked.Exchange(ref _activeSocket, socket);
            if (previous != null)
            {
                try { previous.Abort(); previous.Dispose(); } catch { }
            }

            _activeClientIp = remoteIp;
            _isAuthenticated = false;
            _lastHeartbeatTickMs = Environment.TickCount64;

            await ReceiveLoopAsync(socket, remoteIp, ct);
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            // Client dropped or aborted.
        }
        finally
        {
            var isCurrent = ReferenceEquals(_activeSocket, socket);
            if (isCurrent)
            {
                _activeSocket = null;
                _activeClientIp = null;
                var wasAuth = _isAuthenticated;
                _isAuthenticated = false;
                ConnectedDeviceName = null;
                IsTwsConnected = false;
                ConnectedTwsName = null;
                if (wasAuth)
                {
                    ClientDisconnected?.Invoke("ws_closed");
                }
            }
            socket?.Dispose();
            client.Dispose();
        }
    }

    private static async Task<bool> TryPerformWebSocketHandshakeAsync(NetworkStream stream, CancellationToken ct)
    {
        var headerBuf = new byte[8192];
        var total = 0;
        var headerEnd = -1;

        while (total < headerBuf.Length)
        {
            var read = await stream.ReadAsync(headerBuf.AsMemory(total), ct);
            if (read <= 0) return false;
            total += read;

            var text = Encoding.ASCII.GetString(headerBuf, 0, total);
            headerEnd = text.IndexOf("\r\n\r\n", StringComparison.Ordinal);
            if (headerEnd >= 0) break;
        }

        if (headerEnd < 0) return false;

        var requestText = Encoding.ASCII.GetString(headerBuf, 0, headerEnd);
        string? wsKey = null;
        var lines = requestText.Split("\r\n", StringSplitOptions.RemoveEmptyEntries);
        if (lines.Length == 0 || !lines[0].StartsWith("GET ", StringComparison.Ordinal))
            return false;

        foreach (var line in lines.Skip(1))
        {
            var colon = line.IndexOf(':');
            if (colon <= 0) continue;
            var name = line[..colon].Trim();
            if (name.Equals("Sec-WebSocket-Key", StringComparison.OrdinalIgnoreCase))
            {
                wsKey = line[(colon + 1)..].Trim();
                break;
            }
        }

        if (string.IsNullOrWhiteSpace(wsKey))
        {
            var badResp = Encoding.ASCII.GetBytes("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n");
            await stream.WriteAsync(badResp, ct);
            return false;
        }

        var acceptHash = SHA1.HashData(Encoding.ASCII.GetBytes(wsKey + WsMagicGuid));
        var acceptKey = Convert.ToBase64String(acceptHash);
        var response =
            "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            $"Sec-WebSocket-Accept: {acceptKey}\r\n\r\n";
        await stream.WriteAsync(Encoding.ASCII.GetBytes(response), ct);
        await stream.FlushAsync(ct);
        return true;
    }

    private async Task ReceiveLoopAsync(WebSocket socket, IPAddress? remoteIp, CancellationToken ct)
    {
        var buffer = new byte[64 * 1024];
        using var ms = new MemoryStream();

        while (socket.State == WebSocketState.Open && !ct.IsCancellationRequested)
        {
            ms.SetLength(0);
            WebSocketReceiveResult result;
            do
            {
                result = await socket.ReceiveAsync(new ArraySegment<byte>(buffer), ct);
                if (result.MessageType == WebSocketMessageType.Close)
                {
                    await socket.CloseAsync(WebSocketCloseStatus.NormalClosure, "bye", CancellationToken.None);
                    return;
                }
                ms.Write(buffer, 0, result.Count);
                if (ms.Length > 512 * 1024) // Guard against oversized payloads (album art cap).
                    throw new InvalidOperationException("Control message too large.");
            }
            while (!result.EndOfMessage);

            if (result.MessageType == WebSocketMessageType.Text)
            {
                var json = Encoding.UTF8.GetString(ms.ToArray());
                await HandleMessageAsync(socket, remoteIp, json);
            }
        }
    }

    private async Task HandleMessageAsync(WebSocket socket, IPAddress? remoteIp, string json)
    {
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        if (!root.TryGetProperty("type", out var typeProp))
            return;

        var type = typeProp.GetString();
        switch (type)
        {
            case "pair_request":
                {
                    var deviceId = GetString(root, "deviceId");
                    var deviceName = GetString(root, "deviceName", "Android Device");
                    if (string.IsNullOrWhiteSpace(deviceId)) return;

                    _pendingDeviceId = deviceId;
                    _pendingDeviceName = deviceName;
                    GenerateNewPin();
                    await SendToSocketAsync(socket, new
                    {
                        type = "pair_pin_required",
                        pcName = Environment.MachineName
                    });
                    break;
                }

            case "pair_submit":
                {
                    var deviceId = GetString(root, "deviceId");
                    var pin = GetString(root, "pin");

                    if (_pendingPin == null ||
                        DateTimeOffset.UtcNow > _pendingPinExpiresAt ||
                        !string.Equals(deviceId, _pendingDeviceId, StringComparison.Ordinal))
                    {
                        await SendToSocketAsync(socket, new { type = "pair_result", ok = false, error = "PIN expired. Request a new code." });
                        return;
                    }

                    if (!FixedTimeEquals(pin, _pendingPin))
                    {
                        _pinFailureCount++;
                        if (_pinFailureCount >= 5)
                        {
                            GenerateNewPin();
                            await SendToSocketAsync(socket, new { type = "pair_result", ok = false, error = "Too many attempts. New PIN generated on PC." });
                        }
                        else
                        {
                            await SendToSocketAsync(socket, new { type = "pair_result", ok = false, error = "Incorrect PIN." });
                        }
                        return;
                    }

                    var token = Convert.ToHexString(RandomNumberGenerator.GetBytes(32)).ToLowerInvariant();
                    _config.PairedDevices.RemoveAll(d => string.Equals(d.DeviceId, deviceId, StringComparison.Ordinal));
                    _config.PairedDevices.Add(new PairedDeviceEntry
                    {
                        DeviceId = deviceId,
                        DeviceName = _pendingDeviceName ?? "Android Device",
                        AuthToken = token,
                        PairedAtUtc = DateTimeOffset.UtcNow
                    });
                    _config.Save();

                    _isAuthenticated = true;
                    _lastHeartbeatTickMs = Environment.TickCount64;
                    ConnectedDeviceName = _pendingDeviceName ?? "Android Device";
                    ClearPairingPin();

                    await SendToSocketAsync(socket, new
                    {
                        type = "pair_result",
                        ok = true,
                        authToken = token,
                        pcName = Environment.MachineName
                    });
                    ClientAuthenticated?.Invoke(ConnectedDeviceName);
                    break;
                }

            case "auth":
                {
                    var deviceId = GetString(root, "deviceId");
                    var deviceName = GetString(root, "deviceName", "Android Device");
                    var token = GetString(root, "authToken");

                    var match = _config.PairedDevices.FirstOrDefault(d =>
                        string.Equals(d.DeviceId, deviceId, StringComparison.Ordinal) &&
                        FixedTimeEquals(d.AuthToken, token));

                    if (match == null)
                    {
                        await SendToSocketAsync(socket, new { type = "auth_result", ok = false });
                        return;
                    }

                    match.DeviceName = deviceName;
                    _isAuthenticated = true;
                    _lastHeartbeatTickMs = Environment.TickCount64;
                    ConnectedDeviceName = deviceName;

                    await SendToSocketAsync(socket, new { type = "auth_result", ok = true, streamGain = _config.StreamGain });
                    ClientAuthenticated?.Invoke(deviceName);
                    break;
                }

            case "heartbeat":
                {
                    if (!_isAuthenticated) return;
                    _lastHeartbeatTickMs = Environment.TickCount64;
                    var ts = root.TryGetProperty("ts", out var tsProp) && tsProp.TryGetInt64(out var parsedTs)
                        ? parsedTs
                        : DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                    await SendToSocketAsync(socket, new { type = "heartbeat_ack", ts });
                    break;
                }

            case "latency_report":
                {
                    if (!_isAuthenticated) return;
                    if (root.TryGetProperty("latencyMs", out var latProp) && latProp.TryGetInt32(out var ms))
                    {
                        LastLatencyMs = Math.Clamp(ms, 0, 999);
                        LatencyUpdated?.Invoke(LastLatencyMs);
                    }
                    break;
                }

            case "tws_state":
                {
                    if (!_isAuthenticated) return;
                    var connected = root.TryGetProperty("connected", out var cp) && cp.ValueKind == JsonValueKind.True;
                    var name = connected ? GetString(root, "deviceName", "Bluetooth TWS") : null;
                    IsTwsConnected = connected;
                    ConnectedTwsName = name;
                    TwsStateChanged?.Invoke(connected, name);
                    break;
                }

            case "start_stream":
                {
                    if (!_isAuthenticated || remoteIp == null) return;
                    _lastHeartbeatTickMs = Environment.TickCount64;
                    if (!IsTwsConnected)
                    {
                        await SendStreamStoppedAsync("tws_not_connected");
                        return;
                    }
                    var udpPort = root.TryGetProperty("udpPort", out var p) && p.TryGetInt32(out var portVal)
                        ? Math.Clamp(portVal, 1024, 65535)
                        : ProtocolConstants.AudioUdpPort;
                    var jitterMs = root.TryGetProperty("jitterBufferMs", out var j) && j.TryGetInt32(out var jVal)
                        ? Math.Clamp(jVal, 10, 100)
                        : 30;
                    StartStreamRequested?.Invoke(remoteIp, udpPort, jitterMs);
                    break;
                }

            case "stop_stream":
                {
                    if (!_isAuthenticated) return;
                    var reason = GetString(root, "reason", "user_stopped");
                    StopStreamRequested?.Invoke(reason);
                    break;
                }

            case "media_state":
                {
                    if (!_isAuthenticated) return;
                    var state = new PhoneMediaState(
                        Title: GetString(root, "title"),
                        Artist: GetString(root, "artist"),
                        IsPlaying: root.TryGetProperty("isPlaying", out var ip) && ip.ValueKind == JsonValueKind.True,
                        AlbumArtBase64: root.TryGetProperty("albumArtBase64", out var art) && art.ValueKind == JsonValueKind.String
                            ? art.GetString()
                            : null,
                        PhoneMediaVolume: root.TryGetProperty("phoneMediaVolume", out var vol) && vol.TryGetSingle(out var vf)
                            ? Math.Clamp(vf, 0f, 1f)
                            : 0.5f);
                    PhoneMediaUpdated?.Invoke(state);
                    break;
                }
        }
    }

    private void OnWatchdogTick(object? state)
    {
        var socket = _activeSocket;
        if (socket == null || socket.State != WebSocketState.Open || !_isAuthenticated)
            return;

        var elapsed = Environment.TickCount64 - _lastHeartbeatTickMs;
        if (elapsed >= ProtocolConstants.HeartbeatTimeoutMs)
        {
            // 3 consecutive 1,000 ms heartbeats missed -> fail-safe terminate & unmute speakers immediately.
            _isAuthenticated = false;
            _activeSocket = null;
            _activeClientIp = null;
            ConnectedDeviceName = null;
            HeartbeatTimedOut?.Invoke();
            try { socket.Abort(); } catch { }
        }
    }

    public Task SendJsonAsync(object payload)
    {
        var socket = _activeSocket;
        if (socket == null || socket.State != WebSocketState.Open || !_isAuthenticated)
            return Task.CompletedTask;
        return SendToSocketAsync(socket, payload);
    }

    public Task SendStreamStartedAsync(uint sessionId, AudioSwitchingMode mode) =>
        SendJsonAsync(new
        {
            type = "stream_started",
            sessionId,
            sampleRate = ProtocolConstants.SampleRate,
            channels = ProtocolConstants.Channels,
            frameMs = ProtocolConstants.FrameDurationMs,
            bitrate = ProtocolConstants.OpusBitrateBps,
            switchingMode = ProtocolConstants.ModeToWire(mode)
        });

    public Task SendStreamStoppedAsync(string reason) =>
        SendJsonAsync(new { type = "stream_stopped", reason });

    public Task SendSwitchOutputAsync(string target) =>
        SendJsonAsync(new { type = "switch_output", target });

    public Task SendStreamGainAsync(float gain) =>
        SendJsonAsync(new { type = "set_stream_gain", gain = Math.Clamp(gain, 0f, 1f) });

    public Task SendAutoDuckingAsync(bool enabled) =>
        SendJsonAsync(new { type = "set_auto_ducking", enabled });

    public Task SendMediaCommandAsync(string command) =>
        SendJsonAsync(new { type = "media_command", command });

    public Task SendPhoneVolumeAsync(float volume) =>
        SendJsonAsync(new { type = "set_phone_volume", volume = Math.Clamp(volume, 0f, 1f) });

    public Task SendSwitchingModeAsync(AudioSwitchingMode mode, bool vbCableAvailable) =>
        SendJsonAsync(new
        {
            type = "switching_mode_changed",
            switchingMode = ProtocolConstants.ModeToWire(mode),
            vbCableAvailable
        });

    public Task SendSilenceWarningAsync(bool active) =>
        SendJsonAsync(new
        {
            type = "loopback_silence_warning",
            active,
            message = active
                ? "Muted endpoint is outputting silent loopback on this driver. Switch to Virtual Cable Mode (VB-Cable)."
                : null
        });

    private async Task SendToSocketAsync(WebSocket socket, object payload)
    {
        var json = JsonSerializer.Serialize(payload, ProtocolConstants.JsonOptions);
        var bytes = Encoding.UTF8.GetBytes(json);
        await _sendLock.WaitAsync();
        try
        {
            if (socket.State == WebSocketState.Open)
            {
                await socket.SendAsync(bytes, WebSocketMessageType.Text, true, CancellationToken.None);
            }
        }
        catch
        {
            // Disconnection handled by ReceiveLoopAsync/Watchdog.
        }
        finally
        {
            _sendLock.Release();
        }
    }

    private void GenerateNewPin()
    {
        _pinFailureCount = 0;
        _pendingPin = RandomNumberGenerator.GetInt32(1000, 10000).ToString();
        _pendingPinExpiresAt = DateTimeOffset.UtcNow.AddMinutes(2);
        PairingPinGenerated?.Invoke(_pendingPin);
    }

    private void ClearPairingPin()
    {
        _pendingPin = null;
        _pendingDeviceId = null;
        _pendingDeviceName = null;
        _pinFailureCount = 0;
        PairingCleared?.Invoke();
    }

    private static string GetString(JsonElement root, string name, string fallback = "") =>
        root.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.String
            ? p.GetString() ?? fallback
            : fallback;

    private static bool FixedTimeEquals(string a, string b)
    {
        var ba = Encoding.UTF8.GetBytes(a);
        var bb = Encoding.UTF8.GetBytes(b);
        return ba.Length == bb.Length && CryptographicOperations.FixedTimeEquals(ba, bb);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _watchdogTimer.Dispose();
        _cts.Cancel();
        try { _activeSocket?.Abort(); _activeSocket?.Dispose(); } catch { }
        try { _listener.Stop(); } catch { }
        _sendLock.Dispose();
        _cts.Dispose();
    }
}
