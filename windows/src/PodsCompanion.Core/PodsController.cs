using PodsCompanion.Core.Advertising;
using PodsCompanion.Core.Bluetooth;
using PodsCompanion.Core.Media;
using PodsCompanion.Core.Switching;

namespace PodsCompanion.Core;

/// <summary>Что показывать в окне и в трее.</summary>
public sealed record PodsSnapshot(
    PairedPods? Pods,
    NearbyPods? Nearby,
    IReadOnlyList<PairedPods> AllPaired,
    bool Busy,
    bool BluetoothOff,
    /// <summary>Телефон с приложением, который слышно в сети; null — не на связи.</summary>
    LinkPeer? Phone = null,
    /// <summary>Эти наушники сейчас подключены к телефону (по его же сообщению).</summary>
    bool PodsOnPhone = false,
    /// <summary>Другой ПК с этой программой, к которому сейчас подключены наушники.</summary>
    LinkPeer? OtherPc = null,
    /// <summary>Точный заряд от телефона («96» или «80/85/60»), пока наушники у него.</summary>
    string? PhoneBattery = null,
    /// <summary>Режим шумоподавления: от телефона или последний включённый отсюда; null — не знаем.</summary>
    string? Mode = null,
    /// <summary>Режим сейчас включается через телефон.</summary>
    bool ModeBusy = false,
    bool MicInUse = false);

/// <summary>
/// Всё приложение без интерфейса: реклама рядом, сопряжённые наушники, пауза по датчику уха
/// и переключение «как у iPhone и Mac» — включил звук на ПК, и надетые наушники переходят на ПК.
/// </summary>
public sealed class PodsController : IDisposable
{
    /// <summary>Сколько ждать, пока наушники подключатся к ПК после команды.</summary>
    private static readonly TimeSpan ConnectWait = TimeSpan.FromSeconds(10);

    /// <summary>Наше же «продолжить» плеер сообщает как новое начало звука: его не считаем.</summary>
    private static readonly TimeSpan OwnResumeQuiet = TimeSpan.FromSeconds(5);

    /// <summary>Не получилось забрать: не пробуем снова на каждое нажатие «играть», иначе плеер встаёт на паузу раз за разом.</summary>
    private static readonly TimeSpan FailedQuiet = TimeSpan.FromMinutes(2);

    /// <summary>После ручного «Отключить» не забираем наушники обратно сразу же.</summary>
    private static readonly TimeSpan ManualReleaseQuiet = TimeSpan.FromSeconds(10);

    /// <summary>
    /// Наушники ушли от ПК (их забрал телефон): наша пауза плееров и сами плееры ещё несколько секунд
    /// сообщают о начале звука. Не принимаем это за «включили звук на ПК», иначе забираем наушники обратно.
    /// </summary>
    private static readonly TimeSpan LeftQuiet = TimeSpan.FromSeconds(20);

    private readonly AdvertisementScanner scanner = new();
    private readonly PairedHeadphones paired = new();
    private readonly MediaControl media = new();
    private readonly EarPolicy earPolicy = new();
    private readonly Timer refreshTimer;
    /// <summary>Микрофон на ПК занят (звонок): телефон не забирает наушники сам.</summary>
    private readonly Timer micTimer;
    private volatile bool micInUse;
    private readonly object gate = new();
    private readonly LinkedList<string> log = new();
    private readonly DeviceLink link;
    /// <summary>Последний режим, который наушники подтвердили (по хэшу наушников).</summary>
    private readonly Dictionary<string, string> modes = [];
    private int modeBusy;

    private int busy;
    private int refreshing;
    private volatile bool disposed;
    private bool bluetoothOff;
    private DateTime releasedAt = DateTime.MinValue;
    /// <summary>До этого момента не забираем наушники сами: после своей паузы/продолжения или неудачной попытки.</summary>
    private DateTime autoQuietUntil = DateTime.MinValue;
    private readonly Dictionary<ulong, bool> lastConnected = [];

    public AppSettings Settings { get; } = AppSettings.Load();

    /// <summary>После «Отдать телефону» телефон так и не забрал наушники: стоит сказать пользователю.</summary>
    public event Action? PhoneDidNotTake;

    /// <summary>Состояние поменялось (вызывается из фонового потока).</summary>
    public event Action? Changed;

