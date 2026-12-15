using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace PodsCompanion.Core.Switching;

internal sealed class LinkCipher(string code)
{
    private readonly byte[] key = SHA256.HashData(Encoding.UTF8.GetBytes($"pods/udp/{code}"));
    private readonly byte[] ble = SHA256.HashData(Encoding.UTF8.GetBytes($"pods/ble/{code}"));
    private readonly Queue<string> seen = new();
    public static long Now => DateTimeOffset.UtcNow.ToUnixTimeSeconds();

    public byte[] Seal(byte[] message, long now)
    {
        byte[] data = new byte[8 + message.Length];
        BinaryPrimitives.WriteInt64BigEndian(data, now);
        message.CopyTo(data, 8);
        var result = new byte[data.Length + 28];
        RandomNumberGenerator.Fill(result.AsSpan(0, 12));
        using var aes = new AesGcm(key, 16);
        aes.Encrypt(result.AsSpan(0, 12), data, result.AsSpan(12, data.Length), result.AsSpan(12 + data.Length));
        return result;
    }

    public byte[]? Open(byte[] packet, long now)
    {
        if (packet.Length is < 37 or > 2048) return null;
        var data = new byte[packet.Length - 28];
        using var aes = new AesGcm(key, 16);
        try { aes.Decrypt(packet.AsSpan(0, 12), packet.AsSpan(12, data.Length), packet.AsSpan(12 + data.Length), data); }
        catch (CryptographicException) { return null; }
        var time = BinaryPrimitives.ReadInt64BigEndian(data);
        if (time < now - 60 || time > now + 60) return null;
        var nonce = Convert.ToHexString(packet.AsSpan(0, 12));
        lock (seen)
        {
            if (seen.Contains(nonce)) return null;
            seen.Enqueue(nonce);
            if (seen.Count > 512) seen.Dequeue();
        }
        return data[8..];
    }

    public byte[] SignSignal(byte[] payload, long now)
    {
        var data = new byte[24];
        payload.CopyTo(data, 0);
        BinaryPrimitives.WriteUInt32BigEndian(data.AsSpan(12), (uint)now);
        HMACSHA256.HashData(ble, data.AsSpan(0, 16)).AsSpan(0, 8).CopyTo(data.AsSpan(16));
        return data;
    }
}
