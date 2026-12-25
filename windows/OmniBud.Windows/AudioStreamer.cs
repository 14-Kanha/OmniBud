using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using Concentus;
using Concentus.Enums;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using NAudio.Wave.SampleProviders;

namespace OmniBud.Windows;

/// <summary>
/// Captures Windows audio via WasapiLoopbackCapture, resamples to 48 kHz stereo in pure managed C#,
/// encodes 20 ms frames with Concentus at 160 kbps (full normalized amplitude), and streams over UDP 49154.
/// </summary>
public sealed class AudioStreamer : IDisposable
{
    private readonly EndpointController _endpointController;
    private readonly object _sync = new();

    private WasapiLoopbackCapture? _capture;
    private MMDevice? _captureDevice;
    private BufferedWaveProvider? _inputBuffer;
    private ISampleProvider? _pipeline;
    private IOpusEncoder? _encoder;
    private UdpClient? _udpClient;
    private IPEndPoint? _targetEndPoint;
    private CancellationTokenSource? _cts;
    private Task? _encodeLoopTask;

    private uint _sequenceNumber;
    private uint _timestamp;
    private uint _sessionId;
    private bool _silenceWarningActive;
    private AudioSwitchingMode _effectiveMode;
    private bool _disposed;

    public bool IsStreaming { get; private set; }
    public uint SessionId => _sessionId;
    public AudioSwitchingMode EffectiveMode => _effectiveMode;
    public bool SilenceWarningActive => _silenceWarningActive;

    public event Action<bool>? SilenceWarningChanged;
    public event Action<float>? AudioLevelChanged;
    public event Action<string>? StreamError;

    public AudioStreamer(EndpointController endpointController)
    {
        _endpointController = endpointController;
    }

    public (uint SessionId, AudioSwitchingMode EffectiveMode) Start(
        IPAddress targetIp,
        int targetUdpPort,
        AudioSwitchingMode requestedMode,
        bool perAppRoutingEnabled = false,
        IReadOnlyCollection<string>? targetProcessNames = null)
    {
        lock (_sync)
        {
            StopLocked();

            var (device, effectiveMode) = _endpointController.ActivateStreaming(
                requestedMode,
                perAppRoutingEnabled,
                targetProcessNames);
            _captureDevice = device;
            _effectiveMode = effectiveMode;
            _silenceWarningActive = false;

            _sessionId = BitConverter.ToUInt32(RandomNumberGenerator.GetBytes(4), 0);
            if (_sessionId == 0) _sessionId = 1;
            _sequenceNumber = 0;
            _timestamp = 0;

            _targetEndPoint = new IPEndPoint(targetIp, targetUdpPort);
            _udpClient = new UdpClient();
            _udpClient.Client.SendBufferSize = 64 * 1024;

            _encoder = OpusCodecFactory.CreateEncoder(
                ProtocolConstants.SampleRate,
                ProtocolConstants.Channels,
                OpusApplication.OPUS_APPLICATION_AUDIO);
            _encoder.Bitrate = ProtocolConstants.OpusBitrateBps;
            _encoder.UseVBR = false; // CBR preserves steady packet timing and quality regardless of gain slider.
            _encoder.Complexity = 6;

            _capture = new WasapiLoopbackCapture(device);
            var format = _capture.WaveFormat;

            _inputBuffer = new BufferedWaveProvider(format)
            {
                DiscardOnBufferOverflow = true,
                BufferDuration = TimeSpan.FromMilliseconds(200),
                ReadFully = false
            };

            // Build pure-managed conversion chain to 48 kHz stereo float32 (zero native DLLs).
            ISampleProvider sampleProvider = _inputBuffer.ToSampleProvider();
            if (sampleProvider.WaveFormat.Channels == 1)
            {
                sampleProvider = new MonoToStereoSampleProvider(sampleProvider);
            }
            else if (sampleProvider.WaveFormat.Channels > 2)
            {
                var multi = new MultiplexingSampleProvider(new[] { sampleProvider }, 2);
                multi.ConnectInputToOutput(0, 0);
                multi.ConnectInputToOutput(1, 1);
                sampleProvider = multi;
            }

            if (sampleProvider.WaveFormat.SampleRate != ProtocolConstants.SampleRate)
            {
                sampleProvider = new WdlResamplingSampleProvider(sampleProvider, ProtocolConstants.SampleRate);
            }

            _pipeline = sampleProvider;

            _capture.DataAvailable += OnCaptureDataAvailable;
            _capture.RecordingStopped += OnCaptureStopped;

            _cts = new CancellationTokenSource();
            var token = _cts.Token;
            IsStreaming = true;

            _capture.StartRecording();
            _encodeLoopTask = Task.Factory.StartNew(
                () => RunEncodeLoop(token),
                token,
                TaskCreationOptions.LongRunning,
                TaskScheduler.Default);

            return (_sessionId, _effectiveMode);
        }
    }

    private void OnCaptureDataAvailable(object? sender, WaveInEventArgs e)
    {
        if (e.BytesRecorded > 0 && _inputBuffer != null)
        {
            _inputBuffer.AddSamples(e.Buffer, 0, e.BytesRecorded);
        }
    }

    private void OnCaptureStopped(object? sender, StoppedEventArgs e)
    {
        if (e.Exception != null)
        {
            StreamError?.Invoke(e.Exception.Message);
        }
    }

