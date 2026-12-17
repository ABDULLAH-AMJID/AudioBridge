using System.Net;
using InTheHand.Net;
using InTheHand.Net.Bluetooth;
using NAudio.CoreAudioApi;

namespace AudioBridge.Core;

public enum BridgeRole { Host, Client }

/// <summary>
/// Orchestrates one device's side of AudioBridge.
/// Host  = earphone is connected here; receives + plays the other device's audio,
///         auto-pauses local media while the stream is active.
/// Client = captures this device's system audio and streams it to the Host.
/// </summary>
public sealed class BridgeEngine : IDisposable
{
    private BridgeRole _role = BridgeRole.Host;
    private BridgeRole? _activeRole;

    /// <summary>
    /// Configured role. Frozen while streaming: changing it mid-session would
    /// make Stop() tear down the wrong resources (audit AB-003).
    /// </summary>
    public BridgeRole Role
    {
        get => _role;
        set { if (!IsRunning) _role = value; }
    }

    public bool IsConnected { get; private set; }
    public bool IsRunning { get; private set; }
    public string? PeerName { get; private set; }
    public string? PeerIp { get; private set; }
    public double LatencyMs { get; private set; }
    public bool RemoteAudioActive { get; private set; }
    public DateTime StartedAt { get; private set; }

    public event Action<string>? Log;
    public event Action? StateChanged;

    private readonly BluetoothControl _bt = new();
    private readonly UdpAudioTransport _udp = new();
    private readonly MediaPause _mediaPause = new();

    private AudioCapture? _capture;
    private AudioPlayer? _player;
    private uint _sendSeq;
    private IPEndPoint? _peerEndpoint;
    private CancellationTokenSource? _pingCts;
    private MMDevice? _captureDevice;
    private MMDevice? _outputDevice;
    private int _latencyMs = 30;

    public long PacketsSent => _udp.Sent;
    public long PacketsReceived => _udp.Received;
    public long PacketsLost => _player?.Jitter.Lost ?? 0;

    public void SetDevices(MMDevice? capture, MMDevice? output)
    {
        _captureDevice = capture;
        _outputDevice = output;
    }

    public void SetLatency(int latencyMs) => _latencyMs = latencyMs;

    // ------------------------------------------------------------- connection

    public void StartListening()
    {
        _bt.StartListening();
        Log?.Invoke("Listening for incoming Bluetooth connections…");
    }

    public void ConnectTo(BluetoothAddress address)
    {
        Log?.Invoke($"Connecting to {address}…");
        _bt.Connect(address);
    }

    private void OnBtConnected()
    {
        IsConnected = true;
        Log?.Invoke("Bluetooth connected. Sending HELLO…");
        SendHello();
        StateChanged?.Invoke();
    }

    private void SendHello()
    {
        var msg = ControlMessage.Hello(
            Environment.MachineName,
            "windows",
            Role == BridgeRole.Host ? "host" : "client",
            UdpAudioTransport.DefaultPort,
            UdpAudioTransport.GetLocalIpAddress());
        _bt.Send(msg.ToJson());
    }