    public PodsController()
    {
        scanner.PacketReceived += OnPacket;
        scanner.Stopped += error =>
        {
            bluetoothOff = true;
            Log($"скан остановлен: {error}");
            Changed?.Invoke();
        };
        paired.ConnectionChanged += OnConnectionChanged;
        media.PlaybackStarted += OnPlaybackStarted;
        Settings.Save(); // Persist the generated pairing code before showing it.
        link = new DeviceLink(OwnPods, Log, Settings.LinkCode);
        link.ReleaseRequested += hash => _ = OnReleaseRequestedAsync(hash);
        link.GiveRequested += hash => _ = OnGiveRequestedAsync(hash);
        link.PeersChanged += () => Changed?.Invoke();
        // Список сопряжённых перечитываем время от времени: пользователь мог сопрячь новые наушники,
        // а скан перезапускаем, если Bluetooth включили обратно.
        refreshTimer = new Timer(_ => _ = RefreshAsync(), null, Timeout.Infinite, Timeout.Infinite);
        micTimer = new Timer(_ => CheckMicrophone(), null, Timeout.Infinite, Timeout.Infinite);
    }

    private void CheckMicrophone()
    {
        bool now = MicrophoneUse.InUse();
        if (now == micInUse) return;
        micInUse = now;
        Log(now ? "микрофон на ПК занят (звонок): телефон не будет забирать наушники сам" : "микрофон на ПК свободен");
        _ = link.NotifyChangedAsync();
        Changed?.Invoke();
    }

    public async Task StartAsync()
    {
        link.Start();
        var discovery = RefreshAsync();
        try
        {
            await media.StartAsync();
        }
        catch (Exception e)
        {
            Log($"медиа недоступны: {e.Message}");
        }
        await discovery;
        if (disposed) return;
        refreshTimer.Change(TimeSpan.FromSeconds(15), TimeSpan.FromSeconds(15));
        micTimer.Change(TimeSpan.Zero, TimeSpan.FromSeconds(2));
    }

    private async Task RefreshAsync()
    {
        if (disposed || Interlocked.Exchange(ref refreshing, 1) != 0) return;
        try
        {
            await paired.RefreshAsync();
            if (disposed) return;
            var current = paired.Current;
            var addresses = current.Select(p => p.Address).ToHashSet();
            lock (gate)
            {
                foreach (var p in current) lastConnected.TryAdd(p.Address, p.Connected);
                foreach (var old in lastConnected.Keys.Where(a => !addresses.Contains(a)).ToList())
                    lastConnected.Remove(old);
            }
            scanner.Start(active: !current.Any(p => p.Connected));
            bluetoothOff = false;
        }
        catch (Exception e)
        {
            bluetoothOff = true;
            Log($"Bluetooth недоступен: {e.Message}");
        }
        finally { Volatile.Write(ref refreshing, 0); }
        if (!disposed) Changed?.Invoke();
    }

    public PodsSnapshot Snapshot()
    {
        var all = paired.Current;
        var pods = Choose(all);
        var nearby = pods == null ? null : scanner.Tracker.Best(pods.Models, DateTime.UtcNow);
        var hash = pods == null ? null : LinkMessage.HashOf(pods.Address);
        var peers = link.Peers;
        var phones = peers.Where(p => p.Kind == LinkKind.Phone).ToList();
        // Телефон, у которого сейчас эти наушники, иначе последний, от кого было слышно.
        var phone = (hash == null ? null : phones.FirstOrDefault(p => p.Holding(hash) != null)) ?? phones.MaxBy(p => p.LastSeen);
        var onPhone = hash == null ? null : phone?.Holding(hash);
        var otherPc = hash == null ? null : peers.FirstOrDefault(p => p.Kind == LinkKind.Pc && p.Holding(hash) != null);
        string? mode = onPhone?.Mode;
        if (mode == null && hash != null) lock (modes) modes.TryGetValue(hash, out mode);
        return new PodsSnapshot(pods, nearby, all, busy > 0, bluetoothOff, phone, onPhone != null, otherPc, onPhone?.Battery, mode, modeBusy > 0, micInUse);
    }

    /// <summary>
    /// Какие наушники главные: выбранные пользователем, иначе подключённые к ПК, иначе те,
    /// чья модель слышна рядом сильнее всего (их скорее всего сейчас и носят).
    /// </summary>
    private PairedPods? Choose(IReadOnlyList<PairedPods> all)
    {
        if (Settings.SelectedAddress is { } selected && all.FirstOrDefault(p => p.Address == selected) is { } chosen) return chosen;
        var connected = all.FirstOrDefault(p => p.Connected);
        if (connected != null) return connected;
        var max = all.Where(p => p.Name.Contains("AirPods Max", StringComparison.OrdinalIgnoreCase)).Take(2).ToList();
        if (max.Count == 1) return max[0];
        var now = DateTime.UtcNow;
        return all
            .Select(p => (Pods: p, Nearby: scanner.Tracker.Best(p.Models, now)))
            .OrderByDescending(x => x.Nearby?.Message.Worn == true)
            .ThenByDescending(x => x.Nearby?.Rssi ?? int.MinValue)
            .Select(x => x.Pods)
            .FirstOrDefault();
    }

