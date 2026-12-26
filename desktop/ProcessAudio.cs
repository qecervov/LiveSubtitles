using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using NAudio.CoreAudioApi;

namespace LiveSubtitles;

internal record AudioSource(string Id, string Title, string Detail, int Pid = 0,
    string? BrowserId = null, int TabId = 0, float Peak = 0);

internal static class AudioSources
{
    public static AudioSource[] Read()
    {
        using var enumerator = new MMDeviceEnumerator();
        var sources = new Dictionary<int, AudioSource>();
        foreach (var device in enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
        {
            using (device)
            {
                var sessions = device.AudioSessionManager.Sessions;
                for (int index = 0; index < sessions.Count; index++)
                {
                    using var session = sessions[index];
                    try
                    {
                        if (session.State != NAudio.CoreAudioApi.Interfaces.AudioSessionState.AudioSessionStateActive
                            || session.IsSystemSoundsSession) continue;
                        var pid = (int)session.GetProcessID;
                        if (pid <= 0 || pid == Environment.ProcessId) continue;
                        using var process = Process.GetProcessById(pid);
                        var title = process.MainWindowTitle;
                        if (string.IsNullOrWhiteSpace(title)) title = session.DisplayName;
                        if (string.IsNullOrWhiteSpace(title) || title.StartsWith('@')) title = process.ProcessName;
                        var peak = session.AudioMeterInformation.MasterPeakValue;
                        if (!sources.TryGetValue(pid, out var previous) || peak > previous.Peak)
                            sources[pid] = new($"win:{pid}", title, "Приложение Windows", pid, Peak: peak);
                    }
                    catch (Exception ex) when (ex is COMException or ArgumentException or InvalidOperationException) { }
                }
            }
        }
        return sources.Values.OrderByDescending(source => source.Peak).ThenBy(source => source.Title).ToArray();
    }
}

public static class ProcessAudio
{
    private const uint StreamFlags = 0x00020000 | 0x00040000 | 0x80000000 | 0x08000000;
    private const int FrameBytes = 6400;

    internal static Task Run(int pid, Func<byte[], ValueTask> send, CancellationToken cancellation) =>
        Task.Run(() => Read(pid, send, cancellation), cancellation);

    private static void Read(int pid, Func<byte[], ValueTask> send, CancellationToken cancellation)
    {
        if (!OperatingSystem.IsWindowsVersionAtLeast(10, 0, 20348))
            throw new NotSupportedException("Захват отдельных программ требует Windows 11.");
        using var process = Process.GetProcessById(pid);
        using var signal = new AutoResetEvent(false);
        var callback = new Activation();
        var parameters = Marshal.AllocHGlobal(12);
        Marshal.WriteInt32(parameters, 0, 1); // AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK
        Marshal.WriteInt32(parameters, 4, pid);
        Marshal.WriteInt32(parameters, 8, 0); // PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE
        var variant = new BlobVariant { Type = 65, Length = 12, Pointer = parameters };
        var handler = IntPtr.Zero;
        AudioClient? client = null;
        CaptureClient? capture = null;
        try
        {
            handler = Marshal.GetComInterfaceForObject(callback, typeof(CompletionHandler));
            Guid clientId = typeof(AudioClient).GUID;
            Check(ActivateAudioInterfaceAsync("VAD\\Process_Loopback", ref clientId, ref variant,
                handler, out var operation));
            try { client = callback.Result.Task.WaitAsync(TimeSpan.FromSeconds(10)).GetAwaiter().GetResult(); }
            finally { Marshal.ReleaseComObject(operation); }
            cancellation.ThrowIfCancellationRequested();
            var format = new WaveFormat { Tag = 1, Channels = 1, Rate = 16000,
                Average = 32000, Alignment = 2, Bits = 16 };
            Check(client.Initialize(0, StreamFlags, 0, 0, ref format, IntPtr.Zero));
            Check(client.SetEventHandle(signal.SafeWaitHandle.DangerousGetHandle()));
            var captureId = typeof(CaptureClient).GUID;
            Check(client.GetService(ref captureId, out var service));
            capture = (CaptureClient)service;
            Check(client.Start());
            var packet = new byte[FrameBytes];
            int filled = 0;
            var waits = new[] {signal, cancellation.WaitHandle};
            while (!cancellation.IsCancellationRequested)
            {
                if (process.HasExited) throw new InvalidOperationException("Выбранное приложение закрыто.");
                if (WaitHandle.WaitAny(waits, 350) != 0) continue;
                while (!cancellation.IsCancellationRequested)
                {
                    Check(capture.GetNextPacketSize(out uint frames));
                    if (frames == 0) break;
                    Check(capture.GetBuffer(out var source, out frames, out uint flags, out _, out _));
                    var ready = new List<byte[]>();
                    try
                    {
                        // Retain only complete 200 ms PCM frames, including WASAPI silence.
                        int bytes = checked((int)frames * 2);
                        for (int offset = 0; offset < bytes;)
                        {
                            int length = Math.Min(bytes - offset, FrameBytes - filled);
                            if ((flags & 2) != 0) Array.Clear(packet, filled, length);
                            else Marshal.Copy(IntPtr.Add(source, offset), packet, filled, length);
                            offset += length;
                            filled += length;
                            if (filled != FrameBytes) continue;
                            ready.Add(packet);
                            packet = new byte[FrameBytes];
                            filled = 0;
                        }
                    }
                    finally { Check(capture.ReleaseBuffer(frames)); }
                    foreach (var complete in ready) send(complete).AsTask().GetAwaiter().GetResult();
                }
            }
        }
        finally
        {
            client?.Stop();
            if (capture is not null) Marshal.ReleaseComObject(capture);
            if (client is not null) Marshal.ReleaseComObject(client);
            if (handler != IntPtr.Zero) Marshal.Release(handler);
            Marshal.FreeHGlobal(parameters);
        }
    }

