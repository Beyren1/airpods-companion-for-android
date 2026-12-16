using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace PodsCompanion.Core.Switching;

/// <summary>Телефон или другой ПК, который слышно в сети: <see cref="Pods"/> — какие наушники у него и в каком состоянии.</summary>
public sealed record LinkPeer(string Id, LinkKind Kind, string Name, IPAddress Address, IReadOnlyList<LinkPods> Pods, DateTime LastSeen)
{
    public LinkPods? Holding(string hash) => Pods.FirstOrDefault(p => p.Hash == hash && p.Here);
}

/// <summary>
/// Постоянная связь с приложением на телефоне и с этой же программой на других ПК (UDP, порт 47820).
/// Раз в <see cref="HelloPeriod"/> и при каждом изменении сообщаем, какие наушники подключены к этому ПК:
/// широковещательно и напрямую каждому известному устройству (с выключенным экраном телефон может
/// не слышать широковещание). Кто забирает наушники, сначала просит держателя отпустить их.
/// </summary>
public sealed class DeviceLink : IDisposable
{
    public static readonly TimeSpan HelloPeriod = TimeSpan.FromSeconds(15);

    /// <summary>Сколько устройство считается на связи без новых сообщений.</summary>
    public static readonly TimeSpan PeerTimeout = TimeSpan.FromSeconds(90);

    /// <summary>Телефону нужно открыть канал к наушникам и дождаться подтверждения режима.</summary>
    public static readonly TimeSpan ModeWait = TimeSpan.FromSeconds(6);

    private readonly string id = Random.Shared.Next().ToString("x8");
    private readonly Dictionary<string, LinkPeer> peers = [];
    private readonly ConcurrentDictionary<string, TaskCompletionSource<string?>> modeWaits = new();
    private readonly Func<IReadOnlyList<LinkPods>> ownPods;
    private readonly Action<string> log;
    private UdpClient? udp;
    private CancellationTokenSource? cts;
    private Timer? timer;

    /// <summary>Телефон или другой ПК просит отпустить наушники с этим хэшем.</summary>
    public event Action<string>? ReleaseRequested;
    /// <summary>Телефон отдаёт наушники ПК (кнопка в виджете): хэш наушников.</summary>
    public event Action<string>? GiveRequested;

    /// <summary>Список устройств или их состояние поменялись.</summary>
    public event Action? PeersChanged;

    private readonly LinkCipher cipher;
    public DeviceLink(Func<IReadOnlyList<LinkPods>> ownPods, Action<string> log, string code)
    {
        cipher = new LinkCipher(code);
        this.ownPods = ownPods;
        this.log = log;
    }

    public IReadOnlyList<LinkPeer> Peers
    {
        get
        {
            lock (peers) return peers.Values.Where(p => DateTime.UtcNow - p.LastSeen < PeerTimeout).ToList();
        }
    }

    public void Start()
    {
        try
        {
            udp = new UdpClient(AddressFamily.InterNetwork) { EnableBroadcast = true };
            udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            udp.Client.Bind(new IPEndPoint(IPAddress.Any, LinkMessage.Port));
        }
        catch (Exception e)
        {
            log($"связь с телефоном недоступна: {e.Message}");
            udp?.Dispose();
            udp = null;
            return;
        }
        cts = new CancellationTokenSource();
        _ = Task.Run(() => ReceiveLoopAsync(cts.Token));
        timer = new Timer(_ => _ = SayHelloAsync(LinkType.Hi), null, TimeSpan.Zero, HelloPeriod);
    }

    /// <summary>Наше состояние поменялось: сразу сообщаем остальным.</summary>
    public Task NotifyChangedAsync() => SayHelloAsync(LinkType.Hello);

