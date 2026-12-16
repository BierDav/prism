using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Security.Cryptography;
using System.Text.Json;
using System.Threading;

namespace Prism.Tv;

/// <summary>
/// NetBird's static Linux client, shipped in the package (lib/netbird), run
/// from the app's data directory: the TV executes it only from there, after
/// chmod. Userspace mode (no TUN: the app has no CAP_NET_ADMIN, and the TV's
/// VPN service is not supported), which hands the connections the fleet's
/// policies let in to 127.0.0.1 on the same port, as on the e-reader
/// (fleet hosts/david-eb).
///
/// A shell loop (run.sh, the TV's own /bin/sh) keeps `netbird service run`
/// going in a session of its own, so it outlives the app.
/// </summary>
sealed class Netbird
{
    readonly Paths paths;
    readonly Action<string> log;

    public Netbird(Paths paths, Action<string> log)
    {
        this.paths = paths;
        this.log = log;
    }

    string Binary => Path.Combine(paths.Data, "netbird");
    string Packaged => Path.Combine(paths.Root, "lib", "netbird");
    string Socket => "unix://" + Path.Combine(paths.Data, "netbird.sock");
    string Script => Path.Combine(paths.Data, "run.sh");
    string TokenFile => Path.Combine(paths.Data, "supervisor.token");
    string Heartbeat => Path.Combine(paths.Data, "supervisor.alive");

    /// <summary>The environment of every NetBird process the app starts.</summary>
    public string[] Environment => new[]
    {
        "PATH=/usr/bin:/bin:/usr/sbin:/sbin",
        "HOME=" + paths.Data,
        "NB_STATE_DIR=" + Path.Combine(paths.Data, "state"),
        // Userspace WireGuard and network stack; what the policies let in
        // goes to loopback.
        "NB_USE_NETSTACK_MODE=true",
        "NB_ENABLE_NETSTACK_LOCAL_FORWARDING=true",
        // Netstack mode's SOCKS5 proxy on 127.0.0.1:1080 would hand the
        // fleet to every app on the TV.
        "NB_NETSTACK_SKIP_PROXY=true",
        "NB_DISABLE_SSH_CONFIG=true",
    };

    /// <summary>
    /// Makes sure a supervisor of this package's client runs, replacing one
    /// of an older package.
    ///
    /// Each launch of the app sees only its own processes, not those an
    /// earlier launch left running, so neither pids nor signals reach the
    /// supervisor. It is reached through files instead: it rewrites
    /// supervisor.alive every 5 s, and it ends its NetBird and itself as
    /// soon as supervisor.token no longer holds its own token (a hash of the
    /// client and the script).
    /// </summary>
    public void EnsureRunning()
    {
        var script = RunScript(paths.Data, Socket);
        // Hashing the 40 MB client takes a while on the TV: once per launch.
        packagedHash ??= Hash(Packaged);
        var token = packagedHash[..16] + HashText(script)[..16];
        if (Beating())
        {
            if (Read(TokenFile) == token)
                return;
            log("netbird: replacing the supervisor of an older package");
            File.WriteAllText(TokenFile, "stop");
            for (int i = 0; i < 40 && Beating(); i++)
                Thread.Sleep(1000);
            if (Beating())
                throw new InvalidOperationException("the old supervisor didn't stop within 40 s");
        }

        if (!File.Exists(Binary) || Hash(Binary) != packagedHash)
        {
            log("netbird: installing the packaged client");
            var staged = Binary + ".new";
            File.Copy(Packaged, staged, true);
            Native.Chmod(staged, 0b111_101_101);
            // A rename, not a copy over: an old one may still be mapped.
            File.Move(staged, Binary, true);
        }
        Directory.CreateDirectory(Path.Combine(paths.Data, "state"));
        File.WriteAllText(Script, script);
        File.WriteAllText(TokenFile, token);
        var pid = Native.SpawnDetached(new[] { "/bin/sh", Script, token }, Environment);
        log($"netbird: started the supervisor (pid {pid})");
        // The daemon's socket comes up within a few seconds.
        for (int i = 0; i < 30 && !File.Exists(Path.Combine(paths.Data, "netbird.sock")); i++)
            Thread.Sleep(500);
    }

    string packagedHash;

    /// <summary>Whether a supervisor wrote its heartbeat within the last 20 s.</summary>
    bool Beating() =>
        File.Exists(Heartbeat) && DateTime.UtcNow - File.GetLastWriteTimeUtc(Heartbeat) < TimeSpan.FromSeconds(20);

    static string Read(string file)
    {
        try
        {
            return File.ReadAllText(file).Trim();
        }
        catch (IOException)
        {
            return null;
        }
    }

