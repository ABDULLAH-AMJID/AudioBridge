using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace AudioBridge.Core;

/// <summary>
/// Ordered playout buffer. Decoded frames are pushed with their sequence number;
/// the playback provider pops them in order, inserting silence on gaps (packet loss).
/// </summary>
public sealed class JitterBuffer
{
    private readonly Dictionary<uint, float[]> _frames = new();
    private uint _nextSeq;
    private bool _started;
    private bool _playoutArmed;

    public long Received { get; private set; }
    public long Lost { get; private set; }
    public long Played { get; private set; }

    /// <summary>Frames that must accumulate before playout starts (initial pre-buffer).</summary>
    public int MinDepth { get; set; }

    public void Push(uint seq, float[] samples)
    {
        lock (_frames)
        {
            if (!_started) { _nextSeq = seq; _started = true; }
            if (seq < _nextSeq)
            {
                // Far behind ⇒ the sender restarted its sequence; resync.
                if (_nextSeq - seq > 1000u) { _frames.Clear(); _nextSeq = seq; }
                else return;                                  // late / duplicate
            }
            if (_frames.Count > 250) { _frames.Clear(); _nextSeq = seq; } // overflow resync
            _frames[seq] = samples;
            Received++;
        }
    }

    /// <summary>Returns the next in-order frame, or a silent frame if none is ready.</summary>
    public float[] Pop()
    {
        lock (_frames)
        {
            if (!_playoutArmed)
            {
                // Initial pre-buffer: stay silent until the target depth is reached.
                if (_frames.Count < MinDepth) return new float[AudioFormat.FrameFloats];
                _playoutArmed = true;
            }
            if (_frames.TryGetValue(_nextSeq, out var f))
            {
                _frames.Remove(_nextSeq);
                _nextSeq++;
                Played++;
                return f;
            }
            if (_started && _frames.Count > 0)
            {
                // A later frame exists but the expected one is missing -> count a loss.
                Lost++;
                _nextSeq++;
            }
            return new float[AudioFormat.FrameFloats];
        }
    }

    public int Depth { get { lock (_frames) return _frames.Count; } }

    public void Reset()
    {
        lock (_frames) { _frames.Clear(); _started = false; _playoutArmed = false; Received = Lost = Played = 0; }
    }
}

/// <summary>ISampleProvider that pulls ordered frames from a <see cref="JitterBuffer"/>.</summary>
public sealed class JitterSampleProvider : ISampleProvider
{
    private readonly JitterBuffer _jitter;
    private float[]? _current;
    private int _pos;

    public JitterSampleProvider(JitterBuffer jitter) => _jitter = jitter;

    public WaveFormat WaveFormat { get; } = NAudio.Wave.WaveFormat.CreateIeeeFloatWaveFormat(AudioFormat.SampleRate, AudioFormat.Channels);

    public int Read(float[] buffer, int offset, int count)
    {
        int read = 0;
        while (read < count)
        {
            if (_current == null)
            {
                _current = _jitter.Pop();
                _pos = 0;
            }
            int avail = _current.Length - _pos;
            int n = Math.Min(avail, count - read);
            Array.Copy(_current, _pos, buffer, offset + read, n);
            _pos += n;
            read += n;
            if (_pos >= _current.Length) _current = null;
        }
        return count;
    }
}

/// <summary>
/// Low-latency WASAPI playback of the received stream through the selected output device.
/// </summary>
public sealed class AudioPlayer : IDisposable
{
    private WasapiOut? _out;
    private readonly JitterSampleProvider _provider;

    public JitterBuffer Jitter { get; } = new();

    public AudioPlayer() => _provider = new JitterSampleProvider(Jitter);

    public void Start(MMDevice? device, int latencyMs)
    {
        Jitter.Reset();
        // The latency preset maps to the network pre-buffer depth;
        // the WASAPI device buffer stays small and fixed (event-driven).
        Jitter.MinDepth = Math.Max(1, latencyMs / AudioFormat.FrameMs);
        _out = device == null
            ? new WasapiOut(AudioClientShareMode.Shared, true, 20)
            : new WasapiOut(device, AudioClientShareMode.Shared, true, 20);
        _out.Init(_provider.ToWaveProvider());
        _out.Play();
    }

    public void Stop()
    {
        try { _out?.Stop(); } catch { /* already stopped */ }
    }

    public void Dispose()
    {
        Stop();
        _out?.Dispose();
    }
}