    /// <summary>Запрашиваем отключение и ждём обновлённый список именно от прежних владельцев.</summary>
    internal async Task RequestReleaseAsync(ulong podsAddress)
    {
        var hash = LinkMessage.HashOf(podsAddress);
        var holders = Peers.Where(p => p.Holding(hash) != null).ToList();
        if (holders.Count == 0) return;
        var message = Message(LinkType.Release, [new LinkPods(hash, false)]);
        foreach (var holder in holders)
        {
            log($"прошу {holder.Name} отпустить наушники");
            _ = SendRepeatedAsync(message, new IPEndPoint(holder.Address, LinkMessage.Port));
        }

        // Android шлёт HELLO при смене A2DP. Если пакет потерялся, HI запросит новый снимок.
        var start = Environment.TickCount64;
        bool probed = false;
        while (Environment.TickCount64 - start < 5500 && cts?.IsCancellationRequested == false)
        {
            if (ReleaseConfirmed(hash, holders, Peers))
            {
                log($"отключение аудио подтверждено через {Environment.TickCount64 - start} мс, жду завершения Bluetooth");
                await Task.Delay(1000);
                return;
            }
            if (!probed && Environment.TickCount64 - start >= 2500)
            {
                probed = true;
                var query = Message(LinkType.Hi, ownPods());
                foreach (var holder in holders)
                    _ = SendAsync(query, new IPEndPoint(holder.Address, LinkMessage.Port));
            }
            await Task.Delay(100);
        }
        log("нет подтверждения отключения за 5,5 с, пробую подключиться напрямую");
    }

    internal static bool ReleaseConfirmed(string hash, IReadOnlyList<LinkPeer> holders, IReadOnlyList<LinkPeer> current) =>
        holders.Count > 0 && holders.All(holder => current.Any(peer =>
            peer.Id == holder.Id && peer.Kind == holder.Kind &&
            peer.Pods.Any(p => p.Hash == hash && !p.Here) && peer.Holding(hash) == null));

    /// <summary>
    /// Включить наушникам режим через телефон: у Windows нет доступа к каналу AAP без драйвера.
    /// Возвращает режим, который наушники подтвердили, или null.
    /// </summary>
    public async Task<string?> SetModeAsync(ulong podsAddress, string mode)
    {
        var hash = LinkMessage.HashOf(podsAddress);
        var phone = Peers.Where(p => p.Kind == LinkKind.Phone && p.Holding(hash) != null).MaxBy(p => p.LastSeen);
        if (phone == null) return null;
        var wait = new TaskCompletionSource<string?>(TaskCreationOptions.RunContinuationsAsynchronously);
        modeWaits[hash] = wait;
        log($"режим {mode} через телефон {phone.Name}");
        await SendAsync(Message(LinkType.Mode, [new LinkPods(hash, false, null, mode)]), new IPEndPoint(phone.Address, LinkMessage.Port));
        var done = await Task.WhenAny(wait.Task, Task.Delay(ModeWait)) == wait.Task ? wait.Task.Result : null;
        modeWaits.TryRemove(hash, out _);
        log(done != null ? $"режим включён: {done}" : "режим не включился");
        return done;
    }

    private LinkMessage Message(LinkType type, IReadOnlyList<LinkPods> pods) =>
        new(type, id, LinkKind.Pc, pods, Environment.MachineName);

    private async Task SayHelloAsync(LinkType type)
    {
        var message = Message(type, ownPods());
        // Рассылка по каждой сети ПК: общий 255.255.255.255 Windows отправляет только в одну сеть,
        // и это может быть VPN (Radmin и т. п.), а не Wi-Fi, где телефон.
        var targets = PhoneSignal.BroadcastAddresses().Append(IPAddress.Broadcast)
            .Concat(Peers.Select(p => p.Address)).Distinct().ToList();
        foreach (var target in targets) await SendAsync(message, new IPEndPoint(target, LinkMessage.Port));
        PeersChanged?.Invoke(); // кто-то мог пропасть по таймауту
    }

