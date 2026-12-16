using System;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;

namespace Prism.Tv;

/// <summary>The few libc calls .NET 6 has no API for: chmod and a detached spawn.</summary>
static class Native
{
    [DllImport("libc", SetLastError = true)]
    static extern int chmod(string path, uint mode);

    [DllImport("libc", SetLastError = true)]
    static extern int fcntl(int fd, int cmd, int arg);

    [DllImport("libc")]
    static extern int posix_spawnattr_init(IntPtr attr);

    [DllImport("libc")]
    static extern int posix_spawnattr_setflags(IntPtr attr, short flags);

    [DllImport("libc")]
    static extern int posix_spawnattr_destroy(IntPtr attr);

    [DllImport("libc")]
    static extern int posix_spawn_file_actions_init(IntPtr actions);

    [DllImport("libc")]
    static extern int posix_spawn_file_actions_addopen(IntPtr actions, int fd, string path, int oflag, uint mode);

    [DllImport("libc")]
    static extern int posix_spawn_file_actions_destroy(IntPtr actions);

    [DllImport("libc")]
    static extern int posix_spawn(out int pid, string path, IntPtr actions, IntPtr attr, string[] argv, string[] envp);

    const int F_GETFD = 1, F_SETFD = 2, FD_CLOEXEC = 1;
    const short POSIX_SPAWN_SETSID = 0x80; // glibc >= 2.26 (the TV has 2.30)
    const int O_RDONLY = 0, O_WRONLY = 1;

    public static void Chmod(string path, uint mode)
    {
        if (chmod(path, mode) != 0)
            throw new Win32Exception(Marshal.GetLastWin32Error(), "chmod " + path);
    }

    /// <summary>
    /// Starts argv[0] in a session of its own, stdin and stdout/stderr on
    /// /dev/null, without this process's descriptors: it outlives the app,
    /// which the TV ends whenever the owner leaves it.
    /// </summary>
    public static int SpawnDetached(string[] argv, string[] env)
    {
        // The launcher hands the app descriptors without close-on-exec
        // (AUL's and launchpad's sockets); the child must not keep them.
        foreach (var entry in Directory.GetFiles("/proc/self/fd"))
        {
            if (int.TryParse(Path.GetFileName(entry), out var fd) && fd > 2)
            {
                var flags = fcntl(fd, F_GETFD, 0);
                if (flags >= 0 && (flags & FD_CLOEXEC) == 0)
                    fcntl(fd, F_SETFD, flags | FD_CLOEXEC);
            }
        }

        // posix_spawnattr_t and posix_spawn_file_actions_t are a few hundred
        // bytes on 32-bit glibc; 1 KiB each is plenty.
        var attr = Marshal.AllocHGlobal(1024);
        var actions = Marshal.AllocHGlobal(1024);
        try
        {
            Check(posix_spawnattr_init(attr), "posix_spawnattr_init");
            Check(posix_spawnattr_setflags(attr, POSIX_SPAWN_SETSID), "posix_spawnattr_setflags");
            Check(posix_spawn_file_actions_init(actions), "posix_spawn_file_actions_init");
            Check(posix_spawn_file_actions_addopen(actions, 0, "/dev/null", O_RDONLY, 0), "addopen 0");
            Check(posix_spawn_file_actions_addopen(actions, 1, "/dev/null", O_WRONLY, 0), "addopen 1");
            Check(posix_spawn_file_actions_addopen(actions, 2, "/dev/null", O_WRONLY, 0), "addopen 2");
            var args = new string[argv.Length + 1];
            Array.Copy(argv, args, argv.Length);
            var envp = new string[env.Length + 1];
            Array.Copy(env, envp, env.Length);
            Check(posix_spawn(out var pid, argv[0], actions, attr, args, envp), "posix_spawn " + argv[0]);
            return pid;
        }
        finally
        {
            posix_spawn_file_actions_destroy(actions);
            posix_spawnattr_destroy(attr);
            Marshal.FreeHGlobal(actions);
            Marshal.FreeHGlobal(attr);
        }
    }

    static void Check(int result, string what)
    {
        // posix_spawn* return the error number instead of setting errno.
        if (result != 0)
            throw new Win32Exception(result, what);
    }
}