    private void OnBtMessage(string json)
    {
        var msg = ControlMessage.FromJson(json);
        if (msg == null) return;

        switch (msg.Type)
        {
            case ControlMessage.Types.Hello:
                PeerName = msg.DeviceName;
                PeerIp = msg.IpAddress;
                if (IPAddress.TryParse(msg.IpAddress, out var ip))
                    _peerEndpoint = new IPEndPoint(ip, msg.UdpPort);
                Log?.Invoke($"Peer: {msg.DeviceName} ({msg.DeviceType}, role={msg.Role}) at {msg.IpAddress}:{msg.UdpPort}");
                StateChanged?.Invoke();
                break;

            case ControlMessage.Types.AudioStart:
                if (Role == BridgeRole.Host && !RemoteAudioActive)
                {
                    RemoteAudioActive = true;
                    _loggedAudioData = false;
                    Log?.Invoke("Remote audio started — pausing local media…");
                    _ = _mediaPause.PauseAsync();
                    StateChanged?.Invoke();
                }
                break;

            case ControlMessage.Types.AudioStop:
                if (Role == BridgeRole.Host && RemoteAudioActive)
                {
                    RemoteAudioActive = false;
                    Log?.Invoke("Remote audio stopped — resuming local media…");
                    _ = _mediaPause.ResumeAsync();
                    StateChanged?.Invoke();
                }
                break;

            case ControlMessage.Types.Ping:
                _bt.Send(ControlMessage.Pong(msg.Timestamp, 0).ToJson());
                break;

            case ControlMessage.Types.Pong:
                LatencyMs = (DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - msg.Timestamp) / 2.0;
                break;

            case ControlMessage.Types.Bye:
                Log?.Invoke("Peer disconnected.");
                break;
        }
    }

    private void OnBtDisconnected(string reason)
    {
        IsConnected = false;
        PeerName = null;
        PeerIp = null;
        Log?.Invoke(reason);
        if (IsRunning)
        {
            // Bluetooth is the only control channel — without it the stream
            // cannot be commanded. Stop cleanly and resume any media this
            // session paused (audit AB-004 / zombie stream).
            Log?.Invoke("Bluetooth lost — stopping stream.");
            Stop();
        }
        _peerEndpoint = null;
        StateChanged?.Invoke();
    }

    // ------------------------------------------------------------- streaming

    public void Start()
    {
        if (IsRunning) return;
        if (!IsConnected)
        {
            Log?.Invoke("⚠ Connect to the other device first.");
            return;
        }
        if (_peerEndpoint == null)
        {
            Log?.Invoke("⚠ Waiting for peer HELLO (check the other device is connected)…");
            return;
        }

        IsRunning = true;
        StartedAt = DateTime.Now;
        _activeRole = Role;
        _udp.ResetCounters();
        _udp.PeerAddress = _peerEndpoint?.Address;
        try
        {
            _udp.StartListener(UdpAudioTransport.DefaultPort);

            if (_activeRole == BridgeRole.Host)
            {
                _player = new AudioPlayer();
                _udp.PacketReceived += OnAudioPacket;
                _player.Start(_outputDevice, _latencyMs);
                LogPlaybackTarget();
                Log?.Invoke("Host started — listening for audio stream…");
                if (_peerEndpoint is { } ep)
                {
                    _punchCts = new CancellationTokenSource();
                    _ = PunchLoop(ep, _punchCts.Token);
                }
            }
            else
            {
                _capture = new AudioCapture();
                _capture.FrameReady += OnCaptureFrame;
                _capture.AudioActivityChanged += OnAudioActivity;
                _capture.Start(_captureDevice);
                _pingCts = new CancellationTokenSource();
                _ = PingLoop(_pingCts.Token);
                Log?.Invoke("Client started — capturing system audio…");
            }
        }
        catch (Exception ex)
        {
            RollbackStart();
            Log?.Invoke("Start failed: " + ex.Message);
        }
        StateChanged?.Invoke();
    }

    /// <summary>Undoes a partially completed Start() so IsRunning never lies (audit AB-018).</summary>
    private void RollbackStart()
    {
        IsRunning = false;
        _punchCts?.Cancel(); _punchCts = null;
        _pingCts?.Cancel(); _pingCts = null;
        _udp.PacketReceived -= OnAudioPacket;
        try { _capture?.Dispose(); } catch { /* partial init */ }
        _capture = null;
        try { _player?.Dispose(); } catch { /* partial init */ }
        _player = null;
        _activeRole = null;
    }

    /// <summary>Re-announces this device after a role change so the peer sees the new role (audit H3).</summary>
    public void ResendHello()
    {
        if (IsConnected) SendHello();
    }

