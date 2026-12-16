namespace PodsCompanion.Core.Switching;

/// <summary>Один ручной запрос. Успех подтверждает состояние Bluetooth, а не ответ драйвера.</summary>
internal static class Reconnect
{
    internal static async Task<bool> RunAsync(
        Func<Task> release, Func<bool> connected, Func<bool> allowed,
        Func<Task<int>> send, Func<TimeSpan, Task<bool>> wait, Action<string> log)
    {
        await release();
        int[] seconds = [4, 6, 10];
        for (int attempt = 0; attempt < seconds.Length; attempt++)
        {
            if (!allowed())
            {
                log("подключение отменено: изменились условия передачи");
                return false;
            }
            if (connected()) return true;
            int sent = await send();
            log($"подключение {attempt + 1}/{seconds.Length}: команд принято {sent}, жду подтверждения Windows");
            if (await wait(TimeSpan.FromSeconds(sent > 0 ? seconds[attempt] : 2))) return true;
        }
        return allowed() && connected();
    }
}
