using System;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Threading;

namespace Prism.Tv;

/// <summary>Where the package and its writable data live.</summary>
sealed record Paths(string Root, string Data)
{
    public static Paths Detect()
    {
        // The app framework sets both (AUL_ROOT_PATH is the read-only
        // install, XDG_DATA_HOME apps_rw/<package>/data).
        var root = System.Environment.GetEnvironmentVariable("AUL_ROOT_PATH")
            ?? Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, ".."));
        var data = System.Environment.GetEnvironmentVariable("XDG_DATA_HOME")
            ?? throw new InvalidOperationException("XDG_DATA_HOME is not set: not started by the TV's app framework");
        return new Paths(root, data.TrimEnd('/'));
    }
}

/// <summary>The peer's name, kept from the enrollment.</summary>
sealed class Config
{
    public string Hostname { get; set; }
}

static class Program
{
    /// <summary>
    /// Where enrollment leaves the peer's name and its one-off setup key:
    /// the one directory `sdb push` may write on a TV in developer mode.
    /// The app reads it once and deletes it.
    /// </summary>
    const string Enrollment = "/home/owner/share/tmp/sdk_tools/prism-tv.json";

    static readonly object LogGate = new();
    static Paths paths;
    /// <summary>The last tick's outcome, shared by the UI app and the service.</summary>
    static string StatusFile => Path.Combine(paths.Data, "status.txt");

    static string status
    {
        get
        {
            try
            {
                return File.ReadAllText(StatusFile).Trim();
            }
            catch (IOException)
            {
                return "starting";
            }
        }
        set => File.WriteAllText(StatusFile, value + "\n");
    }

    static int Main(string[] args)
    {
        paths = Paths.Detect();
        var app = System.Environment.GetEnvironmentVariable("AUL_APPID") ?? "?";
        Log($"{app} starting (root {paths.Root}, data {paths.Data})");
        Device.Start(paths, app == "at.quickme.prism.netbird");
        var netbird = new Netbird(paths, Log);
        new Thread(ServeStatus) { IsBackground = true, Name = "status" }.Start();

        for (;;)
        {
            try
            {
                // The UI app and the service both tick; one at a time (an
                // exclusive open is an flock on Linux, which holds across the
                // TV's separate launches).
                using (new FileStream(Path.Combine(paths.Data, "tick.lock"), FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None))
                {
                    Tick(netbird);
                    Device.Worked();
                }
            }
            catch (IOException e) when (e.HResult == 11 || e.Message.Contains("being used by another process"))
            {
                // The other app is ticking.
            }
            catch (Exception e)
            {
                status = "error: " + e.Message;
                Log("error: " + e);
            }
            Thread.Sleep(TimeSpan.FromSeconds(30));
        }
    }

    static void Tick(Netbird netbird)
    {
        netbird.EnsureRunning();

        var configFile = Path.Combine(paths.Data, "config.json");
        var config = File.Exists(configFile)
            ? JsonSerializer.Deserialize<Config>(File.ReadAllText(configFile)) ?? new Config()
            : new Config();

        string setupKeyFile = null;
        if (File.Exists(Enrollment))
        {
            Log("enrollment: found " + Enrollment);
            using (var doc = JsonDocument.Parse(File.ReadAllText(Enrollment)))
            {
                var root = doc.RootElement;
                config.Hostname = root.GetProperty("hostname").GetString();
                // Without a key it only renames the peer, at its next `up`.
                if (root.TryGetProperty("setupKey", out var key))
                {
                    setupKeyFile = Path.Combine(paths.Data, "setup-key");
                    // Private before the key is in it.
                    File.WriteAllText(setupKeyFile, "");
                    Native.Chmod(setupKeyFile, 0b110_000_000);
                    File.WriteAllText(setupKeyFile, key.GetString());
                }
            }
            File.WriteAllText(configFile, JsonSerializer.Serialize(config));
            try
            {
                File.Delete(Enrollment);
            }
            catch (Exception e)
            {
                Log("enrollment: could not delete " + Enrollment + ": " + e.Message);
            }
        }

        var current = netbird.Status();
        if (Device.Reconnect(config.Hostname != null, setupKeyFile != null, current))
        {
            try
            {
                netbird.Up(config.Hostname, setupKeyFile);
            }
            finally
            {
                if (setupKeyFile != null)
                    File.Delete(setupKeyFile);
            }
            current = netbird.Status();
        }
        status = config.Hostname == null ? "not enrolled (no " + Enrollment + "); " + current : current.ToString();
    }

    /// <summary>
    /// The status and the logs' tails as text on 127.0.0.1:7415, for `sdb
    /// forward` and the fleet (NetBird hands its connections to loopback).
    /// </summary>
    static void ServeStatus()
    {
        for (;;)
        {
            try
            {
#if LAN_STATUS
                // Development builds only (-p:DefineConstants=LAN_STATUS):
                // `sdb forward` can't reach an app's sockets, so the status
                // listens on the LAN too.
                var listener = new TcpListener(IPAddress.Any, 7415);
#else
                var listener = new TcpListener(IPAddress.Loopback, 7415);
#endif
                // Whichever of the UI app and the service binds first serves.
                listener.Start();
                for (;;)
                {
                    using var client = listener.AcceptTcpClient();
                    var text = new StringBuilder(status).Append('\n');
                    foreach (var (name, lines) in new[] { ("prism-tv.log", 30), ("netbird.log", 60) })
                        text.Append("\n--- ").Append(name).Append('\n').Append(Tail(Path.Combine(paths.Data, name), lines));
                    client.GetStream().Write(Encoding.UTF8.GetBytes(text.ToString()));
                }
            }
            catch (Exception e) when (e is SocketException || e is IOException)
            {
                Thread.Sleep(TimeSpan.FromSeconds(30));
            }
        }
    }

    static string Tail(string file, int lines)
    {
        try
        {
            using var s = new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
            s.Seek(Math.Max(0, s.Length - 64 * 1024), SeekOrigin.Begin);
            var all = new StreamReader(s).ReadToEnd().Split('\n');
            return string.Join('\n', all[Math.Max(0, all.Length - lines - 1)..]);
        }
        catch (IOException e)
        {
            return "(" + e.Message + ")\n";
        }
    }

    static void Log(string line)
    {
        lock (LogGate)
        {
            var file = Path.Combine(paths.Data, "prism-tv.log");
            if (File.Exists(file) && new FileInfo(file).Length > 512 * 1024)
                File.Move(file, file + ".1", true);
            File.AppendAllText(file, DateTime.UtcNow.ToString("u") + " " + line + "\n");
        }
    }
}