    // ---------- Подключение ----------

    /// <summary>
    /// Подключить наушники к ПК. Плееры не трогаем: раньше ставили их на паузу на время подключения,
    /// и при неудачной попытке это превращалось в паузу на каждое нажатие «играть».
    /// </summary>
    public async Task<bool> TakeOverAsync(string reason)
    {
        var pods = Snapshot().Pods;
        if (pods == null || micInUse) return false;
        if (pods.Connected) return true;
        if (Interlocked.Increment(ref busy) > 1)
        {
            Interlocked.Decrement(ref busy);
            return false;
        }
        Changed?.Invoke();
        try
        {
            Log($"забрать на ПК ({reason}): {pods.Name}");
            // Телефон (или другой ПК) отпускает наушники и заранее ставит музыку на паузу.
            link.RequestRelease(pods.Address);
            int sent = await Task.Run(() => BluetoothAudioControl.Connect(pods.AddressHex, pods.Name, Log));
            Log($"команда подключения отправлена {sent} звуковым устройствам");
            bool ok = sent > 0 && await WaitConnectedAsync(pods.Address, TimeSpan.FromSeconds(4));
            if (!ok && !paired.Current.Any(p => p.Address == pods.Address && p.Connected))
            {
                // Иногда Windows пропускает первую команду (например, наушники ещё отключались от телефона).
                Log("не подключились — пробую ещё раз");
                sent = await Task.Run(() => BluetoothAudioControl.Connect(pods.AddressHex, pods.Name, Log));
                ok = await WaitConnectedAsync(pods.Address, sent > 0 ? ConnectWait : TimeSpan.FromSeconds(1));
            }
            ok |= paired.Current.Any(p => p.Address == pods.Address && p.Connected);
            Log(ok ? "наушники подключились к ПК" : "наушники не подключились");
            if (ok) ResetPlayback();
            autoQuietUntil = DateTime.UtcNow + (ok ? OwnResumeQuiet : FailedQuiet);
            return ok;
        }
        catch (Exception e)
        {
            Log($"ошибка подключения: {e.Message}");
            autoQuietUntil = DateTime.UtcNow + FailedQuiet;
            return false;
        }
        finally
        {
            Interlocked.Decrement(ref busy);
            Changed?.Invoke();
        }
    }

    /// <summary>
    /// Отдать наушники телефону: отключить от ПК и сказать телефону по Bluetooth, чтобы забрал их.
    /// Подключить их к телефону может только сам телефон.
    /// </summary>
    public async Task ReleaseAsync()
    {
        var pods = Snapshot().Pods;
        if (pods == null || !pods.Connected || micInUse || Interlocked.CompareExchange(ref busy, 1, 0) != 0) return;
        Changed?.Invoke();
        try { await ReleaseSelectedAsync(pods); }
        catch (Exception ex) { Log($"ошибка передачи: {ex.Message}"); }
        finally { Interlocked.Decrement(ref busy); Changed?.Invoke(); }
    }

    private async Task ReleaseSelectedAsync(PairedPods pods)
    {
        ResetPlayback();
        releasedAt = DateTime.UtcNow;
        Log($"отпустить: {pods.Name}");
        try
        {
            int sent = await Task.Run(() => BluetoothAudioControl.Disconnect(pods.AddressHex, pods.Name, Log));
            Log($"команда отключения отправлена {sent} звуковым устройствам");
        }
        catch (Exception e)
        {
            Log($"ошибка отключения: {e.Message}");
        }
        var signal = PhoneSignal.SendTakeAsync(pods.Address, Log, Settings.LinkCode, link.Peers.Where(p => p.Kind == LinkKind.Phone).Select(p => p.Address));
        // Телефон обычно забирает наушники за 4–5 с. Если за 15 с не забрал (телефон не в той сети,
        // приложение не в фоне, Android усыпил его) — говорим об этом, а не оставляем наушники ничьими.
        var until = DateTime.UtcNow + TimeSpan.FromSeconds(15);
        while (DateTime.UtcNow < until && !link.PhoneHolds(pods.Address)) await Task.Delay(250);
        if (link.PhoneHolds(pods.Address)) Log("телефон забрал наушники");
        else
        {
            Log("телефон не забрал наушники");
            PhoneDidNotTake?.Invoke();
        }
        _ = signal.ContinueWith(t => Log($"сигнал: {t.Exception?.GetBaseException().Message}"), TaskContinuationOptions.OnlyOnFaulted);
    }