    /// <summary>
    /// Joins the fleet with a one-off setup key, or brings a joined peer up
    /// again (the daemon remembers that it was up, but not after every crash).
    /// </summary>
    public void Up(string hostname, string setupKeyFile)
    {
        var args = new List<string> { "up", "--daemon-addr", Socket, "--disable-dns", "--hostname", hostname };
        if (setupKeyFile != null)
        {
            args.Add("--setup-key-file");
            args.Add(setupKeyFile);
        }
        var (code, output) = Run(args, 120_000);
        log($"netbird up: exit {code}: {output.Trim()}");
        if (code != 0)
            throw new InvalidOperationException("netbird up failed: " + output.Trim());
    }

    /// <summary>`netbird status --json`; Error is set while the daemon doesn't answer.</summary>
    public Status Status()
    {
        var (code, output) = Run(new[] { "status", "--daemon-addr", Socket, "--json" }, 20_000);
        if (code != 0)
            return new Status { Error = output.Trim() };
        try
        {
            using var doc = JsonDocument.Parse(output);
            var root = doc.RootElement;
            var status = new Status
            {
                Ip = Str(root, "netbirdIp"),
                Fqdn = Str(root, "fqdn"),
                Management = root.TryGetProperty("management", out var m) && m.TryGetProperty("connected", out var mc) && mc.GetBoolean(),
                Signal = root.TryGetProperty("signal", out var s) && s.TryGetProperty("connected", out var sc) && sc.GetBoolean(),
            };
            if (root.TryGetProperty("peers", out var p))
            {
                status.PeersConnected = p.TryGetProperty("connected", out var c) ? c.GetInt32() : 0;
                status.PeersTotal = p.TryGetProperty("total", out var t) ? t.GetInt32() : 0;
            }
            return status;
        }
        catch (JsonException e)
        {
            return new Status { Error = "unreadable status: " + e.Message };
        }
    }

    (int, string) Run(IEnumerable<string> args, int timeoutMs)
    {
        var psi = new ProcessStartInfo(Binary)
        {
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
        };
        foreach (var a in args)
            psi.ArgumentList.Add(a);
        psi.Environment.Clear();
        foreach (var e in Environment)
        {
            var i = e.IndexOf('=');
            psi.Environment[e[..i]] = e[(i + 1)..];
        }
        using var p = Process.Start(psi)!;
        var stdout = p.StandardOutput.ReadToEndAsync();
        var stderr = p.StandardError.ReadToEndAsync();
        if (!p.WaitForExit(timeoutMs))
        {
            p.Kill();
            return (-1, "timed out");
        }
        return (p.ExitCode, stdout.Result + stderr.Result);
    }

    // $1 is the supervisor's token (EnsureRunning). The heartbeat is a
    // file's write time, so no date(1) is needed.
    static string RunScript(string data, string socket) => $@"#!/bin/sh
# Prism TV's NetBird supervisor, written by the app (tizen/src/Netbird.cs):
# keeps `netbird service run` going, its log at most 1 MiB (and one old one),
# beats every 5 s, and ends itself and NetBird once supervisor.token no
# longer holds its token.
d='{data}'
me=""$1""
cd ""$d"" || exit 1
mine() {{ [ ""$(cat supervisor.token 2>/dev/null)"" = ""$me"" ]; }}
while mine; do
  if [ -f netbird.log ] && [ $(wc -c < netbird.log) -gt 1048576 ]; then mv netbird.log netbird.log.1; fi
  rm -f netbird.sock
  ./netbird service run --daemon-addr '{socket}' --log-file ""$d/netbird.log"" --log-level info &
  nb=$!
  while kill -0 $nb 2>/dev/null; do
    : > supervisor.alive
    if ! mine; then kill $nb; wait $nb; exit 0; fi
    sleep 5
  done
  : > supervisor.alive
  sleep 10
done
";

    static string Hash(string file)
    {
        using var s = File.OpenRead(file);
        using var sha = SHA256.Create();
        return Convert.ToHexString(sha.ComputeHash(s));
    }

    static string HashText(string text)
    {
        using var sha = SHA256.Create();
        return Convert.ToHexString(sha.ComputeHash(System.Text.Encoding.UTF8.GetBytes(text)));
    }

    static string Str(JsonElement e, string name) =>
        e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;
}

sealed class Status
{
    public string Error;
    public string Ip;
    public string Fqdn;
    public bool Management;
    public bool Signal;
    public int PeersConnected;
    public int PeersTotal;

    public override string ToString() =>
        Error != null
            ? "NetBird: " + Error
            : $"NetBird: {(Management ? "connected" : "not connected")} as {Fqdn ?? "?"} ({Ip ?? "no address"}), signal {(Signal ? "up" : "down")}, peers {PeersConnected}/{PeersTotal}";
}
