using NAudio.CoreAudioApi;
using NAudio.Wave;
using NAudio.Wave.SampleProviders;

namespace AudioBridge.Core;

/// <summary>
/// Captures the full system audio mix of a render device via WASAPI loopback
/// and emits fixed 5 ms PCM frames (48 kHz stereo float) plus audio-activity events.
/// Any native loopback format (rate / channels) is converted to the wire format:
/// BufferedWaveProvider → float sample provider → resample → stereo → frame packer.
/// </summary>
public sealed class AudioCapture : IDisposable
{
    private WasapiLoopbackCapture? _capture;
    private BufferedWaveProvider? _buffered;
    private ISampleProvider? _pipeline;
    private Thread? _pullThread;
    private volatile bool _stop;
    private int _filled;

    private bool _active;
    private long _lastActiveTicks;
    private readonly System.Threading.Timer _silenceTimer;

    /// <summary>Raised with one 5 ms PCM frame (interleaved stereo floats).</summary>
    public event Action<float[]>? FrameReady;

    /// <summary>Raised when real (non-silent) audio starts / stops.</summary>
    public event Action<bool>? AudioActivityChanged;

    public AudioCapture()
    {
        _silenceTimer = new System.Threading.Timer(_ => CheckSilence(), null, 400, 400);
    }

    public void Start(MMDevice? device)
    {
        _capture = device == null
            ? new WasapiLoopbackCapture()
            : new WasapiLoopbackCapture(device);
        _capture.DataAvailable += OnDataAvailable;
        _capture.StartRecording();

        // The native loopback format (mix format) is only known after StartRecording.
        var fmt = _capture.WaveFormat
            ?? throw new InvalidOperationException("Loopback capture format unavailable.");
        _buffered = new BufferedWaveProvider(fmt)
        {
            BufferDuration = TimeSpan.FromSeconds(1),
            DiscardOnBufferOverflow = true,
            // ReadFully=false: Read() returns only real captured samples (never
            // zero-padded), so the pull loop is paced by the audio clock instead
            // of flooding UDP with synthetic silence frames (audit AB-03).
            ReadFully = false,
        };

        ISampleProvider sp = _buffered.ToSampleProvider();
        if (sp.WaveFormat.SampleRate != AudioFormat.SampleRate)
            sp = new WdlResamplingSampleProvider(sp, AudioFormat.SampleRate);
        if (sp.WaveFormat.Channels == 1)
            sp = new MonoToStereoSampleProvider(sp);
        else if (sp.WaveFormat.Channels > 2)
            sp = new DownmixStereoSampleProvider(sp);
        _pipeline = sp;

        _filled = 0;
        _stop = false;
        _pullThread = new Thread(PullLoop) { IsBackground = true, Name = "AudioBridge-Capture" };
        _pullThread.Start();
    }

    private void OnDataAvailable(object? sender, WaveInEventArgs e)
    {
        var b = _buffered;
        if (b == null) return; // brief window before the pipeline is built
        try { b.AddSamples(e.Buffer, 0, e.BytesRecorded); } catch { /* overflow race */ }
    }

    private void PullLoop()
    {
        var work = new float[AudioFormat.FrameFloats];
        while (!_stop)
        {
            var sp = _pipeline;
            if (sp == null) break;

            int n;
            try { n = sp.Read(work, _filled, AudioFormat.FrameFloats - _filled); }
            catch { if (_stop) break; Thread.Sleep(20); continue; }
            if (n <= 0) { Thread.Sleep(2); continue; }

            // Activity detection over the newly converted samples.
            float peak = 0f;
            for (int i = _filled; i < _filled + n; i++)
            {
                float a = Math.Abs(work[i]);
                if (a > peak) peak = a;
            }
            _filled += n;
            if (peak > 0.008f)
            {
                _lastActiveTicks = DateTime.UtcNow.Ticks;
                if (!_active)
                {
                    _active = true;
                    AudioActivityChanged?.Invoke(true);
                }
            }

            if (_filled == AudioFormat.FrameFloats)
            {
                var copy = new float[AudioFormat.FrameFloats];
                Array.Copy(work, copy, AudioFormat.FrameFloats);
                _filled = 0;
                FrameReady?.Invoke(copy);
            }
        }
    }

    private void CheckSilence()
    {
        if (_active && (DateTime.UtcNow.Ticks - _lastActiveTicks) / TimeSpan.TicksPerMillisecond > 1500)
        {
            _active = false;
            AudioActivityChanged?.Invoke(false);
        }
    }

    public void Stop()
    {
        _stop = true;
        try { _capture?.StopRecording(); } catch { /* already stopped */ }
        var t = _pullThread;
        if (t != null && t.IsAlive) t.Join(500);
        _pullThread = null;
        _pipeline = null;
        _buffered = null;
    }

    public void Dispose()
    {
        Stop();
        _silenceTimer.Dispose();
        _capture?.Dispose();
        _capture = null;
    }
}

/// <summary>Downmixes any channel count to stereo (takes the first two channels).</summary>
file sealed class DownmixStereoSampleProvider : ISampleProvider
{
    private readonly ISampleProvider _src;
    private readonly int _srcCh;
    private float[] _tmp = Array.Empty<float>();

    public DownmixStereoSampleProvider(ISampleProvider src)
    {
        _src = src;
        _srcCh = Math.Max(1, src.WaveFormat.Channels);
        WaveFormat = WaveFormat.CreateIeeeFloatWaveFormat(src.WaveFormat.SampleRate, 2);
    }

    public WaveFormat WaveFormat { get; }

    public int Read(float[] buffer, int offset, int count)
    {
        int frames = count / 2;
        if (_tmp.Length < frames * _srcCh) _tmp = new float[frames * _srcCh];
        int read = _src.Read(_tmp, 0, frames * _srcCh);
        int readFrames = read / _srcCh;
        for (int f = 0; f < readFrames; f++)
        {
            buffer[offset + f * 2] = _tmp[f * _srcCh];
            buffer[offset + f * 2 + 1] = _tmp[f * _srcCh + (_srcCh > 1 ? 1 : 0)];
        }
        return readFrames * 2;
    }
}
