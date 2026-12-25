using System.Diagnostics;
using System.Runtime.InteropServices;

namespace OmniBud.Windows;

public sealed record AudioAppInfo(int ProcessId, string ProcessName, string DisplayName);

/// <summary>
/// Per-app audio endpoint routing via Windows' undocumented IAudioPolicyConfigFactory
/// (Windows.Media.Internal.AudioPolicyConfig) — zero virtual driver beyond VB-Cable.
/// Only restores PIDs that OmniBud itself routed; never wipes unrelated user preferences.
/// </summary>
public static class AudioPolicyConfigInterop
{
    private const string RuntimeClassName = "Windows.Media.Internal.AudioPolicyConfig";

    // Known IIDs across Windows 10 20H1+ and Windows 11 builds (21H2-24H2+)
    private static readonly Guid[] CandidateFactoryIids =
    {
        Guid.Parse("ab3d4648-e242-459f-b02f-541c70306324"),
        Guid.Parse("2a59116d-6c4f-45e0-a74f-707e3fef9258")
    };

    private const int SetPersistedDefaultAudioEndpointSlot = 25;

    [DllImport("combase.dll", CharSet = CharSet.Unicode)]
    private static extern int RoGetActivationFactory(IntPtr activatableClassId, ref Guid iid, out IntPtr factory);

    [DllImport("combase.dll", CharSet = CharSet.Unicode)]
    private static extern int WindowsCreateString(string sourceString, uint length, out IntPtr hstring);

    [DllImport("combase.dll")]
    private static extern int WindowsDeleteString(IntPtr hstring);

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    private delegate int SetPersistedDefaultAudioEndpointDelegate(
        IntPtr pThis,
        uint processId,
        int flow,
        int role,
        IntPtr deviceId);

    /// <summary>
    /// Routes a running process ID's audio output to deviceId (or empty string to reset to Windows default).
    /// Returns true on success, false if this Windows build does not expose a compatible IID.
    /// </summary>
    public static bool TrySetProcessRenderEndpoint(int processId, string deviceId)
    {
        if (processId <= 0) return false;

        var succeeded = false;
        var thread = new Thread(() =>
        {
            IntPtr hstrClassId = IntPtr.Zero;
            IntPtr factoryPtr = IntPtr.Zero;
            IntPtr hstrDeviceId = IntPtr.Zero;
            try
            {
                if (WindowsCreateString(RuntimeClassName, (uint)RuntimeClassName.Length, out hstrClassId) != 0)
                    return;

                foreach (var candidate in CandidateFactoryIids)
                {
                    var iid = candidate;
                    if (RoGetActivationFactory(hstrClassId, ref iid, out factoryPtr) == 0 && factoryPtr != IntPtr.Zero)
                        break;
                    factoryPtr = IntPtr.Zero;
                }

                if (factoryPtr == IntPtr.Zero)
                    return;

                var safeDeviceId = deviceId ?? string.Empty;
                if (WindowsCreateString(safeDeviceId, (uint)safeDeviceId.Length, out hstrDeviceId) != 0)
                    return;

                var vtable = Marshal.ReadIntPtr(factoryPtr);
                var methodPtr = Marshal.ReadIntPtr(vtable, SetPersistedDefaultAudioEndpointSlot * IntPtr.Size);
                var fn = Marshal.GetDelegateForFunctionPointer<SetPersistedDefaultAudioEndpointDelegate>(methodPtr);

                // eRender = 0; apply across eConsole (0), eMultimedia (1), eCommunications (2)
                var hr0 = fn(factoryPtr, (uint)processId, 0, 0, hstrDeviceId);
                var hr1 = fn(factoryPtr, (uint)processId, 0, 1, hstrDeviceId);
                var hr2 = fn(factoryPtr, (uint)processId, 0, 2, hstrDeviceId);
                succeeded = hr0 == 0 || hr1 == 0 || hr2 == 0;
            }
            catch
            {
                succeeded = false;
            }
            finally
            {
                if (hstrDeviceId != IntPtr.Zero) WindowsDeleteString(hstrDeviceId);
                if (factoryPtr != IntPtr.Zero) Marshal.Release(factoryPtr);
                if (hstrClassId != IntPtr.Zero) WindowsDeleteString(hstrClassId);
            }
        });

        thread.SetApartmentState(ApartmentState.MTA);
        thread.Start();
        thread.Join(1500);
        return succeeded;
    }

    public static string GetFriendlyProcessName(int processId)
    {
        try
        {
            using var proc = Process.GetProcessById(processId);
            return proc.ProcessName;
        }
        catch
        {
            return $"pid-{processId}";
        }
    }
}
