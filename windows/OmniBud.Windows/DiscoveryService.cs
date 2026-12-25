using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using Makaretu.Dns;

namespace OmniBud.Windows;

/// <summary>
/// Advertises OmniBud on the LAN via mDNS (_omnibud._tcp) and answers UDP broadcast fallback queries on port 49152.
/// </summary>
public sealed class DiscoveryService : IDisposable
{
    private readonly string _pcId;
    private readonly string _pcName;
    private readonly ServiceDiscovery _serviceDiscovery = new();
    private readonly ServiceProfile _profile;
    private readonly CancellationTokenSource _cts = new();
    private UdpClient? _udpResponder;
    private Task? _udpLoopTask;
    private bool _disposed;

    public DiscoveryService(string pcId, string pcName)
    {
        _pcId = pcId;
        _pcName = pcName;
        var instanceName = $"{SanitizeInstanceName(pcName)}-{pcId[..Math.Min(6, pcId.Length)]}";
        _profile = new ServiceProfile(instanceName, ProtocolConstants.MdnsServiceType, ProtocolConstants.ControlWebSocketPort);
        _profile.AddProperty("pcId", _pcId);
        _profile.AddProperty("pcName", _pcName);
        _profile.AddProperty("wsPort", ProtocolConstants.ControlWebSocketPort.ToString());
        _profile.AddProperty("ver", ProtocolConstants.ProtocolVersion.ToString());
    }

    public void Start()
    {
        try
        {
            _serviceDiscovery.Advertise(_profile);
            _serviceDiscovery.Announce(_profile);
        }
        catch
        {
            // Continue with UDP broadcast fallback even if mDNS socket fails on restricted adapters.
        }

        try
        {
            _udpResponder = new UdpClient();
            _udpResponder.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _udpResponder.Client.Bind(new IPEndPoint(IPAddress.Any, ProtocolConstants.DiscoveryUdpPort));
            _udpResponder.EnableBroadcast = true;
            _udpLoopTask = Task.Run(() => RunUdpFallbackLoopAsync(_cts.Token));
        }
        catch
        {
            // Port in use or blocked; mDNS remains active.
        }
    }

    private async Task RunUdpFallbackLoopAsync(CancellationToken ct)
    {
        if (_udpResponder == null) return;

        var replyJson = JsonSerializer.Serialize(new
        {
            type = "discover_reply",
            pcId = _pcId,
            pcName = _pcName,
            wsPort = ProtocolConstants.ControlWebSocketPort,
            protocolVersion = ProtocolConstants.ProtocolVersion
        }, ProtocolConstants.JsonOptions);
        var replyBytes = Encoding.UTF8.GetBytes(replyJson);

        while (!ct.IsCancellationRequested)
        {
            try
            {
                var result = await _udpResponder.ReceiveAsync(ct);
                var message = Encoding.UTF8.GetString(result.Buffer).Trim();
                if (string.Equals(message, ProtocolConstants.DiscoverRequestMagic, StringComparison.Ordinal))
                {
                    await _udpResponder.SendAsync(replyBytes, result.RemoteEndPoint, ct);
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
                // Transient socket errors should not tear down discovery.
                await Task.Delay(250, ct).ConfigureAwait(false);
            }
        }
    }

    private static string SanitizeInstanceName(string raw)
    {
        var cleaned = new string(raw.Where(ch => char.IsLetterOrDigit(ch) || ch == '-').ToArray());
        return string.IsNullOrWhiteSpace(cleaned) ? "OmniBudPC" : cleaned;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _cts.Cancel();
        try { _serviceDiscovery.Unadvertise(_profile); } catch { }
        try { _serviceDiscovery.Dispose(); } catch { }
        try { _udpResponder?.Dispose(); } catch { }
        _cts.Dispose();
    }
}
