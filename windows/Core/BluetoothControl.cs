using System.Text;
using InTheHand.Net;
using InTheHand.Net.Bluetooth;
using InTheHand.Net.Sockets;

namespace AudioBridge.Core;

/// <summary>
/// Bluetooth SPP (RFCOMM) control channel — newline-delimited JSON messages.
/// Both sides listen on the standard Serial Port UUID; either side may initiate.
/// </summary>
public sealed class BluetoothControl : IDisposable
{
    private BluetoothClient? _client;
    private BluetoothListener? _listener;
    private Stream? _stream;
    private StreamWriter? _writer;
    private readonly object _writeLock = new();
    private CancellationTokenSource? _cts;
    private volatile bool _disposed;

    public bool IsConnected => _stream != null;

    public event Action<string>? MessageReceived;
    public event Action? Connected;
    public event Action<string>? Disconnected;

    public void StartListening()
    {
        try
        {
            _listener = new BluetoothListener(BluetoothService.SerialPort);
            _listener.Start();
            _cts = new CancellationTokenSource();
            var ct = _cts.Token;
            _ = Task.Run(() => AcceptLoop(ct));
        }
        catch (Exception ex)
        {
            Disconnected?.Invoke("Bluetooth listen failed: " + ex.Message);
        }
    }

    private void AcceptLoop(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && !_disposed)
        {
            BluetoothClient client;
            try
            {
                client = _listener!.AcceptBluetoothClient();
            }
            catch (ObjectDisposedException) { return; }
            catch { if (ct.IsCancellationRequested) return; Thread.Sleep(500); continue; }

            if (_stream != null) { try { client.Close(); } catch { } continue; } // one session at a time
            Attach(client);
            while (_stream != null && !ct.IsCancellationRequested) Thread.Sleep(300);
        }
    }

    public void Connect(BluetoothAddress address)
    {
        _ = Task.Run(() =>
        {
            // One automatic retry: the first WinRT-backed attempt can fail
            // transiently ("Parameter 'index'") right after pairing.
            for (var attempt = 1; attempt <= 2; attempt++)
            {
                try
                {
                    var c = new BluetoothClient();
                    c.Connect(address, BluetoothService.SerialPort);
                    Attach(c);
                    return;
                }
                catch (Exception ex)
                {
                    if (attempt == 2)
                        Disconnected?.Invoke("Bluetooth connect failed: " + ex.Message);
                    else
                        Thread.Sleep(1200);
                }
            }
        });
    }

    private void Attach(BluetoothClient client)
    {
        _client = client;
        var stream = client.GetStream();
        lock (_writeLock)
        {
            _stream = stream;
            // UTF-8 without BOM — the Android side reads plain lines.
            _writer = new StreamWriter(stream, new UTF8Encoding(false)) { AutoFlush = true };
        }
        Connected?.Invoke();
        _ = Task.Run(ReadLoop);
    }

    private void ReadLoop()
    {
        Stream? mine;
        lock (_writeLock) { mine = _stream; }
        if (mine == null) return;
        try
        {
            // Line-framed reads are safe against partial RFCOMM chunks.
            var reader = new StreamReader(mine, Encoding.UTF8, false);
            string? line;
            while ((line = reader.ReadLine()) != null)
                MessageReceived?.Invoke(line);
        }
        catch { /* connection dropped */ }
        // Only clear state if this reader still owns the active session —
        // a newer connection must not be torn down by a stale reader.
        bool owned = false;
        lock (_writeLock)
        {
            if (ReferenceEquals(_stream, mine))
            {
                _stream = null;
                _writer = null;
                owned = true;
            }
        }
        if (owned && !_disposed)
            Disconnected?.Invoke("Bluetooth connection closed");
    }

    public void Send(string json)
    {
        // StreamWriter is not thread-safe — serialize writes (audit AB-016).
        try { lock (_writeLock) { _writer?.WriteLine(json); } } catch { /* peer gone */ }
    }

    /// <summary>Lists Bluetooth devices already paired with this PC.</summary>
    public static List<(string Name, BluetoothAddress Address)> GetPairedDevices()
    {
        var list = new List<(string, BluetoothAddress)>();
        using var c = new BluetoothClient();
        foreach (var d in c.PairedDevices)
            list.Add((d.DeviceName, d.DeviceAddress));
        return list;
    }

    public void Dispose()
    {
        _disposed = true;
        try { _cts?.Cancel(); } catch { }
        try { _stream?.Close(); } catch { }
        try { _client?.Close(); } catch { }
        try { _listener?.Stop(); } catch { }
    }
}