    public void Stop()
    {
        if (!IsRunning) return;
        IsRunning = false;
        _pingCts?.Cancel();
        _punchCts?.Cancel();
        _punchCts = null;

        if ((_activeRole ?? Role) == BridgeRole.Client)
        {
            _bt.Send(ControlMessage.AudioStop().ToJson());
            _capture?.Dispose();
            _capture = null;
        }
        else
        {
            _udp.PacketReceived -= OnAudioPacket;
            _player?.Dispose();
            _player = null;
            if (RemoteAudioActive)
            {
                RemoteAudioActive = false;
                _ = _mediaPause.ResumeAsync();
            }
        }
        _activeRole = null;
        _udp.PeerAddress = null;
        Log?.Invoke("Streaming stopped.");
        StateChanged?.Invoke();
    }

    private void OnCaptureFrame(float[] pcm)
    {
        if (_peerEndpoint == null) return;
        var payload = new byte[AudioFormat.FrameBytes];
        AudioFormat.FloatsToPcm16(pcm, 0, AudioFormat.FrameFloats, payload, 0);
        _udp.Send(_sendSeq++, payload, _peerEndpoint);
    }

    private void OnAudioActivity(bool active)
    {
        _bt.Send(active ? ControlMessage.AudioStart().ToJson() : ControlMessage.AudioStop().ToJson());
        Log?.Invoke(active ? "Local audio detected → AUDIO_START sent" : "Local audio silent → AUDIO_STOP sent");
    }

    private CancellationTokenSource? _punchCts;

    /// <summary>
    /// Periodic UDP "punch" packets to the peer while hosting. This opens a
    /// stateful path in Windows Firewall / third-party firewalls so the
    /// peer's inbound audio is accepted as reply traffic.
    /// </summary>
    private async Task PunchLoop(IPEndPoint target, CancellationToken ct)
    {
        var hole = new byte[] { 0x41, 0x42, 0x50, 0x31 }; // "ABP1" — shorter than the audio header, ignored by receivers
        while (!ct.IsCancellationRequested && IsRunning)
        {
            _udp.SendRaw(hole, target);
            try { await Task.Delay(1000, ct); } catch { break; }
        }
    }

    /// <summary>Logs where host audio is actually rendering (device, volume, mute).</summary>
    private void LogPlaybackTarget()
    {
        try
        {
            using var en = new MMDeviceEnumerator();
            MMDevice? owned = null;
            var d = _outputDevice;
            if (d == null)
                d = owned = en.GetDefaultAudioEndpoint(DataFlow.Render, NAudio.CoreAudioApi.Role.Multimedia);
            var vol = d.AudioEndpointVolume;
            Log?.Invoke($"Playing to: {d.FriendlyName} (volume {Math.Round(vol.MasterVolumeLevelScalar * 100)}%, muted: {vol.Mute})");
            owned?.Dispose();
        }
        catch (Exception ex) { Log?.Invoke("Output device info unavailable: " + ex.Message); }
    }

    private bool _loggedAudioData;

    private void OnAudioPacket(uint seq, byte[] payload)
    {
        if (_player == null) return;
        if (payload.Length < 2) return;
        if (!_loggedAudioData)
        {
            _loggedAudioData = true;
            Log?.Invoke("Audio data received — playing through the earphone…");
        }
        float[] pcm = AudioFormat.Pcm16ToFloats(payload, 0, payload.Length & ~1);
        _player.Jitter.Push(seq, pcm);
    }

    private async Task PingLoop(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            _bt.Send(ControlMessage.Ping(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()).ToJson());
            try { await Task.Delay(2000, ct); } catch { break; }
        }
    }

    // ------------------------------------------------------------- lifecycle

    public BridgeEngine()
    {
        _bt.Connected += OnBtConnected;
        _bt.MessageReceived += OnBtMessage;
        _bt.Disconnected += OnBtDisconnected;
    }

    public void Dispose()
    {
        Stop();
        _bt.Dispose();
        _udp.Dispose();
    }
}
