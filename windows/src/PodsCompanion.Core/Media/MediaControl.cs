using Windows.Media.Control;

namespace PodsCompanion.Core.Media;

/// <summary>
/// Музыка и видео на ПК через системные медиаэлементы Windows (то же, что показывает
/// всплывающее окно громкости): Spotify, браузеры, плееры. Отсюда узнаём, что звук начался,
/// и ставим на паузу, когда наушники сняли.
/// </summary>
public sealed class MediaControl
{
    private GlobalSystemMediaTransportControlsSessionManager? manager;
    private readonly Dictionary<string, GlobalSystemMediaTransportControlsSession> watched = [];
    private readonly Dictionary<string, bool> playing = [];
    private readonly List<GlobalSystemMediaTransportControlsSession> pausedByUs = [];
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
        manager = await GlobalSystemMediaTransportControlsSessionManager.RequestAsync();
        manager.SessionsChanged += (_, _) => WatchSessions();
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
        lock (gate) { current = ++generation; pausedByUs.Clear(); }
        var sessions = Sessions().Where(IsPlaying).ToList();
        foreach (var s in sessions)
        {
            try
            {
                if (await s.TryPauseAsync() && remember)
                    lock (gate) { if (current == generation) pausedByUs.Add(s); }
            }
            catch (Exception) { /* closed session */ }
        }
        return sessions.Count > 0;
    }

    /// <summary>Продолжить то, что поставили на паузу мы (а не пользователь).</summary>
    public async Task ResumeOursAsync(Func<bool> allowed)
    {
        List<GlobalSystemMediaTransportControlsSession> toResume;
        lock (gate)
        {
            generation++;
            toResume = [.. pausedByUs];
            pausedByUs.Clear();
        }
        foreach (var s in toResume)
        {
            try
            {
                if (!allowed() || AnyPlaying) return;
                if (s.GetPlaybackInfo().PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Paused)
                {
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

    private IReadOnlyList<GlobalSystemMediaTransportControlsSession> Sessions() =>
        manager?.GetSessions() ?? (IReadOnlyList<GlobalSystemMediaTransportControlsSession>)[];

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

    private void WatchSessions()
    {
        var sessions = Sessions();
        lock (gate)
        {
            foreach (var id in watched.Keys.Where(id => !sessions.Any(s => s.SourceAppUserModelId == id)).ToList())
            {
                var old = watched[id];
                old.PlaybackInfoChanged -= OnPlaybackInfoChanged;
                pausedByUs.Remove(old);
                watched.Remove(id);
                playing.Remove(id);
            }
        }
        foreach (var s in sessions)
        {
            lock (gate)
            {
                // Один и тот же плеер может прийти новым объектом: подписываемся на каждый новый.
                if (watched.TryGetValue(s.SourceAppUserModelId, out var known) && ReferenceEquals(known, s)) continue;
                if (known != null) known.PlaybackInfoChanged -= OnPlaybackInfoChanged;
                watched[s.SourceAppUserModelId] = s;
                playing[s.SourceAppUserModelId] = IsPlaying(s);
            }
            s.PlaybackInfoChanged += OnPlaybackInfoChanged;
        }
    }

    private void OnPlaybackInfoChanged(GlobalSystemMediaTransportControlsSession s, PlaybackInfoChangedEventArgs args)
    {
        bool now = IsPlaying(s);
        bool was;
        lock (gate)
        {
            if (!watched.TryGetValue(s.SourceAppUserModelId, out var current) || !ReferenceEquals(current, s)) return;
            was = playing.TryGetValue(s.SourceAppUserModelId, out var p) && p;
            playing[s.SourceAppUserModelId] = now;
            // Пользователь сам включил то, что мы ставили на паузу: больше не наше.
            if (now) { generation++; pausedByUs.Clear(); }
        }
        if (now && !was) PlaybackStarted?.Invoke(s.SourceAppUserModelId);
    }
}
