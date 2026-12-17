using System.Net;
using System.Net.Sockets;

namespace AudioBridge.Core;

/// <summary>
/// UDP transport for PCM audio frames.
/// Packet layout: [seq:u32 LE][timestamp:u64 LE][payloadLen:u16 LE][PCM16 payload]
/// </summary>
public sealed class UdpAudioTransport : IDisposable
{
    public const int DefaultPort = 47821;

    private UdpClient? _udp;
    private CancellationTokenSource? _cts;

    public int Port { get; private set; }
    public long Sent { get; private set; }
    public long Received { get; private set; }

    /// <summary>When set, only datagrams from this IP are accepted (session binding).</summary>
    public IPAddress? PeerAddress { get; set; }

    public event Action<uint, byte[]>? PacketReceived;

    /// <summary>Resets per-session counters (call at stream start).</summary>
    public void ResetCounters() { Sent = 0; Received = 0; }

    public void StartListener(int port)
    {
        if (_udp != null) return; // already listening (socket persists across sessions)
        Port = port;
        _udp = new UdpClient(port);
        _cts = new CancellationTokenSource();
        _ = ReceiveLoop(_cts.Token);
    }

    private async Task ReceiveLoop(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            UdpReceiveResult result;
            try { result = await _udp!.ReceiveAsync(ct); }
            catch (OperationCanceledException) { break; }
            catch { continue; }

            var data = result.Buffer;
            // Only accept audio from the Bluetooth-negotiated peer (audit AB-09).
            if (PeerAddress != null && !result.RemoteEndPoint.Address.Equals(PeerAddress)) continue;
            // Strict framing: exact datagram size and exact 5 ms payload only.
            if (data.Length != 14 + AudioFormat.FrameBytes) continue;
            uint seq = BitConverter.ToUInt32(data, 0);
            ushort len = BitConverter.ToUInt16(data, 12);
            if (len != AudioFormat.FrameBytes) continue;
            var payload = new byte[len];
            Buffer.BlockCopy(data, 14, payload, 0, len);
            Received++;
            PacketReceived?.Invoke(seq, payload);
        }
    }

    public void Send(uint seq, byte[] payload, IPEndPoint target)
    {
        if (_udp == null) return;
        var data = new byte[14 + payload.Length];
        BitConverter.GetBytes(seq).CopyTo(data, 0);
        BitConverter.GetBytes(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()).CopyTo(data, 4);
        BitConverter.GetBytes((ushort)payload.Length).CopyTo(data, 12);
        payload.CopyTo(data, 14);
        try { _udp.Send(data, data.Length, target); Sent++; }
        catch { /* network hiccup — frame is simply dropped */ }
    }

    /// <summary>Sends a raw datagram without the audio header — used for firewall hole-punching.</summary>
    public void SendRaw(byte[] data, IPEndPoint target)
    {
        if (_udp == null) return;
        try { _udp.Send(data, data.Length, target); } catch { /* best effort */ }
    }

    /// <summary>Best-effort primary LAN IPv4 address of this machine.</summary>
    public static string GetLocalIpAddress()
    {
        try
        {
            var host = Dns.GetHostEntry(Dns.GetHostName());
            foreach (var addr in host.AddressList)
            {
                if (addr.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(addr))
                    return addr.ToString();
            }
        }
        catch { /* fall through */ }
        return "127.0.0.1";
    }

    public void Dispose()
    {
        _cts?.Cancel();
        _udp?.Close();
    }
}
