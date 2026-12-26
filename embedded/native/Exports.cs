// C ABI for the Tizen .NET 6 launcher and KOReader's LuaJIT. The Kotlin
// library runs inside the process, with its own NativeAOT runtime.
using System.Runtime.InteropServices;
using System.Text;
using prism;

static class Exports
{
    static readonly Device App = new();
    static string? Text(nint value) => Marshal.PtrToStringUTF8(value);

    // Keep exceptions on this side of the native boundary.
    static int Guard(Func<int> operation)
    {
        try { return operation(); }
        catch (Exception e) { Console.Error.WriteLine("Prism: " + e.Message); return -1; }
    }

    [UnmanagedCallersOnly(EntryPoint = "prism_start")]
    public static int Start(nint directory) => Guard(() =>
    {
        var host = App.start(Text(directory)!);
        if (host.Length == 0) return -1;
        _ = Task.Run(() => Download(host));
        return 0;
    });

    static async Task Download(string host)
    {
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(60), MaxResponseContentBufferSize = 8 << 20 };
        var url = $"https://github.com/BierDav/prism/releases/download/overdub/arm-{host}.ovd";
        for (;;)
        {
            try
            {
                using var response = await http.GetAsync(url);
                if (response.IsSuccessStatusCode)
                {
                    var bytes = await response.Content.ReadAsByteArrayAsync();
                    if (App.accept((sbyte[])(object)bytes)) Console.Error.WriteLine("Prism update ready for next launch");
                }
            }
            catch (Exception e) { Console.Error.WriteLine("Prism update: " + e.Message); }
            await Task.Delay(TimeSpan.FromHours(6));
        }
    }

    [UnmanagedCallersOnly(EntryPoint = "prism_worked")]
    public static int Worked() => Guard(() => { App.worked(); return 0; });

    [UnmanagedCallersOnly(EntryPoint = "prism_severity")]
    public static int Severity(nint value) => Guard(() => App.severity(Text(value) ?? ""));

    [UnmanagedCallersOnly(EntryPoint = "prism_percent")]
    public static int Percent(double value) => Guard(() => App.percent(value));

    [UnmanagedCallersOnly(EntryPoint = "prism_reconnect")]
    public static int Reconnect(int enrolled, int key, int failed, int connected) =>
        Guard(() => App.reconnect(enrolled != 0, key != 0, failed != 0, connected != 0) ? 1 : 0);

    [UnmanagedCallersOnly(EntryPoint = "prism_status")]
    public static unsafe int Status(nint error, nint name, nint ip, int connected, int signal,
                             int peers, int total, nint buffer, int capacity) => Guard(() =>
    {
        var message = App.status(Text(error), Text(name), Text(ip), connected != 0, signal != 0, peers, total);
        return Encoding.UTF8.GetBytes(message, new Span<byte>((void*)buffer, capacity));
    });
}
