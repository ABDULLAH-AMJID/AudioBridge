using System;
using System.Collections.Generic;
using System.Linq;
using Avalonia.Controls;
using Avalonia.Media;
using Avalonia.Threading;
using AudioBridge.Core;
using InTheHand.Net;
using InTheHand.Net.Bluetooth;
using NAudio.CoreAudioApi;

namespace AudioBridge;

public partial class MainWindow : Window
{
    private readonly BridgeEngine _engine = new();
    private readonly List<(string Name, BluetoothAddress Address)> _btDevices = new();
    private readonly List<MMDevice> _audioDevices = new();
    private readonly System.Threading.Timer _statsTimer;

    // Controls (DeviceCombo, StartButton, …) are generated from x:Name by Avalonia.

    public MainWindow()
    {
        InitializeComponent();

        _engine.Log += AppendLog;
        _engine.StateChanged += RefreshUi;
        _engine.StartListening();

        RoleHostRadio.IsCheckedChanged += (_, _) => { if (RoleHostRadio.IsChecked == true) { _engine.Role = BridgeRole.Host; _engine.ResendHello(); } };
        RoleClientRadio.IsCheckedChanged += (_, _) => { if (RoleClientRadio.IsChecked == true) { _engine.Role = BridgeRole.Client; _engine.ResendHello(); } };

        RefreshDevicesButton.Click += (_, _) => RefreshBluetoothDevices();
        ConnectButton.Click += (_, _) =>
        {
            if (DeviceCombo.SelectedIndex >= 0 && DeviceCombo.SelectedIndex < _btDevices.Count)
                _engine.ConnectTo(_btDevices[DeviceCombo.SelectedIndex].Address);
        };
        StartButton.Click += (_, _) => { RefreshAudioDevices(); ApplyDevices(); _engine.Start(); };
        StopButton.Click += (_, _) => _engine.Stop();
        LatencyCombo.SelectionChanged += (_, _) => ApplyLatency();

        RefreshAudioDevices();
        RefreshBluetoothDevices();
        RefreshUi();

        _statsTimer = new System.Threading.Timer(_ => Dispatcher.UIThread.Post(UpdateStats), null, 1000, 1000);
    }

    private void ApplyDevices()
    {
        MMDevice? output = OutputDeviceCombo.SelectedIndex > 0 && OutputDeviceCombo.SelectedIndex - 1 < _audioDevices.Count
            ? _audioDevices[OutputDeviceCombo.SelectedIndex - 1] : null;
        MMDevice? capture = CaptureDeviceCombo.SelectedIndex > 0 && CaptureDeviceCombo.SelectedIndex - 1 < _audioDevices.Count
            ? _audioDevices[CaptureDeviceCombo.SelectedIndex - 1] : null;
        _engine.SetDevices(capture, output);
    }

    private void ApplyLatency()
    {
        if (LatencyCombo.SelectedItem is ComboBoxItem item && int.TryParse(item.Tag?.ToString(), out int ms))
            _engine.SetLatency(ms);
    }

    private void RefreshAudioDevices()
    {
        var outSel = OutputDeviceCombo.SelectedItem as string;
        var capSel = CaptureDeviceCombo.SelectedItem as string;
        _audioDevices.Clear();
        OutputDeviceCombo.Items.Clear();
        CaptureDeviceCombo.Items.Clear();
        OutputDeviceCombo.Items.Add("System default");
        CaptureDeviceCombo.Items.Add("System default");
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            foreach (var d in enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
            {
                _audioDevices.Add(d);
                OutputDeviceCombo.Items.Add(d.FriendlyName);
                CaptureDeviceCombo.Items.Add(d.FriendlyName);
            }
        }
        catch (Exception ex) { AppendLog("Audio device enumeration failed: " + ex.Message); }
        var outIdx = outSel == null ? -1 : OutputDeviceCombo.Items.IndexOf(outSel);
        var capIdx = capSel == null ? -1 : CaptureDeviceCombo.Items.IndexOf(capSel);
        OutputDeviceCombo.SelectedIndex = outIdx >= 0 ? outIdx : 0;
        CaptureDeviceCombo.SelectedIndex = capIdx >= 0 ? capIdx : 0;
    }

    private void RefreshBluetoothDevices()
    {
        _btDevices.Clear();
        DeviceCombo.Items.Clear();
        try
        {
            foreach (var (name, addr) in BluetoothControl.GetPairedDevices())
            {
                _btDevices.Add((name, addr));
                DeviceCombo.Items.Add(name);
            }
            if (_btDevices.Count == 0)
                AppendLog("No paired Bluetooth devices found. Pair the phone in Windows Bluetooth settings first.");
            else
                AppendLog($"Found {_btDevices.Count} paired Bluetooth device(s). Select one and press Connect.");
        }
        catch (Exception ex) { AppendLog("Bluetooth enumeration failed: " + ex.Message); }
    }

    private void RefreshUi()
    {
        Dispatcher.UIThread.Post(() =>
        {
            if (_engine.IsRunning)
            {
                StatusPill.Background = new SolidColorBrush(Color.FromRgb(0x2E, 0x7D, 0x32));
                StatusPillText.Text = _engine.RemoteAudioActive ? "Streaming — remote audio active" : "Streaming";
                StartButton.IsEnabled = false;
                StopButton.IsEnabled = true;
            }
            else if (_engine.IsConnected)
            {
                StatusPill.Background = new SolidColorBrush(Color.FromRgb(0xF9, 0xA8, 0x25));
                StatusPillText.Text = "Connected — press Start";
                StartButton.IsEnabled = true;
                StopButton.IsEnabled = false;
            }
            else
            {
                StatusPill.Background = new SolidColorBrush(Color.FromRgb(0x9E, 0x9E, 0x9E));
                StatusPillText.Text = "Disconnected";
                StartButton.IsEnabled = false;
                StopButton.IsEnabled = false;
            }

            // Role can't change mid-session (engine freezes it while running) —
            // keep the UI honest by disabling the radios during a stream.
            RoleHostRadio.IsEnabled = !_engine.IsRunning;
            RoleClientRadio.IsEnabled = !_engine.IsRunning;

            PeerInfoText.Text = _engine.PeerName != null
                ? $"Connected to: {_engine.PeerName} ({_engine.PeerIp})"
                : "Not connected. Pair this PC with the phone in Windows Bluetooth settings first, then select it above.";
        });
    }

    private void UpdateStats()
    {
        LatencyText.Text = _engine.LatencyMs > 0 ? $"{_engine.LatencyMs:F0} ms" : "—";
        SentText.Text = _engine.PacketsSent.ToString();
        ReceivedText.Text = _engine.PacketsReceived.ToString();
        LostText.Text = _engine.PacketsLost.ToString();
        UptimeText.Text = _engine.IsRunning
            ? $"Uptime: {(DateTime.Now - _engine.StartedAt):mm\\:ss}"
            : "Uptime: —";
    }

    private void AppendLog(string line)
    {
        Dispatcher.UIThread.Post(() =>
        {
            LogBox.Text += $"[{DateTime.Now:HH:mm:ss}] {line}\n";
            LogBox.CaretIndex = LogBox.Text.Length;
        });
    }

    protected override void OnClosed(EventArgs e)
    {
        _statsTimer.Dispose();
        _engine.Dispose();
        base.OnClosed(e);
    }
}