    private static void Check(int hr) => Marshal.ThrowExceptionForHR(hr);

    [DllImport("Mmdevapi.dll", CharSet = CharSet.Unicode)]
    private static extern int ActivateAudioInterfaceAsync(string path, ref Guid iid, ref BlobVariant parameters,
        IntPtr handler, out ActivationOperation operation);

    [StructLayout(LayoutKind.Explicit, Size = 24)]
    private struct BlobVariant
    {
        [FieldOffset(0)] public ushort Type;
        [FieldOffset(8)] public int Length;
        [FieldOffset(16)] public IntPtr Pointer;
    }

    [StructLayout(LayoutKind.Sequential, Pack = 2)]
    internal struct WaveFormat
    {
        public ushort Tag, Channels;
        public uint Rate, Average;
        public ushort Alignment, Bits, Extra;
    }

    [Guid("41D949AB-9862-444A-80F6-C261334DA5EB"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    [ComVisible(true)]
    public interface CompletionHandler
    {
        [PreserveSig] int ActivateCompleted(ActivationOperation operation);
    }

    [Guid("94EA2B94-E9CC-49E0-C0FF-EE64CA8F5B90"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    [ComVisible(true)]
    public interface AgileObject { }

    [ComVisible(true), ClassInterface(ClassInterfaceType.None)]
    public sealed class Activation : CompletionHandler, AgileObject
    {
        internal TaskCompletionSource<AudioClient> Result { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

        public int ActivateCompleted(ActivationOperation operation)
        {
            try
            {
                Check(operation.GetActivateResult(out int result, out var value));
                Check(result);
                Result.TrySetResult((AudioClient)value);
            }
            catch (Exception ex) { Result.TrySetException(ex); }
            return 0;
        }
    }

    [ComImport, Guid("72A22D78-CDE4-431D-B8CC-843A71199B6D"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface ActivationOperation
    {
        [PreserveSig] int GetActivateResult(out int result, [MarshalAs(UnmanagedType.IUnknown)] out object value);
    }

    [ComImport, Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface AudioClient
    {
        [PreserveSig] int Initialize(int share, uint flags, long buffer, long period, ref WaveFormat format, IntPtr session);
        [PreserveSig] int GetBufferSize(out uint frames);
        [PreserveSig] int GetStreamLatency(out long latency);
        [PreserveSig] int GetCurrentPadding(out uint frames);
        [PreserveSig] int IsFormatSupported(int share, IntPtr format, out IntPtr nearest);
        [PreserveSig] int GetMixFormat(out IntPtr format);
        [PreserveSig] int GetDevicePeriod(out long normal, out long minimum);
        [PreserveSig] int Start();
        [PreserveSig] int Stop();
        [PreserveSig] int Reset();
        [PreserveSig] int SetEventHandle(IntPtr signal);
        [PreserveSig] int GetService(ref Guid iid, [MarshalAs(UnmanagedType.IUnknown)] out object value);
    }

    [ComImport, Guid("C8ADBD64-E71E-48A0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface CaptureClient
    {
        [PreserveSig] int GetBuffer(out IntPtr data, out uint frames, out uint flags, out ulong position, out ulong time);
        [PreserveSig] int ReleaseBuffer(uint frames);
        [PreserveSig] int GetNextPacketSize(out uint frames);
    }
}
