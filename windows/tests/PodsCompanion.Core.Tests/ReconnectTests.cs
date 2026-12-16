using System.Net;
using PodsCompanion.Core.Switching;
using Xunit;

namespace PodsCompanion.Core.Tests;

public class ReconnectTests
{
    private static LinkPeer Peer(string id, string hash, bool here) =>
        new(id, LinkKind.Phone, id, IPAddress.Loopback, [new LinkPods(hash, here)], DateTime.UtcNow);

    [Fact]
    public void OnlyTheSamePhoneReleasingTheSamePairConfirms()
    {
        LinkPeer[] holders = [Peer("pixel", "max", true)];
        bool Done(params LinkPeer[] peers) => DeviceLink.ReleaseConfirmed("max", holders, peers);
        Assert.False(Done());
        Assert.False(Done(holders));
        Assert.False(Done(Peer("other", "max", false)));
        Assert.False(Done(Peer("pixel", "pro", false)));
        Assert.True(Done(Peer("pixel", "max", false)));
    }

    [Fact]
    public async Task DriverSuccessAloneDoesNotCompleteHandoff()
    {
        var release = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var waits = new List<double>();
        int sends = 0;
        var result = Reconnect.RunAsync(() => release.Task, () => false, () => true,
            () => { sends++; return Task.FromResult(2); },
            timeout => { waits.Add(timeout.TotalSeconds); return Task.FromResult(sends == 3); }, _ => { });
        Assert.Equal(0, sends);
        release.SetResult(true);
        Assert.True(await result);
        Assert.Equal(new double[] { 4, 6, 10 }, waits);
    }

    [Fact]
    public async Task NoBluetoothConnectionStopsAfterThreeAttempts()
    {
        int sends = 0;
        Assert.False(await Reconnect.RunAsync(() => Task.CompletedTask, () => false, () => true,
            () => { sends++; return Task.FromResult(2); }, _ => Task.FromResult(false), _ => { }));
        Assert.Equal(3, sends);
    }

    [Theory]
    [InlineData(true, true)]
    [InlineData(false, false)]
    public async Task RecheckBeforeRetry(bool connected, bool allowed)
    {
        int sends = 0;
        bool result = await Reconnect.RunAsync(() => Task.CompletedTask,
            () => sends > 0 && connected, () => sends == 0 || allowed,
            () => { sends++; return Task.FromResult(1); }, _ => Task.FromResult(false), _ => { });
        Assert.Equal(connected, result);
        Assert.Equal(1, sends);
    }
}