    /// <summary>
    /// Просьбы (release) шлём трижды: в Wi-Fi один пакет иногда теряется, особенно когда экран телефона
    /// выключен. Повтор безопасен — отпустить уже отпущенные наушники ничего не меняет.
    /// </summary>
    private async Task SendRepeatedAsync(LinkMessage message, IPEndPoint to)
    {
        foreach (var pause in RepeatPauses)
        {
            await Task.Delay(pause);
            await SendAsync(message, to);
        }
    }

    private static readonly int[] RepeatPauses = [0, 150, 400];

    /// <summary>Телефон держит эти наушники (по его последнему hello).</summary>
    public bool PhoneHolds(ulong podsAddress)
    {
        var hash = LinkMessage.HashOf(podsAddress);
        return Peers.Any(p => p.Kind == LinkKind.Phone && p.Holding(hash) != null);
    }

    private async Task SendAsync(LinkMessage message, IPEndPoint to)
    {
        if (udp == null) return;
        try
        {
            await udp.SendAsync(cipher.Seal(Encoding.UTF8.GetBytes(message.Encode()), LinkCipher.Now), to);
        }
        catch (Exception)
        {
            // Сети нет или она без широковещания: попробуем в следующий раз.
        }
    }

    private async Task ReceiveLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested && udp != null)
        {
            UdpReceiveResult result;
            try
            {
                result = await udp.ReceiveAsync(token);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (SocketException)
            {
                // Windows сообщает так о недоставленных пакетах: продолжаем слушать.
                continue;
            }
            catch (ObjectDisposedException)
            {
                return;
            }
            // Сигнал «забери наушники» (PCSW) идёт на тот же порт, но он для телефона.
            var clear = cipher.Open(result.Buffer, LinkCipher.Now);
            if (clear == null) continue;
            var message = LinkMessage.Parse(Encoding.UTF8.GetString(clear));
            if (message == null || message.Id == id) continue;
            OnMessage(message, result.RemoteEndPoint.Address);
        }
    }

    private readonly Dictionary<(string, LinkType, string), long> recent = [];
    private bool Fresh(LinkMessage m, LinkPods p)
    {
        var key = (m.Id, m.Type, p.Hash);
        var now = Environment.TickCount64;
        if (recent.TryGetValue(key, out var then) && now - then < 1200) return false;
        if (recent.Count > 128) recent.Clear();
        recent[key] = now;
        return true;
    }

    private void OnMessage(LinkMessage message, IPAddress from)
    {
        // Ответ на просьбу о режиме не меняет, что подключено к телефону: список наушников не трогаем.
        if (message.Type == LinkType.ModeDone)
        {
            foreach (var pods in message.Pods)
                if (modeWaits.TryGetValue(pods.Hash, out var wait)) wait.TrySetResult(pods.Mode);
            return;
        }
        bool isNew;
        lock (peers)
        {
            isNew = !peers.TryGetValue(message.Id, out var old) || DateTime.UtcNow - old.LastSeen >= PeerTimeout;
            // В просьбах (release, mode) только нужные наушники: прежнее состояние устройства сохраняем.
            var pods = message.Type is LinkType.Hi or LinkType.Hello ? message.Pods : old?.Pods ?? [];
            peers[message.Id] = new LinkPeer(message.Id, message.Kind, message.Name, from, pods, DateTime.UtcNow);
        }
        if (isNew) log($"{(message.Kind == LinkKind.Phone ? "телефон" : "ПК")} на связи: {message.Name} ({from})");
        switch (message.Type)
        {
            case LinkType.Hi:
                _ = SendAsync(Message(LinkType.Hello, ownPods()), new IPEndPoint(from, LinkMessage.Port));
                break;
            case LinkType.Release:
                foreach (var pods in message.Pods) if (Fresh(message, pods)) ReleaseRequested?.Invoke(pods.Hash);
                break;
            case LinkType.Give:
                foreach (var pods in message.Pods) if (Fresh(message, pods)) GiveRequested?.Invoke(pods.Hash);
                break;
        }
        PeersChanged?.Invoke();
    }

    public void Dispose()
    {
        timer?.Dispose();
        cts?.Cancel();
        udp?.Dispose();
    }
}
