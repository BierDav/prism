using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;

namespace Prism.Tv;

// The TV launches .NET 6. The shared Kotlin module has its own runtime in
// the package's lib directory, as in Quay's Tizen host.
static class Device
{
    const string Library = "libprismdevice.so";

    [DllImport(Library)]
    static extern int prism_start(string directory);
    [DllImport(Library)]
    static extern int prism_worked();
    [DllImport(Library)]
    static extern int prism_reconnect(int enrolled, int key, int failed, int connected);
    [DllImport(Library)]
    static extern int prism_status(string error, string name, string ip, int connected, int signal,
        int peers, int total, [Out] byte[] buffer, int capacity);

    public static void Start(Paths paths, bool service)
    {
        NativeLibrary.SetDllImportResolver(typeof(Device).Assembly, (name, _, _) =>
            name == Library ? NativeLibrary.Load(Path.Combine(paths.Root, "lib", Library)) : IntPtr.Zero);
        // The foreground and background processes can start at the same time.
        var directory = Path.Combine(paths.Data, service ? "service" : "app");
        Directory.CreateDirectory(directory);
        if (prism_start(directory) != 0)
            throw new InvalidOperationException("Prism Kotlin startup failed");
    }

    public static void Worked() => prism_worked();

    public static bool Reconnect(bool enrolled, bool key, Status status) =>
        prism_reconnect(enrolled ? 1 : 0, key ? 1 : 0, status.Error != null ? 1 : 0, status.Management ? 1 : 0) switch
        {
            0 => false,
            1 => true,
            _ => throw new InvalidOperationException("Prism connection policy failed"),
        };

    public static string Describe(Status status)
    {
        var buffer = new byte[8192];
        var length = prism_status(status.Error, status.Fqdn, status.Ip, status.Management ? 1 : 0,
            status.Signal ? 1 : 0, status.PeersConnected, status.PeersTotal, buffer, buffer.Length);
        return length >= 0 ? Encoding.UTF8.GetString(buffer, 0, length) : "NetBird status unavailable";
    }
}
