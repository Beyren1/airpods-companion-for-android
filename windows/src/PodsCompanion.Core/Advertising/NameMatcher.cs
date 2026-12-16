using System.Text.RegularExpressions;

namespace PodsCompanion.Core.Advertising;

/// <summary>
/// Сопоставляет имя сопряжённого Bluetooth-устройства («AirPods Pro Beyren») с моделью из рекламы.
/// Тот же подход, что ConnectedNameMatcher в Android-приложении: счёт = сколько слов названия модели
/// есть в имени, и имя без слова линейки («AirPods» у AirPods 4) не подходит к Pro и Max.
/// </summary>
public static partial class NameMatcher
{
    private static readonly string[] LineWords = ["pro", "max"];

    public static IReadOnlySet<PodsModel> ModelsForName(string deviceName)
    {
        lock (Cache)
        {
            if (Cache.TryGetValue(deviceName, out var models)) return models;
            if (Cache.Count >= 64) Cache.Clear();
            return Cache[deviceName] = Match(deviceName);
        }
    }

    private static readonly Dictionary<string, IReadOnlySet<PodsModel>> Cache = [];
    private static readonly Dictionary<PodsModel, HashSet<string>> Tokens =
        PodsModel.All.ToDictionary(m => m, m => Words(m.DisplayName));
    private static IReadOnlySet<PodsModel> Match(string deviceName)
    {
        var name = Words(deviceName);
        // Поколение, Pro или Max сами по себе не подтверждают марку.
        if (!name.Overlaps(["airpods", "beats", "powerbeats", "powerbeats3", "beatsx"]))
            return new HashSet<PodsModel>();
        var scored = PodsModel.All.Select(m => (Model: m, Score: Tokens[m].Count(name.Contains))).ToList();
        int best = scored.Max(s => s.Score);
        if (best == 0) return new HashSet<PodsModel>();
        var matched = scored.Where(s => s.Score == best).Select(s => s.Model).ToList();
        var sameLine = matched.Where(m => LineWords.All(w => name.Contains(w) || !Tokens[m].Contains(w))).ToList();
        return (sameLine.Count > 0 ? sameLine : matched).ToHashSet();
    }

    /// <summary>Похоже ли имя на наушники Apple или Beats.</summary>
    public static bool LooksLikePods(string deviceName) => ModelsForName(deviceName).Count > 0;

    // «AirPods Pro 2 (USB-C)» → [airpods, pro, 2, usb, c]
    private static HashSet<string> Words(string text) =>
        NonWord().Split(text.ToLowerInvariant()).Where(w => w.Length > 0).ToHashSet();

    [GeneratedRegex(@"[^\p{L}\p{N}]+")]
    private static partial Regex NonWord();
}
