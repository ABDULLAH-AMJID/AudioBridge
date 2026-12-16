using System.Runtime.InteropServices;
using Windows.Media.Control;

namespace AudioBridge.Core;

/// <summary>
/// Pauses / resumes the currently playing media session on this PC
/// (System Media Transport Controls), with a media-key fallback.
/// Remembers whether it actually paused something, so a resume only
/// fires when a pause really happened.
/// </summary>
public sealed class MediaPause
{
    private GlobalSystemMediaTransportControlsSession? _pausedSession;
    private bool _didPause;

    public async Task PauseAsync()
    {
        try
        {
            var manager = await GlobalSystemMediaTransportControlsSessionManager.RequestAsync();
            foreach (var s in manager.GetSessions())
            {
                if (s.GetPlaybackInfo().PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing)
                {
                    bool ok = await s.TryPauseAsync();
                    if (ok)
                    {
                        _pausedSession = s;
                        _didPause = true;
                        return;
                    }
                }
            }
            // Nothing was playing — nothing to pause.
        }
        catch
        {
            SendMediaKey();
            _didPause = true;
        }
    }

    public async Task ResumeAsync()
    {
        if (!_didPause) return;
        _didPause = false;
        try
        {
            if (_pausedSession != null)
            {
                await _pausedSession.TryPlayAsync();
                _pausedSession = null;
                return;
            }
        }
        catch { /* fall through to media key */ }
        _pausedSession = null;
        SendMediaKey();
    }

    [DllImport("user32.dll", SetLastError = true)]
    private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);

    private static void SendMediaKey()
    {
        const byte VK_MEDIA_PLAY_PAUSE = 0xB3;
        keybd_event(VK_MEDIA_PLAY_PAUSE, 0, 0, UIntPtr.Zero);
        keybd_event(VK_MEDIA_PLAY_PAUSE, 0, 2, UIntPtr.Zero);
    }
}
