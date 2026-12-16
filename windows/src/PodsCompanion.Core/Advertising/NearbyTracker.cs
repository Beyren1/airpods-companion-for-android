namespace PodsCompanion.Core.Advertising;

/// <summary>Последний пакет с одного адреса рекламы.</summary>
public sealed record NearbyPods(ulong Address, ProximityPairingMessage Message, int Rssi, DateTime SeenAt);

/// <summary>
/// Наушники рядом по пакетам рекламы. Адрес рекламы у AirPods случайный и меняется, поэтому
/// свои наушники выбираем по модели (из имени сопряжённого устройства) и самому сильному сигналу.
/// Чистый класс без Bluetooth: время передаётся снаружи, поэтому легко тестируется.
/// </summary>
public sealed class NearbyTracker
{
    /// <summary>Пакеты старше этого забываем: подключённые AirPods шлют рекламу примерно раз в 5 с.</summary>
    public static readonly TimeSpan StaleAfter = TimeSpan.FromSeconds(20);

    /// <summary>Чужие наушники за стеной слышно слабо: такие не считаем «рядом».</summary>
    public const int MinRssi = -80;

    private readonly Dictionary<ulong, NearbyPods> byAddress = [];
    private readonly object gate = new();
    private DateTime nextPrune;

    public void OnPacket(ulong address, ProximityPairingMessage message, int rssi, DateTime now)
    {
        lock (gate)
        {
            if (byAddress.TryGetValue(address, out var previous) && previous.SeenAt > now) return;
            byAddress[address] = new NearbyPods(address, message, rssi, now);
            // Даже когда сопряжённых наушников нет, Best может не вызываться часами.
            if (now >= nextPrune)
            {
                Prune(now);
                nextPrune = now + StaleAfter;
            }
        }
    }

    /// <summary>Ближайшие из подходящих моделей; null — таких рядом нет.</summary>
    public NearbyPods? Best(IReadOnlySet<PodsModel> models, DateTime now, bool forPlayback = false)
    {
        lock (gate)
        {
            NearbyPods? best = null;
            foreach (var p in byAddress.Values)
            {
                if (p.Rssi < MinRssi || p.SeenAt > now || now - p.SeenAt > StaleAfter ||
                    p.Message.Model is not { } m || !models.Contains(m)) continue;
                // У Max один передатчик. По уровню сигнала нельзя определить, чьи Max надели.
                // При ротации адреса ждём, пока старый пакет исчезнет из окна наблюдения.
                if (forPlayback && best != null &&
                    (m.Kind == PodsKind.Single || best.Message.Model?.Kind == PodsKind.Single)) return null;
                if (best == null || p.Rssi > best.Rssi || (p.Rssi == best.Rssi && p.SeenAt > best.SeenAt))
                    best = p;
            }
            return best;
        }
    }

    private void Prune(DateTime now)
    {
        foreach (var stale in byAddress.Where(kv => now - kv.Value.SeenAt > StaleAfter).Select(kv => kv.Key).ToList())
            byAddress.Remove(stale);
    }
}