    /// <summary>Включить режим шумоподавления через телефон (<see cref="LinkPods.Modes"/>).</summary>
    public async Task SetModeAsync(string mode)
    {
        var pods = Snapshot().Pods;
        if (pods == null) return;
        if (Interlocked.Increment(ref modeBusy) > 1)
        {
            Interlocked.Decrement(ref modeBusy);
            return;
        }
        Changed?.Invoke();
        try
        {
            var done = await link.SetModeAsync(pods.Address, mode);
            if (done != null) lock (modes) modes[LinkMessage.HashOf(pods.Address)] = done;
        }
        finally
        {
            Interlocked.Decrement(ref modeBusy);
            Changed?.Invoke();
        }
    }

    /// <summary>Телефон забирает наушники и просит ПК отпустить их: отключаем сразу, без сигнала «забери».</summary>
    private async Task OnReleaseRequestedAsync(string hash)
    {
        if (micInUse || busy > 0) return;
        var pods = paired.Current.FirstOrDefault(p => p.Connected && LinkMessage.HashOf(p.Address) == hash);
        if (pods == null) return;
        releasedAt = DateTime.UtcNow;
        Log($"телефон забирает наушники: {pods.Name}");
        try
        {
            int sent = await Task.Run(() => BluetoothAudioControl.Disconnect(pods.AddressHex, pods.Name, Log));
            Log($"команда отключения отправлена {sent} звуковым устройствам");
        }
        catch (Exception e)
        {
            Log($"ошибка отключения: {e.Message}");
        }
    }

    /// <summary>Телефон отдаёт наушники (кнопка в виджете): забираем, как по кнопке «Подключить к ПК».</summary>
    private async Task OnGiveRequestedAsync(string hash)
    {
        // Забираем те наушники, что выбраны в окне: обычно это и есть единственная пара.
        var pods = Snapshot().Pods;
        if (pods == null || pods.Connected || LinkMessage.HashOf(pods.Address) != hash) return;
        await TakeOverAsync("телефон отдал");
    }

    private IReadOnlyList<LinkPods> OwnPods() =>
        paired.Current.Select(p => new LinkPods(LinkMessage.HashOf(p.Address), p.Connected, InCall: p.Connected && micInUse)).ToList();

    private async Task<bool> WaitConnectedAsync(ulong address, TimeSpan timeout)
    {
        var ready = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        void ChangedState(PairedPods p)
        {
            if (p.Address == address && p.Connected) ready.TrySetResult(true);
        }
        paired.ConnectionChanged += ChangedState;
        try
        {
            if (paired.Current.Any(p => p.Address == address && p.Connected)) return true;
            await Task.WhenAny(ready.Task, Task.Delay(timeout));
            return paired.Current.Any(p => p.Address == address && p.Connected);
        }
        finally { paired.ConnectionChanged -= ChangedState; }
    }

    // ---------- События ----------

    private void OnPlaybackStarted(string app)
    {
        if (disposed || !Settings.AutoTakeOver || busy > 0 || micInUse) return;
        if (DateTime.UtcNow < autoQuietUntil || DateTime.UtcNow - releasedAt < ManualReleaseQuiet) return;
        var snapshot = Snapshot();
        if (snapshot.Pods is not { Connected: false }) return;
        // Забираем только надетые наушники: лежащие в кейсе или на столе пусть остаются, где были.
        if (snapshot.Nearby?.Message.Worn != true || DateTime.UtcNow - snapshot.Nearby.SeenAt > TimeSpan.FromSeconds(10)) return;
        Log($"звук на ПК ({app}), наушники надеты");
        _ = TakeOverAsync("звук на ПК");
    }

