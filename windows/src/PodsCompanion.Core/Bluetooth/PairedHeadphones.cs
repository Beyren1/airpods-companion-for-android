using PodsCompanion.Core.Advertising;
using Windows.Devices.Bluetooth;
using Windows.Devices.Enumeration;

namespace PodsCompanion.Core.Bluetooth;

/// <summary>Сопряжённые с ПК наушники Apple/Beats.</summary>
public sealed record PairedPods(string Name, ulong Address, bool Connected, IReadOnlySet<PodsModel> Models)
{
    /// <summary>Адрес как в путях устройств Windows: 12 шестнадцатеричных цифр без разделителей.</summary>
    public string AddressHex => Address.ToString("X12");
}

/// <summary>
/// Список сопряжённых наушников и подключены ли они к ПК сейчас. Наушники Apple узнаём по имени,
/// как в Android-приложении: модель из имени потом связывает их с рекламой рядом.
/// </summary>
public sealed class PairedHeadphones : IDisposable
{
    private readonly Dictionary<ulong, BluetoothDevice> devices = [];
    /// <summary>Id устройства Windows → адрес: уже известные устройства не открываем заново.</summary>
    private readonly Dictionary<string, ulong> knownIds = [];
    private readonly object gate = new();
    private bool disposed;

    /// <summary>Наушники подключились к ПК или отключились от него (вызывается из потока Bluetooth).</summary>
    public event Action<PairedPods>? ConnectionChanged;

    public IReadOnlyList<PairedPods> Current
    {
        get
        {
            lock (gate)
            {
                return devices.Values.Select(ToPods).ToList();
            }
        }
    }

    /// <summary>Перечитать список сопряжённых устройств: пользователь мог сопрячь новые наушники.</summary>
    public async Task RefreshAsync()
    {
        var infos = await DeviceInformation.FindAllAsync(BluetoothDevice.GetDeviceSelectorFromPairingState(true));
        var seen = new HashSet<ulong>();
        foreach (var info in infos)
        {
            if (!NameMatcher.LooksLikePods(info.Name)) continue;
            // Открывать BluetoothDevice заново каждые 15 с незачем: на некоторых адаптерах это
            // дёргает стек Bluetooth, и звук в наушниках прерывается.
            lock (gate)
            {
                if (disposed) return;
                if (knownIds.TryGetValue(info.Id, out var known) && devices.ContainsKey(known))
                {
                    seen.Add(known);
                    continue;
                }
            }
            BluetoothDevice? device;
            try
            {
                device = await BluetoothDevice.FromIdAsync(info.Id);
            }
            catch (Exception)
            {
                continue;
            }
            if (device == null) continue;
            seen.Add(device.BluetoothAddress);
            lock (gate)
            {
                if (disposed)
                {
                    device.Dispose();
                    return;
                }
                knownIds[info.Id] = device.BluetoothAddress;
                if (devices.ContainsKey(device.BluetoothAddress))
                {
                    device.Dispose();
                    continue;
                }
                device.ConnectionStatusChanged += OnConnectionStatusChanged;
                devices[device.BluetoothAddress] = device;
            }
        }
        lock (gate)
        {
            foreach (var id in knownIds.Keys.Where(id => !seen.Contains(knownIds[id])).ToList())
                knownIds.Remove(id);
            foreach (var gone in devices.Keys.Where(a => !seen.Contains(a)).ToList())
            {
                devices[gone].ConnectionStatusChanged -= OnConnectionStatusChanged;
                devices[gone].Dispose();
                devices.Remove(gone);
            }
        }
    }

    private void OnConnectionStatusChanged(BluetoothDevice sender, object args)
    {
        PairedPods pods;
        lock (gate)
        {
            if (disposed || !devices.ContainsValue(sender)) return;
            pods = ToPods(sender);
        }
        ConnectionChanged?.Invoke(pods);
    }

    private static PairedPods ToPods(BluetoothDevice d) =>
        new(d.Name, d.BluetoothAddress, d.ConnectionStatus == BluetoothConnectionStatus.Connected, NameMatcher.ModelsForName(d.Name));

    public void Dispose()
    {
        lock (gate)
        {
            disposed = true;
            knownIds.Clear();
            foreach (var d in devices.Values)
            {
                d.ConnectionStatusChanged -= OnConnectionStatusChanged;
                d.Dispose();
            }
            devices.Clear();
        }
    }
}
