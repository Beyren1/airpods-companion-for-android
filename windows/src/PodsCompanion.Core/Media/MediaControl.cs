using Windows.Media.Control;
using Session = Windows.Media.Control.GlobalSystemMediaTransportControlsSession;

namespace PodsCompanion.Core.Media;

/// <summary>
/// Музыка и видео на ПК через системные медиаэлементы Windows (то же, что показывает
/// всплывающее окно громкости): Spotify, браузеры, плееры. Отсюда узнаём, что звук начался,
/// и ставим на паузу, когда наушники сняли.
/// </summary>
public sealed class MediaControl : IDisposable
{
    private GlobalSystemMediaTransportControlsSessionManager? manager;
    // У одного браузера может быть несколько независимых сессий с одним AppUserModelId.
    private readonly Dictionary<Session, bool> playing = [];
    private readonly List<Session> pausedByUs = [];
    private bool disposed;
    private readonly object gate = new();

    /// <summary>Какое-то приложение начало играть (вызывается из фонового потока).</summary>
    public event Action<string>? PlaybackStarted;

    public async Task<bool> SendAsync(string action)
    {
        try
        {
            var session = manager?.GetCurrentSession();
            if (session == null) return false;
            ForgetPaused();
            return action switch
            {
                "prev" => await session.TrySkipPreviousAsync(),
                "next" => await session.TrySkipNextAsync(),
                "toggle" => await session.TryTogglePlayPauseAsync(),
                _ => false,
            };
        }
        catch (Exception) { return false; }
    }

    public async Task StartAsync()
    {
        var active = await GlobalSystemMediaTransportControlsSessionManager.RequestAsync();
        lock (gate)
        {
            if (disposed || manager != null) return;
            manager = active;
            manager.SessionsChanged += OnSessionsChanged;
        }
        WatchSessions();
    }

    /// <summary>Сейчас что-то играет.</summary>
    public bool AnyPlaying
    {
        get
        {
            lock (gate) return playing.Values.Any(p => p);
        }
    }

    /// <summary>Поставить на паузу всё, что играет, и запомнить, что именно.</summary>
    private int generation;
    public async Task<bool> PauseAllAsync(bool remember = true)
    {
        int current;
        List<Session> sessions;
        lock (gate)
        {
            if (disposed) return false;
            current = ++generation;
            pausedByUs.Clear();
            sessions = playing.Keys.Where(IsPlaying).ToList();
        }
        bool paused = false;
        foreach (var s in sessions)
        {
            try
            {
                lock (gate) { if (current != generation) break; }
                if (!await s.TryPauseAsync()) continue;
                paused = true;
                if (remember)
                    lock (gate) { if (current == generation && playing.ContainsKey(s)) pausedByUs.Add(s); }
            }
            catch (Exception) { /* closed session */ }
        }
        return paused;
    }

    /// <summary>Продолжить то, что поставили на паузу мы (а не пользователь).</summary>
    public async Task ResumeOursAsync(Func<bool> allowed)
    {
        List<Session> toResume;
        int current;
        lock (gate)
        {
            if (disposed) return;
            current = ++generation;
            toResume = [.. pausedByUs];
            pausedByUs.Clear();
        }
        foreach (var s in toResume)
        {
            try
            {
                if (AnyPlaying) return;
                if (s.GetPlaybackInfo().PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Paused)
                {
                    lock (gate) { if (current != generation || !playing.ContainsKey(s)) return; }
                    if (!allowed() || AnyPlaying) return;
                    await s.TryPlayAsync();
                    return;
                }
            }
            catch (Exception)
            {
                // Приложение уже закрыли.
            }
        }
    }

    public void ForgetPaused()
    {
        lock (gate) { generation++; pausedByUs.Clear(); }
    }

    private static bool IsPlaying(GlobalSystemMediaTransportControlsSession s)
    {
        try
        {
            return s.GetPlaybackInfo().PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing;
        }
        catch (Exception)
        {
            return false;
        }
    }

    private void OnSessionsChanged(GlobalSystemMediaTransportControlsSessionManager sender, SessionsChangedEventArgs args) =>
        WatchSessions();

    private void WatchSessions()
    {
        lock (gate)
        {
            if (disposed || manager == null) return;
            HashSet<Session> sessions;
            try { sessions = manager.GetSessions().ToHashSet(); }
            catch (Exception) { return; }
            foreach (var old in playing.Keys.Where(s => !sessions.Contains(s)).ToList())
            {
                Unwatch(old);
                pausedByUs.Remove(old);
                playing.Remove(old);
            }
            foreach (var s in sessions)
            {
                if (playing.ContainsKey(s)) continue;
                try { s.PlaybackInfoChanged += OnPlaybackInfoChanged; }
                catch (Exception) { continue; }
                playing[s] = IsPlaying(s);
                if (playing[s]) ForgetPaused();
            }
        }
    }

    private void OnPlaybackInfoChanged(Session s, PlaybackInfoChangedEventArgs args)
    {
        lock (gate)
        {
            if (!playing.TryGetValue(s, out var was)) return;
            var now = IsPlaying(s);
            playing[s] = now;
            if (!now || was) return;
            ForgetPaused();
        }
        PlaybackStarted?.Invoke(s.SourceAppUserModelId);
    }

    private void Unwatch(Session s)
    {
        try { s.PlaybackInfoChanged -= OnPlaybackInfoChanged; }
        catch (Exception) { /* Сессия уже закрыта. */ }
    }

    public void Dispose()
    {
        lock (gate)
        {
            if (disposed) return;
            disposed = true;
            ForgetPaused();
            if (manager != null) manager.SessionsChanged -= OnSessionsChanged;
            manager = null;
            foreach (var s in playing.Keys) Unwatch(s);
            playing.Clear();
        }
    }
}
