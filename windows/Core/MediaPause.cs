using Windows.Media.Control;

namespace AudioBridge.Core;

/// <summary>
/// Pauses / resumes the media sessions on this PC via SMTC.
/// Serialized so pause/resume transitions never interleave (audit H5);
/// remembers exactly which sessions it paused and only resumes those.
/// Never sends a blind play/pause key toggle — a toggle can just as easily
/// resume an already-paused player (audit AB-008/H4).
/// </summary>
public sealed class MediaPause
{
    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly List<GlobalSystemMediaTransportControlsSession> _pausedSessions = new();
    private bool _didPause;

    public async Task PauseAsync()
    {
        await _gate.WaitAsync();
        try
        {
            var manager = await GlobalSystemMediaTransportControlsSessionManager.RequestAsync();
            foreach (var s in manager.GetSessions())
            {
                try
                {
                    // Only pause sessions that report Playing, and only record
                    // the ones that confirmed the pause — that pair is exactly
                    // what ResumeAsync will touch later.
                    if (s.GetPlaybackInfo().PlaybackStatus ==
                        GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing
                        && await s.TryPauseAsync())
                    {
                        _pausedSessions.Add(s);
                        _didPause = true;
                    }
                }
                catch { /* session vanished mid-loop — skip it */ }
            }
            // Nothing confirmed as paused ⇒ resume stays a no-op (safety).
        }
        catch
        {
            // SMTC unavailable — media keeps playing; do NOT blind-toggle keys.
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task ResumeAsync()
    {
        await _gate.WaitAsync();
        try
        {
            if (!_didPause) return;
            _didPause = false;
            foreach (var s in _pausedSessions)
            {
                try
                {
                    // Resume only what we paused and that is still paused —
                    // if the user already resumed it manually, leave it alone.
                    if (s.GetPlaybackInfo().PlaybackStatus ==
                        GlobalSystemMediaTransportControlsSessionPlaybackStatus.Paused)
                        await s.TryPlayAsync();
                }
                catch { /* session vanished */ }
            }
            _pausedSessions.Clear();
        }
        finally
        {
            _gate.Release();
        }
    }
}
