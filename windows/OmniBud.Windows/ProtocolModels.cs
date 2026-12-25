using System.Buffers.Binary;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace OmniBud.Windows;

public static class ProtocolConstants
{
    public const int DiscoveryUdpPort = 49152;
    public const int ControlWebSocketPort = 49153;
    public const int AudioUdpPort = 49154;
    public const int ProtocolVersion = 1;
    public const string MdnsServiceType = "_omnibud._tcp";
    public const string DiscoverRequestMagic = "OMNIBUD_DISCOVER_V1";

    public const int SampleRate = 48000;
    public const int Channels = 2;
    public const int FrameDurationMs = 20;
    public const int FrameSizePerChannel = SampleRate * FrameDurationMs / 1000; // 960
    public const int OpusBitrateBps = 160000;
    public const int UdpHeaderBytes = 16;
    public const int MaxOpusPayloadBytes = 1276;

    public const int HeartbeatIntervalMs = 1000;
    public const int HeartbeatTimeoutMs = 3000; // 3 consecutive missed heartbeats

    public static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull
    };

    public static string ModeToWire(AudioSwitchingMode mode) =>
        mode == AudioSwitchingMode.VirtualCable ? "virtual_cable" : "endpoint_mute";

    /// <summary>
    /// Writes the 16-byte big-endian OmniBud audio packet header:
    /// [seq:4][timestamp:4][sessionId:4][payloadLength:2][flags:2]
    /// </summary>
    public static void WriteAudioHeader(
        Span<byte> dest,
        uint sequenceNumber,
        uint timestamp,
        uint sessionId,
        ushort payloadLength,
        ushort flags = 0)
    {
        BinaryPrimitives.WriteUInt32BigEndian(dest[0..4], sequenceNumber);
        BinaryPrimitives.WriteUInt32BigEndian(dest[4..8], timestamp);
        BinaryPrimitives.WriteUInt32BigEndian(dest[8..12], sessionId);
        BinaryPrimitives.WriteUInt16BigEndian(dest[12..14], payloadLength);
        BinaryPrimitives.WriteUInt16BigEndian(dest[14..16], flags);
    }
}

public sealed record PhoneMediaState(
    string Title,
    string Artist,
    bool IsPlaying,
    string? AlbumArtBase64,
    float PhoneMediaVolume);
