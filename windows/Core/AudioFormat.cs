namespace AudioBridge.Core;

/// <summary>
/// Wire audio format shared by both devices:
/// PCM16 little-endian, 48 kHz, stereo, 5 ms frames (960-byte payload —
/// fits a single Ethernet/Wi-Fi MTU datagram, no IP fragmentation).
///
/// PCM (instead of Opus) is a deliberate LAN choice: at 1.536 Mbps
/// (48 kHz × 2 ch × 16 bit) it is trivial for any LAN, adds zero codec
/// delay, and needs no native codec libraries on Android.
/// </summary>
public static class AudioFormat
{
    public const int SampleRate = 48000;
    public const int Channels = 2;
    public const int FrameMs = 5;
    public const int FrameSamples = SampleRate / 1000 * FrameMs; // 240 per channel
    public const int FrameFloats = FrameSamples * Channels;      // 480 interleaved floats
    public const int FrameBytes = FrameFloats * 2;               // 960 PCM16 bytes

    /// <summary>Convert interleaved floats (clamped ±1) to little-endian PCM16.</summary>
    public static void FloatsToPcm16(float[] src, int srcOffset, int count, byte[] dst, int dstOffset)
    {
        for (int i = 0; i < count; i++)
        {
            float s = src[srcOffset + i];
            if (s > 1f) s = 1f; else if (s < -1f) s = -1f;
            short v = (short)Math.Round(s * 32767f);
            dst[dstOffset + i * 2] = (byte)v;
            dst[dstOffset + i * 2 + 1] = (byte)(v >> 8);
        }
    }

    /// <summary>Convert little-endian PCM16 to interleaved floats.</summary>
    public static float[] Pcm16ToFloats(byte[] src, int srcOffset, int count)
    {
        var dst = new float[count / 2];
        for (int i = 0; i < dst.Length; i++)
        {
            short v = (short)(src[srcOffset + i * 2] | (src[srcOffset + i * 2 + 1] << 8));
            dst[i] = v / 32768f;
        }
        return dst;
    }
}
