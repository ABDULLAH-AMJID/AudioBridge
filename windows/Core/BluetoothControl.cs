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
        _stream = client.GetStream();
        // UTF-8 without BOM — the Android side reads plain lines.
        _writer = new StreamWriter(_stream, new UTF8Encoding(false)) { AutoFlush = true };
        Connected?.Invoke();
        _ = Task.Run(ReadLoop);
    }

    private void ReadLoop()
    {
        try
        {
            var reader = new StreamReader(_stream!, Encoding.UTF8, false);
            string? line;
            while ((line = reader.ReadLine()) != null)
                MessageReceived?.Invoke(line);
        }
        catch { /* connection dropped */ }
        bool wasConnected = _stream != null;
        _stream = null;
        _writer = null;
        if (wasConnected && !_disposed)
            Disconnected?.Invoke("Bluetooth connection closed");
    }

    public void Send(string json)
    {
        try { _writer?.WriteLine(json); } catch { /* peer gone */ }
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