    private void OnConnectionChanged(PairedPods pods)
    {
        if (disposed) return;
        bool was;
        lock (gate)
        {
            was = lastConnected.TryGetValue(pods.Address, out var c) && c;
            lastConnected[pods.Address] = pods.Connected;
        }
        if (was == pods.Connected) return;
        try
        {
            scanner.Start(active: !paired.Current.Any(p => p.Connected));
        }
        catch (Exception e)
        {
            Log($"скан: {e.Message}");
        }
        Log(pods.Connected ? $"{pods.Name} подключены к ПК" : $"{pods.Name} отключены от ПК");
        _ = link.NotifyChangedAsync();
        if (!pods.Connected)
        {
            ResetPlayback();
            var quiet = DateTime.UtcNow + LeftQuiet;
            if (quiet > autoQuietUntil) autoQuietUntil = quiet;
            // Наушники ушли (к телефону или выключились): не даём музыке заиграть из колонок.
            if (Settings.PauseOnDisconnect && media.AnyPlaying && (Settings.SelectedAddress == null || Settings.SelectedAddress == pods.Address))
            {
                _ = Task.Run(async () =>
                {
                    await media.PauseAllAsync(remember: false);
                    Log("пауза: наушники ушли от ПК");
                });
            }
        }
        Changed?.Invoke();
    }

    private ulong? tracked;
    private long pausedAt;
    private int playbackEpoch;
    private DateTime lastPacket;
    private bool worn;

    public Task<bool> ControlMediaAsync(string action) => media.SendAsync(action);

    public void ResetPlayback()
    {
        lock (earPolicy)
        {
            playbackEpoch++;
            tracked = null;
            worn = false;
            lastPacket = default;
            earPolicy.Reset();
            media.ForgetPaused();
        }
    }

    internal static bool WithinWindow(long paused, long now) => now - paused is >= 0 and < 180000;

    private void OnPacket()
    {
        if (disposed) return;
        // Для автопаузы не нужны списки телефонов и других ПК из Snapshot.
        if (Settings.AutoPause && Choose(paired.Current) is { Connected: true } pods &&
            scanner.Tracker.Best(pods.Models, DateTime.UtcNow) is { } nearby)
        {
            lock (earPolicy)
            {
                if (disposed) return;
                if (tracked != pods.Address || nearby.SeenAt - lastPacket > NearbyTracker.StaleAfter)
                {
                    ResetPlayback();
                    tracked = pods.Address;
                }
                if (nearby.SeenAt > lastPacket)
                {
                    lastPacket = nearby.SeenAt;
                    var action = earPolicy.OnMessage(nearby.Message);
                    worn = nearby.Message.Worn;
                    if (action == EarAction.Pause)
                    {
                        playbackEpoch++;
                        pausedAt = Environment.TickCount64;
                        media.ForgetPaused();
                        if (!micInUse && media.AnyPlaying && BluetoothAudioControl.IsMediaOutput(pods))
                        {
                            _ = media.PauseAllAsync();
                            Log("пауза: наушники сняты");
                        }
                    }
                    else if (action == EarAction.Resume)
                    {
                        if (WithinWindow(pausedAt, Environment.TickCount64)) _ = ResumeAsync(pods, playbackEpoch);
                        else media.ForgetPaused();
                    }
                }
            }
        }
        Changed?.Invoke();
    }

    private async Task ResumeAsync(PairedPods pods, int epoch)
    {
        await Task.Delay(500);
        bool Ready()
        {
            lock (earPolicy)
                return !disposed && epoch == playbackEpoch && tracked == pods.Address && worn && Settings.AutoPause &&
                    WithinWindow(pausedAt, Environment.TickCount64) && !micInUse && busy == 0 &&
                    Snapshot() is { Pods: { Connected: true } current, Nearby.Message.Worn: true } &&
                    current.Address == pods.Address && BluetoothAudioControl.IsMediaOutput(pods);
        }
        if (!Ready()) return;
        autoQuietUntil = DateTime.UtcNow + OwnResumeQuiet;
        await media.ResumeOursAsync(Ready);
    }

    // ---------- Журнал ----------

    public void Log(string message)
    {
        lock (log)
        {
            log.AddLast($"{DateTime.Now:HH:mm:ss.fff}  {message}");
            while (log.Count > 400) log.RemoveFirst();
        }
    }

    public string LogText()
    {
        lock (log) return string.Join(Environment.NewLine, log);
    }

    public void Dispose()
    {
        disposed = true;
        scanner.PacketReceived -= OnPacket;
        paired.ConnectionChanged -= OnConnectionChanged;
        media.PlaybackStarted -= OnPlaybackStarted;
        ResetPlayback();
        media.Dispose();
        refreshTimer.Dispose();
        micTimer.Dispose();
        link.Dispose();
        scanner.Dispose();
        paired.Dispose();
    }
}