    private void RunEncodeLoop(CancellationToken ct)
    {
        const int frameSamples = ProtocolConstants.FrameSizePerChannel * ProtocolConstants.Channels; // 1920 floats/shorts per 20 ms
        var floatBuf = new float[frameSamples];
        var pcmBuf = new short[frameSamples];
        var packetBuf = new byte[ProtocolConstants.UdpHeaderBytes + ProtocolConstants.MaxOpusPayloadBytes];

        var consecutiveSilentFrames = 0;
        var framesSinceStart = 0;
        var activeCheckCounter = 0;
        var anySessionActive = false;

        try
        {
            while (!ct.IsCancellationRequested)
            {
                var pipeline = _pipeline;
                var encoder = _encoder;
                var udp = _udpClient;
                var target = _targetEndPoint;
                if (pipeline == null || encoder == null || udp == null || target == null)
                    break;

                var read = ReadExactFrame(pipeline, floatBuf, ct);
                if (!read)
                {
                    // Emit short idle sleep when WASAPI loopback pauses delivering packets.
                    Thread.Sleep(2);
                    continue;
                }

                // Convert full-scale float32 [-1, 1] -> PCM16 without applying user volume slider.
                double sumSquares = 0;
                for (var i = 0; i < frameSamples; i++)
                {
                    var sample = Math.Clamp(floatBuf[i], -1.0f, 1.0f);
                    sumSquares += sample * sample;
                    pcmBuf[i] = (short)Math.Clamp(sample * 32767.0f, short.MinValue, short.MaxValue);
                }

                framesSinceStart++;
                var rms = Math.Sqrt(sumSquares / frameSamples);
                AudioLevelChanged?.Invoke((float)Math.Clamp(rms * 4.0, 0.0, 1.0));

                // Silence detector only applies to Endpoint Mute Mode (driver may zero loopback on mute).
                if (_effectiveMode == AudioSwitchingMode.EndpointMute && _captureDevice != null)
                {
                    if (++activeCheckCounter >= 25) // ~500 ms interval
                    {
                        activeCheckCounter = 0;
                        anySessionActive = _endpointController.HasActiveSessionPeak(_captureDevice);
                    }

                    if (framesSinceStart > 50 && anySessionActive && rms < 1e-6)
                    {
                        consecutiveSilentFrames++;
                        if (consecutiveSilentFrames >= 150 && !_silenceWarningActive) // ~3.0 seconds
                        {
                            _silenceWarningActive = true;
                            SilenceWarningChanged?.Invoke(true);
                        }
                    }
                    else if (rms >= 1e-4)
                    {
                        consecutiveSilentFrames = 0;
                        if (_silenceWarningActive)
                        {
                            _silenceWarningActive = false;
                            SilenceWarningChanged?.Invoke(false);
                        }
                    }
                }

                var encodedBytes = encoder.Encode(
                    pcmBuf.AsSpan(),
                    ProtocolConstants.FrameSizePerChannel,
                    packetBuf.AsSpan(ProtocolConstants.UdpHeaderBytes, ProtocolConstants.MaxOpusPayloadBytes),
                    ProtocolConstants.MaxOpusPayloadBytes);

                if (encodedBytes > 0)
                {
                    var flags = _sequenceNumber == 0 ? (ushort)1 : (ushort)0;
                    ProtocolConstants.WriteAudioHeader(
                        packetBuf.AsSpan(0, ProtocolConstants.UdpHeaderBytes),
                        _sequenceNumber++,
                        _timestamp,
                        _sessionId,
                        (ushort)encodedBytes,
                        flags);

                    _timestamp += ProtocolConstants.FrameSizePerChannel;
                    udp.Send(packetBuf, ProtocolConstants.UdpHeaderBytes + encodedBytes, target);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal stop.
        }
        catch (Exception ex)
        {
            StreamError?.Invoke(ex.Message);
        }
    }

    private bool ReadExactFrame(ISampleProvider provider, float[] dest, CancellationToken ct)
    {
        var filled = 0;
        var idleSpins = 0;
        while (filled < dest.Length && !ct.IsCancellationRequested)
        {
            var n = provider.Read(dest, filled, dest.Length - filled);
            if (n > 0)
            {
                filled += n;
                idleSpins = 0;
            }
            else
            {
                // Avoid busy-spinning when no audio is buffered.
                if (++idleSpins > 8 && filled == 0)
                    return false;
                Thread.Sleep(2);
            }
        }
        return filled == dest.Length;
    }

    public void Stop()
    {
        lock (_sync)
        {
            StopLocked();
        }
    }

    private void StopLocked()
    {
        IsStreaming = false;
        var wasWarning = _silenceWarningActive;
        _silenceWarningActive = false;

        try { _cts?.Cancel(); } catch { }

        try
        {
            if (_capture != null)
            {
                _capture.DataAvailable -= OnCaptureDataAvailable;
                _capture.RecordingStopped -= OnCaptureStopped;
                _capture.StopRecording();
                _capture.Dispose();
                _capture = null;
            }
        }
        catch { }

        try
        {
            _encodeLoopTask?.Wait(500);
        }
        catch { }
        _encodeLoopTask = null;

        _inputBuffer = null;
        _pipeline = null;

        if (_encoder is IDisposable dispEncoder)
        {
            try { dispEncoder.Dispose(); } catch { }
        }
        _encoder = null;

        try { _udpClient?.Dispose(); } catch { }
        _udpClient = null;
        _targetEndPoint = null;

        try { _cts?.Dispose(); } catch { }
        _cts = null;

        try { _captureDevice?.Dispose(); } catch { }
        _captureDevice = null;

        // Immediately unmute / restore default playback endpoint.
        _endpointController.RestoreSpeakers();

        if (wasWarning)
        {
            SilenceWarningChanged?.Invoke(false);
        }
        AudioLevelChanged?.Invoke(0f);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        Stop();
    }
}
