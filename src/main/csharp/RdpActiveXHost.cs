using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using System.Runtime.InteropServices;
using System.Drawing;

sealed class RdpConfiguration
{
    public string Server;
    public string UserName;
    public string Password;
    public string Name;
    public int Port;
    public int Width;
    public int Height;
    public int DesktopWidth;
    public int DesktopHeight;
    public int ColorDepth;
    public uint DesktopScale;
    public bool SmartSizing;
    public uint AudioMode;
    public bool RedirectMicrophone;
    public bool RedirectClipboard;
    public bool RedirectPrinters;
    public bool RedirectDrives;
    public bool RedirectSmartCards;
    public bool BitmapCache;
    public string OriginalServer;

    public static RdpConfiguration ReadFromStandardInput()
    {
        return new RdpConfiguration
        {
            Server = ReadValue(),
            UserName = ReadValue(),
            Password = ReadValue(),
            Name = ReadValue(),
            Port = Int32.Parse(ReadValue()),
            Width = Int32.Parse(ReadValue()),
            Height = Int32.Parse(ReadValue()),
            DesktopWidth = Int32.Parse(ReadValue()),
            DesktopHeight = Int32.Parse(ReadValue()),
            ColorDepth = Int32.Parse(ReadValue()),
            DesktopScale = UInt32.Parse(ReadValue()),
            SmartSizing = Boolean.Parse(ReadValue()),
            AudioMode = UInt32.Parse(ReadValue()),
            RedirectMicrophone = Boolean.Parse(ReadValue()),
            RedirectClipboard = Boolean.Parse(ReadValue()),
            RedirectPrinters = Boolean.Parse(ReadValue()),
            RedirectDrives = Boolean.Parse(ReadValue()),
            RedirectSmartCards = Boolean.Parse(ReadValue()),
            BitmapCache = Boolean.Parse(ReadValue()),
            OriginalServer = ReadValue()
        };
    }

    static string ReadValue()
    {
        var value = Console.ReadLine();
        if (value == null)
        {
            throw new EndOfStreamException("The RDP host configuration is incomplete.");
        }
        return Encoding.UTF8.GetString(Convert.FromBase64String(value));
    }
}

[ComImport]
[Guid("336D5562-EFA8-482E-8CB3-C5C0FC7A7DB6")]
[InterfaceType(ComInterfaceType.InterfaceIsIDispatch)]
interface IMsTscAxEventsSink
{
    [DispId(1)]
    void OnConnecting();

    [DispId(2)]
    void OnConnected();

    [DispId(3)]
    void OnLoginComplete();

    [DispId(4)]
    void OnDisconnected(int disconnectReason);

    [DispId(8)]
    void OnRequestGoFullScreen();

    [DispId(9)]
    void OnRequestLeaveFullScreen();

    [DispId(10)]
    void OnFatalError(int errorCode);

    [DispId(11)]
    void OnWarning(int warningCode);

    [DispId(12)]
    void OnRemoteDesktopSizeChange(int width, int height);

    [DispId(14)]
    void OnRequestContainerMinimize();

    [DispId(22)]
    void OnLogonError(int errorCode);

    [DispId(32)]
    void OnNetworkStatusChanged(uint qualityLevel, int bandwidth, int rtt);
}

sealed class RdpEventSink : IMsTscAxEventsSink
{
    readonly Action<int> disconnected;
    readonly Action loginComplete;
    readonly Action<int> fatalError;
    readonly Action<int> logonError;
    readonly Action<bool> requestFullScreen;
    readonly Action minimize;

    public Size RemoteDesktopSize { get; private set; }
    public uint NetworkQuality { get; private set; }
    public int? Bandwidth { get; private set; }
    public int? RoundTripTime { get; private set; }

    public RdpEventSink(
        Action loginComplete,
        Action<int> disconnected,
        Action<int> fatalError,
        Action<int> logonError,
        Action<bool> requestFullScreen,
        Action minimize
    )
    {
        this.loginComplete = loginComplete;
        this.disconnected = disconnected;
        this.fatalError = fatalError;
        this.logonError = logonError;
        this.requestFullScreen = requestFullScreen;
        this.minimize = minimize;
    }

    public void OnConnecting()
    {
        RemoteDesktopSize = Size.Empty;
        NetworkQuality = 0;
        Bandwidth = null;
        RoundTripTime = null;
        RdpActiveXHost.WriteLine("STATE\tEVENT CONNECTING");
    }

    public void OnConnected()
    {
        RdpActiveXHost.WriteLine("STATE\tEVENT CONNECTED");
    }

    public void OnLoginComplete()
    {
        RdpActiveXHost.WriteLine("STATE\tEVENT LOGIN_COMPLETE");
        loginComplete();
    }

    public void OnDisconnected(int disconnectReason)
    {
        disconnected(disconnectReason);
    }

    public void OnRequestGoFullScreen()
    {
        requestFullScreen(true);
    }

    public void OnRequestLeaveFullScreen()
    {
        requestFullScreen(false);
    }

    public void OnRequestContainerMinimize()
    {
        minimize();
    }

    public void OnFatalError(int errorCode)
    {
        RdpActiveXHost.WriteLine("STATE\tEVENT FATAL_ERROR code=" + errorCode);
        fatalError(errorCode);
    }

    public void OnWarning(int warningCode)
    {
        RdpActiveXHost.WriteLine("STATE\tEVENT WARNING code=" + warningCode);
    }

    public void OnRemoteDesktopSizeChange(int width, int height)
    {
        if (width > 0 && height > 0)
        {
            RemoteDesktopSize = new Size(width, height);
        }
    }

    public void OnNetworkStatusChanged(uint qualityLevel, int bandwidth, int rtt)
    {
        NetworkQuality = qualityLevel;
        Bandwidth = bandwidth > 0 ? (int?)bandwidth : null;
        RoundTripTime = rtt > 0 || (rtt == 0 && (qualityLevel > 0 || bandwidth > 0)) ? (int?)rtt : null;
    }

    public void OnLogonError(int errorCode)
    {
        RdpActiveXHost.WriteLine(
            "STATE\tEVENT LOGON_ERROR code=" + errorCode +
            " meaning=" + DescribeLogonError(errorCode)
        );
        logonError(errorCode);
    }

    public static string DescribeLogonError(int errorCode)
    {
        switch (errorCode)
        {
            case 0:
                return "BAD_PASSWORD";
            case 1:
                return "PASSWORD_UPDATE_REQUIRED";
            case 2:
                return "OTHER";
            case 3:
                return "WARNING";
            case -1:
                return "ACCESS_DENIED";
            case unchecked((int)0xC000006D):
                return "STATUS_LOGON_FAILURE";
            case unchecked((int)0xC000006E):
                return "STATUS_ACCOUNT_RESTRICTION";
            case unchecked((int)0xC0000224):
                return "STATUS_PASSWORD_MUST_CHANGE";
            default:
                return "UNKNOWN";
        }
    }
}

sealed class RdpAxHost : AxHost
{
    // MsRdpClient11NotSafeForScripting, registered as RDP client version 12.
    // This desktop-container class supports programmatic credential injection.
    const string ClassId = "1DF7C823-B2D4-4B54-975A-F2AC5D7CF8B8";

    ConnectionPointCookie eventCookie;
    RdpEventSink eventSink;
    public Action LoginComplete;
    public Action<int> Disconnected;
    public Action<int> FatalError;
    public Action<int> LogonError;
    public Action<bool> RequestFullScreen;
    public Action RequestMinimize;

    public RdpAxHost() : base(ClassId)
    {
    }

    public dynamic Client
    {
        get { return GetOcx(); }
    }

    public RdpEventSink SessionEvents
    {
        get { return eventSink; }
    }

    public void EnsureEventSink()
    {
        if (eventCookie == null)
        {
            CreateSink();
        }
    }

    protected override void CreateSink()
    {
        if (eventCookie != null)
        {
            return;
        }
        base.CreateSink();
        eventSink = new RdpEventSink(
            delegate
            {
                if (LoginComplete != null)
                {
                    LoginComplete();
                }
            },
            delegate(int reason)
            {
                if (Disconnected != null)
                {
                    Disconnected(reason);
                }
                else
                {
                    RdpActiveXHost.WriteLine(
                        "STATE\tEVENT DISCONNECTED reason=" + reason
                    );
                }
            },
            delegate(int errorCode)
            {
                if (FatalError != null)
                {
                    FatalError(errorCode);
                }
            },
            delegate(int errorCode)
            {
                if (LogonError != null)
                {
                    LogonError(errorCode);
                }
            },
            delegate(bool enabled)
            {
                if (RequestFullScreen != null)
                {
                    RequestFullScreen(enabled);
                }
            },
            delegate
            {
                if (RequestMinimize != null)
                {
                    RequestMinimize();
                }
            }
        );
        eventCookie = new ConnectionPointCookie(
            GetOcx(),
            eventSink,
            typeof(IMsTscAxEventsSink)
        );
        RdpActiveXHost.WriteLine("STATE\tEVENT_SINK_ATTACHED");
    }

    protected override void DetachSink()
    {
        if (eventCookie != null)
        {
            eventCookie.Disconnect();
            eventCookie = null;
            RdpActiveXHost.WriteLine("STATE\tEVENT_SINK_DETACHED");
        }
        eventSink = null;
        base.DetachSink();
    }
}
static class RdpComInterop
{
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int PutStringDelegate(
        IntPtr instance,
        [MarshalAs(UnmanagedType.BStr)] string value
    );

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int PutVariantBoolDelegate(IntPtr instance, short value);

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int GetVariantBoolDelegate(IntPtr instance, out short value);

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int PutExtendedPropertyDelegate(
        IntPtr instance,
        [MarshalAs(UnmanagedType.BStr)] string propertyName,
        IntPtr value
    );

    public static void SetClearTextPassword(object client, string password)
    {
        SetStringProperty(client, "C1E6743A-41C1-4A74-832A-0DD06C1C7A0E", 3, password);
    }

    public static void SetConnectionBarText(object client, string text)
    {
        // IMsRdpClientNonScriptable3::put_ConnectionBarText.
        SetStringProperty(client, "B3378D90-0728-45C7-8ED7-B6159FB92219", 35, text);
    }

    static void SetStringProperty(object client, string interfaceIdText, int slot, string value)
    {
        var interfaceId = new Guid(interfaceIdText);
        var unknown = Marshal.GetIUnknownForObject(client);
        IntPtr nonScriptable = IntPtr.Zero;
        try
        {
            Marshal.ThrowExceptionForHR(
                Marshal.QueryInterface(unknown, ref interfaceId, out nonScriptable)
            );
            var vtable = Marshal.ReadIntPtr(nonScriptable);
            var setterPointer = Marshal.ReadIntPtr(vtable, slot * IntPtr.Size);
            var setter =
                (PutStringDelegate)Marshal.GetDelegateForFunctionPointer(
                    setterPointer,
                    typeof(PutStringDelegate)
                );
            Marshal.ThrowExceptionForHR(setter(nonScriptable, value));
        }
        finally
        {
            ReleaseInterface(nonScriptable);
            Marshal.Release(unknown);
        }
    }

    public static void SetBooleanProperty(
        object client,
        string interfaceIdText,
        int setterVtableSlot,
        int getterVtableSlot,
        bool value,
        string propertyName
    )
    {
        var interfaceId = new Guid(interfaceIdText);
        var unknown = Marshal.GetIUnknownForObject(client);
        IntPtr targetInterface = IntPtr.Zero;
        try
        {
            Marshal.ThrowExceptionForHR(
                Marshal.QueryInterface(unknown, ref interfaceId, out targetInterface)
            );
            var vtable = Marshal.ReadIntPtr(targetInterface);
            var setterPointer = Marshal.ReadIntPtr(
                vtable,
                setterVtableSlot * IntPtr.Size
            );
            var setter = (PutVariantBoolDelegate)
                Marshal.GetDelegateForFunctionPointer(
                    setterPointer,
                    typeof(PutVariantBoolDelegate)
                );
            Marshal.ThrowExceptionForHR(
                setter(targetInterface, value ? (short)-1 : (short)0)
            );

            var getterPointer = Marshal.ReadIntPtr(
                vtable,
                getterVtableSlot * IntPtr.Size
            );
            var getter = (GetVariantBoolDelegate)
                Marshal.GetDelegateForFunctionPointer(
                    getterPointer,
                    typeof(GetVariantBoolDelegate)
                );
            short actualValue;
            Marshal.ThrowExceptionForHR(
                getter(targetInterface, out actualValue)
            );
            RdpActiveXHost.WriteLine(
                "STATE\tCREDENTIAL_POLICY " + propertyName + "=" +
                (actualValue != 0)
            );
        }
        finally
        {
            ReleaseInterface(targetInterface);
            Marshal.Release(unknown);
        }
    }

    public static void SetExtendedUnsignedProperty(
        object client,
        string propertyName,
        uint value
    )
    {
        var interfaceId = new Guid("302D8188-0052-4807-806A-362B628F9AC5");
        var unknown = Marshal.GetIUnknownForObject(client);
        IntPtr extendedSettings = IntPtr.Zero;
        IntPtr variant = IntPtr.Zero;
        try
        {
            Marshal.ThrowExceptionForHR(
                Marshal.QueryInterface(unknown, ref interfaceId, out extendedSettings)
            );
            var vtable = Marshal.ReadIntPtr(extendedSettings);
            var setterPointer = Marshal.ReadIntPtr(vtable, 3 * IntPtr.Size);
            var setter = (PutExtendedPropertyDelegate)
                Marshal.GetDelegateForFunctionPointer(
                    setterPointer,
                    typeof(PutExtendedPropertyDelegate)
                );
            variant = Marshal.AllocCoTaskMem(8 + 2 * IntPtr.Size);
            Marshal.GetNativeVariantForObject(value, variant);
            Marshal.ThrowExceptionForHR(
                setter(extendedSettings, propertyName, variant)
            );
        }
        finally
        {
            if (variant != IntPtr.Zero)
            {
                VariantClear(variant);
                Marshal.FreeCoTaskMem(variant);
            }
            ReleaseInterface(extendedSettings);
            Marshal.Release(unknown);
        }
    }
    static void ReleaseInterface(IntPtr instance)
    {
        if (instance != IntPtr.Zero)
        {
            Marshal.Release(instance);
        }
    }

    [DllImport("oleaut32.dll")]
    static extern int VariantClear(IntPtr variant);
}

sealed class RdpDisplayController : IDisposable
{
    const int MinimumDimension = 200;
    const int MaximumDimension = 8192;
    const int ResizeDelayMilliseconds = 300;

    readonly Form form;
    readonly Control activeXHost;
    readonly dynamic client;
    readonly System.Windows.Forms.Timer resizeTimer;
    readonly Size fixedSessionSize;
    readonly uint fixedDesktopScale;
    Size pendingSize;
    Size lastSessionSize;
    bool connectStarted;
    bool loginComplete;
    bool disposed;

    public uint? RequestedDesktopScale { get; private set; }

    public RdpDisplayController(Form form, Control activeXHost, object client, RdpConfiguration configuration)
    {
        this.form = form;
        this.activeXHost = activeXHost;
        this.client = client;
        pendingSize = NormalizeSize(configuration.Width, configuration.Height);
        fixedSessionSize = new Size(configuration.DesktopWidth, configuration.DesktopHeight);
        fixedDesktopScale = configuration.DesktopScale;
        resizeTimer = new System.Windows.Forms.Timer
        {
            Interval = ResizeDelayMilliseconds
        };
        resizeTimer.Tick += HandleResizeTimer;
    }

    public void ResizeViewport(int width, int height)
    {
        if (disposed)
        {
            return;
        }

        pendingSize = NormalizeSize(width, height);
        ResizeControls(pendingSize);

        if (connectStarted && fixedSessionSize.IsEmpty)
        {
            ScheduleSessionResize(
                loginComplete ? "viewport_changed" : "login_incomplete"
            );
        }
    }

    public void OnConnectStarted()
    {
        var sessionSize = fixedSessionSize.IsEmpty ? pendingSize : fixedSessionSize;
        ConfigureInitialSession(sessionSize);
        connectStarted = true;
        RdpActiveXHost.WriteLine(
            "STATE\tDISPLAY_CONNECT_STARTED size=" + sessionSize.Width + "x" +
            sessionSize.Height + " fixed=" + !fixedSessionSize.IsEmpty
        );
    }

    public void OnLoginComplete()
    {
        loginComplete = true;
        if (fixedSessionSize.IsEmpty)
        {
            ScheduleSessionResize("login_complete");
        }
    }

    void ConfigureInitialSession(Size size)
    {
        client.DesktopWidth = size.Width;
        client.DesktopHeight = size.Height;
        ApplyDisplayScale(size);
        RdpActiveXHost.WriteLine(
            "STATE\tRESIZED_BEFORE_CONNECT size=" + size.Width + "x" +
            size.Height + " host=" + activeXHost.ClientSize.Width + "x" +
            activeXHost.ClientSize.Height
        );
    }

    void ResizeControls(Size size)
    {
        activeXHost.Dock = DockStyle.None;
        activeXHost.SetBounds(0, 0, size.Width, size.Height);
        activeXHost.Dock = DockStyle.Fill;
        form.PerformLayout();
    }

    void ScheduleSessionResize(string reason)
    {
        resizeTimer.Stop();
        if (!loginComplete)
        {
            RdpActiveXHost.WriteLine(
                "STATE\tSESSION_RESIZE_DEFERRED reason=" + reason +
                " size=" + pendingSize.Width + "x" + pendingSize.Height
            );
            return;
        }

        resizeTimer.Start();
        RdpActiveXHost.WriteLine(
            "STATE\tSESSION_RESIZE_SCHEDULED reason=" + reason +
            " size=" + pendingSize.Width + "x" + pendingSize.Height +
            " delayMs=" + ResizeDelayMilliseconds
        );
    }

    void HandleResizeTimer(object sender, EventArgs e)
    {
        resizeTimer.Stop();
        if (disposed || !loginComplete || pendingSize.IsEmpty)
        {
            return;
        }
        if (pendingSize == lastSessionSize)
        {
            RdpActiveXHost.WriteLine(
                "STATE\tSESSION_RESIZE_SKIPPED reason=unchanged size=" +
                pendingSize.Width + "x" + pendingSize.Height
            );
            return;
        }

        ApplySessionResize(pendingSize);
    }

    void ApplySessionResize(Size size)
    {
        var settings = ReadDisplaySettings(size);
        try
        {
            client.UpdateSessionDisplaySettings(
                size.Width,
                size.Height,
                settings.PhysicalWidth,
                settings.PhysicalHeight,
                0,
                settings.DesktopScale,
                settings.DeviceScale
            );
            RequestedDesktopScale = settings.DesktopScale;
            lastSessionSize = size;
            RdpActiveXHost.WriteLine(
                "STATE\tSESSION_RESIZED size=" + size.Width + "x" +
                size.Height + " dpi=" + settings.Dpi +
                " scale=" + settings.DesktopScale
            );
        }
        catch (Exception updateError)
        {
            try
            {
                var status = client.Reconnect(size.Width, size.Height);
                lastSessionSize = size;
                RdpActiveXHost.WriteLine(
                    "STATE\tSESSION_RECONNECTED size=" + size.Width + "x" +
                    size.Height + " status=" + status
                );
            }
            catch (Exception reconnectError)
            {
                RdpActiveXHost.WriteLine(
                    "STATE\tSESSION_RESIZE_FAILED update=" +
                    Sanitize(updateError.Message) + " reconnect=" +
                    Sanitize(reconnectError.Message)
                );
            }
        }
    }

    void ApplyDisplayScale(Size size)
    {
        var settings = ReadDisplaySettings(size);
        try
        {
            RdpComInterop.SetExtendedUnsignedProperty(
                client,
                "DesktopScaleFactor",
                settings.DesktopScale
            );
            RequestedDesktopScale = settings.DesktopScale;
            RdpComInterop.SetExtendedUnsignedProperty(
                client,
                "DeviceScaleFactor",
                settings.DeviceScale
            );
            RdpActiveXHost.WriteLine(
                "STATE\tINITIAL_DISPLAY_SETTINGS size=" + size.Width + "x" +
                size.Height + " physicalMm=" + settings.PhysicalWidth + "x" +
                settings.PhysicalHeight + " dpi=" + settings.Dpi +
                " desktopScale=" + settings.DesktopScale +
                " deviceScale=" + settings.DeviceScale
            );
        }
        catch (Exception exception)
        {
            RdpActiveXHost.WriteLine(
                "STATE\tINITIAL_DISPLAY_SETTINGS_FAILED " +
                Sanitize(exception.Message)
            );
        }
    }

    DisplaySettings ReadDisplaySettings(Size size)
    {
        var dpi = Math.Max(96, (int)GetDpiForWindow(form.Handle));
        var desktopScale = fixedDesktopScale != 0
            ? fixedDesktopScale
            : (uint)Math.Max(100, Math.Min(500, dpi * 100 / 96));
        return new DisplaySettings
        {
            Dpi = dpi,
            PhysicalWidth =
                Math.Max(1, (int)Math.Round(size.Width * 25.4 / dpi)),
            PhysicalHeight =
                Math.Max(1, (int)Math.Round(size.Height * 25.4 / dpi)),
            DesktopScale = desktopScale,
            DeviceScale = desktopScale <= 125
                ? 100U
                : desktopScale <= 150 ? 140U : 180U
        };
    }

    static Size NormalizeSize(int width, int height)
    {
        return new Size(
            Math.Max(MinimumDimension, Math.Min(MaximumDimension, width)),
            Math.Max(MinimumDimension, Math.Min(MaximumDimension, height))
        );
    }

    static string Sanitize(string value)
    {
        return (value ?? String.Empty)
            .Replace('\r', ' ')
            .Replace('\n', ' ')
            .Replace('\t', ' ');
    }

    public void Dispose()
    {
        if (disposed)
        {
            return;
        }
        disposed = true;
        resizeTimer.Stop();
        resizeTimer.Tick -= HandleResizeTimer;
        resizeTimer.Dispose();
        RdpActiveXHost.WriteLine("STATE\tDISPLAY_CONTROLLER_RELEASED");
    }

    struct DisplaySettings
    {
        public int Dpi;
        public int PhysicalWidth;
        public int PhysicalHeight;
        public uint DesktopScale;
        public uint DeviceScale;
    }

    [DllImport("user32.dll")]
    static extern uint GetDpiForWindow(IntPtr window);
}

static class RdpIdentityConfigurator
{
    public static void Configure(
        dynamic client,
        string server,
        string configuredUserName,
        bool allowNetBiosLookup
    )
    {
        var separator = configuredUserName.IndexOf('\\');
        if (separator > 0)
        {
            client.Domain = configuredUserName.Substring(0, separator);
            client.UserName = configuredUserName.Substring(separator + 1);
            RdpActiveXHost.WriteLine(
                "STATE\tIDENTITY_CONFIGURED mode=explicitDomain"
            );
            return;
        }

        if (configuredUserName.IndexOf('@') > 0)
        {
            client.Domain = String.Empty;
            client.UserName = configuredUserName;
            RdpActiveXHost.WriteLine(
                "STATE\tIDENTITY_CONFIGURED mode=upn"
            );
            return;
        }

        var targetComputerName = ResolveTargetComputerName(server, allowNetBiosLookup);
        client.Domain = targetComputerName;
        client.UserName = configuredUserName;
        RdpActiveXHost.WriteLine(
            String.IsNullOrEmpty(targetComputerName)
                ? "STATE\tIDENTITY_CONFIGURED mode=bare resolution=unavailable"
                : "STATE\tIDENTITY_CONFIGURED mode=resolvedTarget target=" +
                    targetComputerName
        );
    }

    static string ResolveTargetComputerName(string server, bool allowNetBiosLookup)
    {
        var normalizedServer = server.Trim().Trim('[', ']');
        IPAddress address;
        if (!IPAddress.TryParse(normalizedServer, out address))
        {
            var separator = normalizedServer.IndexOf('.');
            var computerName = separator > 0
                ? normalizedServer.Substring(0, separator)
                : normalizedServer;
            return IsValidComputerName(computerName)
                ? computerName.ToUpperInvariant()
                : String.Empty;
        }

        if (!allowNetBiosLookup || address.AddressFamily !=
            System.Net.Sockets.AddressFamily.InterNetwork)
        {
            return String.Empty;
        }
        return ResolveNetBiosComputerName(normalizedServer);
    }

    static string ResolveNetBiosComputerName(string ipv4Address)
    {
        try
        {
            var startInfo = new ProcessStartInfo
            {
                FileName = Path.Combine(
                    Environment.SystemDirectory,
                    "nbtstat.exe"
                ),
                Arguments = "-A " + ipv4Address,
                UseShellExecute = false,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true
            };
            using (var process = Process.Start(startInfo))
            {
                if (process == null)
                {
                    return String.Empty;
                }
                if (!process.WaitForExit(2500))
                {
                    process.Kill();
                    return String.Empty;
                }

                var output = process.StandardOutput.ReadToEnd();
                var lines = output.Split(
                    new[] { '\r', '\n' },
                    StringSplitOptions.RemoveEmptyEntries
                );
                var computerName = FindNetBiosName(lines, "<20>");
                if (String.IsNullOrEmpty(computerName))
                {
                    computerName = FindNetBiosName(lines, "<00>");
                }
                return String.IsNullOrEmpty(computerName)
                    ? String.Empty
                    : computerName.ToUpperInvariant();
            }
        }
        catch
        {
            // NetBIOS can be unavailable. The RDP server then resolves a bare
            // user name according to its own account policy.
            return String.Empty;
        }
    }

    static string FindNetBiosName(string[] lines, string suffix)
    {
        foreach (var line in lines)
        {
            var suffixIndex = line.IndexOf(
                suffix,
                StringComparison.OrdinalIgnoreCase
            );
            if (suffixIndex <= 0)
            {
                continue;
            }

            var computerName = line.Substring(0, suffixIndex).Trim();
            if (IsValidComputerName(computerName))
            {
                return computerName;
            }
        }
        return String.Empty;
    }

    static bool IsValidComputerName(string value)
    {
        if (String.IsNullOrWhiteSpace(value) || value.Length > 63)
        {
            return false;
        }
        foreach (var character in value)
        {
            if (!Char.IsLetterOrDigit(character) && character != '-')
            {
                return false;
            }
        }
        return true;
    }
}

static class RdpFailureMessages
{
    public static bool IsLogonStatusOnly(int errorCode)
    {
        switch (errorCode)
        {
            case 3:
            case -2:
            case -3:
            case -4:
            case -5:
            case -6:
            case -7:
                return true;
            default:
                return false;
        }
    }

    public static string DescribeLogonFailure(int errorCode)
    {
        switch (errorCode)
        {
            case 0:
            case unchecked((int)0xC000006D):
                return "The user name or password is incorrect.";
            case 1:
            case unchecked((int)0xC0000224):
                return "The password has expired and must be changed before signing in.";
            case -1:
                return "Access was denied for this user account.";
            case unchecked((int)0xC000006E):
                return "This user account is restricted from signing in.";
            default:
                return "Remote Desktop login failed (" +
                    RdpEventSink.DescribeLogonError(errorCode) +
                    ", code " + errorCode + ").";
        }
    }

    public static string DescribeDisconnectReason(int disconnectReason)
    {
        switch (disconnectReason)
        {
            case 3:
                return "The remote computer ended the connection.";
            case 260:
            case 1288:
                return "The remote computer name could not be resolved.";
            case 264:
                return "The connection timed out.";
            case 772:
            case 2308:
                return "The network connection was closed.";
            case 2052:
                return "The remote computer address is invalid.";
            case 2055:
            case 7943:
                return "The user name or password is incorrect.";
            case 2567:
                return "The specified user account does not exist.";
            case 2823:
                return "The user account is disabled.";
            case 3079:
                return "The user account is restricted from signing in.";
            case 3335:
                return "The user account is locked.";
            case 3591:
                return "The user account has expired.";
            case 3847:
                return "The password has expired.";
            case 4615:
                return "The password must be changed before signing in.";
            case 5639:
            case 5895:
                return "The credential delegation policy blocked this connection.";
            case 6151:
                return "No authentication authority could be contacted.";
            case 6919:
                return "The remote computer certificate has expired.";
            default:
                return "The Remote Desktop connection ended unexpectedly.";
        }
    }

    public static bool IsAuthenticationFailure(int disconnectReason)
    {
        switch (disconnectReason)
        {
            case 2055:
            case 2567:
            case 2823:
            case 3079:
            case 3335:
            case 3591:
            case 3847:
            case 4615:
            case 5639:
            case 5895:
            case 6151:
            case 7943:
            case 8455:
                return true;
            default:
                return false;
        }
    }
}

sealed class RdpConnectionInfo : Form
{
    const string Unavailable = "-";
    readonly Label desktop;
    readonly Label desktopScale;
    readonly Label latency;
    readonly Label bandwidth;
    readonly Label quality;

    public RdpConnectionInfo(string[] text, bool smartSizing)
    {
        Text = text[0];
        StartPosition = FormStartPosition.Manual;
        FormBorderStyle = FormBorderStyle.FixedToolWindow;
        ShowInTaskbar = false;
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoSize = true;
        AutoSizeMode = AutoSizeMode.GrowAndShrink;
        MinimumSize = new Size(330, 0);

        var rows = new TableLayoutPanel
        {
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            Dock = DockStyle.Fill,
            ColumnCount = 2,
            Padding = new Padding(12)
        };
        rows.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        rows.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        AddRow(rows, text[1], text[11]);
        AddRow(rows, text[2], text[12]);
        desktop = AddRow(rows, text[3], Unavailable);
        desktopScale = AddRow(rows, text[4], Unavailable);
        AddRow(rows, text[5], smartSizing ? text[9] : text[10]);
        latency = AddRow(rows, text[6], Unavailable);
        bandwidth = AddRow(rows, text[7], Unavailable);
        quality = AddRow(rows, text[8], Unavailable);
        Controls.Add(rows);
    }

    protected override void OnLoad(EventArgs e)
    {
        base.OnLoad(e);
        if (Owner == null)
        {
            return;
        }
        var workingArea = Screen.FromControl(Owner).WorkingArea;
        Location = new Point(
            Math.Max(workingArea.Left, Math.Min(Owner.Right - Width - 16, workingArea.Right - Width)),
            Math.Max(workingArea.Top, Math.Min(Owner.Top + 16, workingArea.Bottom - Height))
        );
    }

    public void UpdateValues(RdpEventSink events, uint? requestedDesktopScale)
    {
        var size = events.RemoteDesktopSize;
        desktop.Text = size.IsEmpty ? Unavailable : size.Width + " × " + size.Height;
        desktopScale.Text = requestedDesktopScale.HasValue ? requestedDesktopScale.Value + "%" : Unavailable;
        latency.Text = events.RoundTripTime.HasValue ? events.RoundTripTime.Value + " ms" : Unavailable;
        bandwidth.Text = events.Bandwidth.HasValue ? events.Bandwidth.Value.ToString("N0") + " kbit/s" : Unavailable;
        quality.Text = events.NetworkQuality >= 1 && events.NetworkQuality <= 4
            ? events.NetworkQuality + " / 4"
            : Unavailable;
    }

    static Label AddRow(TableLayoutPanel rows, string name, string value)
    {
        var row = rows.RowCount++;
        rows.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        rows.Controls.Add(new Label
        {
            Text = name,
            AutoSize = true,
            Margin = new Padding(0, 4, 18, 4)
        }, 0, row);
        var label = new Label
        {
            Text = value,
            AutoSize = true,
            MaximumSize = new Size(380, 0),
            Margin = new Padding(0, 4, 0, 4)
        };
        rows.Controls.Add(label, 1, row);
        return label;
    }
}

sealed class RdpSessionForm : Form
{
    const int GwlHwndParent = -8;
    const int GwlExStyle = -20;
    const long WsExAppWindow = 0x00040000L;
    const long WsExToolWindow = 0x00000080L;
    const uint GwOwner = 4;
    const uint SwpNoSize = 0x0001;
    const uint SwpNoMove = 0x0002;
    const uint SwpNoZOrder = 0x0004;
    const uint SwpNoActivate = 0x0010;
    const uint SwpShowWindow = 0x0040;
    const uint SwpFrameChanged = 0x0020;
    const int SwHide = 0;

    readonly RdpAxHost host;
    readonly RdpDisplayController displayController;
    readonly Icon remoteDesktopIcon;
    readonly bool smartSizing;
    RdpConnectionInfo connectionInfo;
    dynamic client;
    readonly System.Windows.Forms.Timer connectionStatusTimer;
    int connectionStatusTicks;
    int lastConnectedState = Int32.MinValue;
    bool closing;
    bool loginComplete;
    bool failureReported;
    bool resourcesReleased;
    bool overlayVisible;
    bool fullScreen;
    IntPtr embeddedExStyle;
    string publishedPresentation = "EMBEDDED";
    IntPtr overlayOwner;
    Rectangle overlayBounds = Rectangle.Empty;

    protected override bool ShowWithoutActivation
    {
        get { return !fullScreen; }
    }

    public RdpSessionForm(RdpConfiguration configuration)
    {
        smartSizing = configuration.SmartSizing;
        Text = configuration.Name + " - RDP";
        remoteDesktopIcon = System.Drawing.Icon.ExtractAssociatedIcon(
            Path.Combine(Environment.SystemDirectory, "mstsc.exe")
        );
        Icon = remoteDesktopIcon;
        FormBorderStyle = FormBorderStyle.None;
        ShowInTaskbar = false;
        StartPosition = FormStartPosition.Manual;
        Left = -32000;
        Top = -32000;
        Width = configuration.Width;
        Height = configuration.Height;

        host = new RdpAxHost { Dock = DockStyle.Fill };
        Controls.Add(host);
        Show();
        host.CreateControl();
        client = host.Client;
        displayController = new RdpDisplayController(this, host, client, configuration);
        RdpActiveXHost.WriteLine(
            "STATE\tACTIVEX_CONTROL variant=notSafeForScripting version=12"
        );

        connectionStatusTimer = new System.Windows.Forms.Timer { Interval = 1000 };
        connectionStatusTimer.Tick += delegate
        {
            connectionStatusTicks++;
            LogConnectedState(connectionStatusTicks % 5 == 0);
            UpdateConnectionInfo();
        };
        host.LoginComplete = delegate
        {
            loginComplete = true;
            displayController.OnLoginComplete();
        };
        host.Disconnected = HandleDisconnected;
        host.FatalError = HandleFatalError;
        host.LogonError = HandleLogonError;
        host.RequestFullScreen = SetFullScreen;
        host.RequestMinimize = delegate
        {
            if (fullScreen) WindowState = FormWindowState.Minimized;
        };
        host.EnsureEventSink();

        var forwarded = !String.IsNullOrEmpty(configuration.OriginalServer);
        client.Server = configuration.Server;
        RdpIdentityConfigurator.Configure(
            client,
            forwarded ? configuration.OriginalServer : configuration.Server,
            configuration.UserName,
            !forwarded
        );
        client.ColorDepth = configuration.ColorDepth;
        client.ConnectingText = "Connecting to " + configuration.Name + "...";

        var advancedSettings = client.AdvancedSettings2;
        advancedSettings.RDPPort = configuration.Port;
        if (forwarded)
        {
            advancedSettings.AuthenticationLevel = 2U;
            client.TransportSettings.GatewayUsageMethod = 0U;
        }
        advancedSettings.SmartSizing = configuration.SmartSizing;
        advancedSettings.RedirectClipboard = configuration.RedirectClipboard;
        advancedSettings.RedirectPrinters = configuration.RedirectPrinters;
        advancedSettings.RedirectDrives = configuration.RedirectDrives;
        advancedSettings.RedirectSmartCards = configuration.RedirectSmartCards;
        advancedSettings.AudioRedirectionMode = configuration.AudioMode;
        advancedSettings.AudioCaptureRedirectionMode = configuration.RedirectMicrophone;
        advancedSettings.BitmapPersistence = configuration.BitmapCache ? 1 : 0;
        advancedSettings.EnableWindowsKey = 1;
        advancedSettings.GrabFocusOnConnect = true;
        advancedSettings.ContainerHandledFullScreen = 1;
        advancedSettings.DisplayConnectionBar = true;
        RdpComInterop.SetConnectionBarText(client, configuration.Name);
        client.AdvancedSettings7.EnableCredSspSupport = true;
        client.SecuredSettings2.KeyboardHookMode = 1;
        RdpActiveXHost.WriteLine(
            "STATE\tKEYBOARD_POLICY hookMode=" +
            client.SecuredSettings2.KeyboardHookMode +
            " windowsKeyEnabled=" + advancedSettings.EnableWindowsKey
        );
        RdpActiveXHost.WriteLine(
            "STATE\tKEYBOARD_TRANSPORT mode=native_activex"
        );
        if (!String.IsNullOrEmpty(configuration.Password))
        {
            advancedSettings.ClearTextPassword = configuration.Password;
            RdpComInterop.SetClearTextPassword(client, configuration.Password);
            ConfigureCredentialPromptPolicy();
            RdpActiveXHost.WriteLine(
                "STATE\tPASSWORD_CONFIGURED channels=advancedSettings,nonScriptable"
            );
        }
        RdpActiveXHost.WriteLine(
            "STATE\tCONFIGURED passwordProvided=" +
            (!String.IsNullOrEmpty(configuration.Password)) +
            " initialSize=" + configuration.Width + "x" + configuration.Height
        );

        FormClosing += delegate(object sender, FormClosingEventArgs e)
        {
            if (fullScreen && !closing && e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                SetFullScreen(false);
                return;
            }
            closing = true;
            SetFullScreen(false);
            connectionStatusTimer.Stop();
            RdpActiveXHost.WriteLine("STATE\tCLOSE_STARTED");
            try
            {
                if (client != null && client.Connected != 0)
                {
                    client.Disconnect();
                    RdpActiveXHost.WriteLine("STATE\tRDP_DISCONNECT_CALLED");
                }
            }
            catch (Exception exception)
            {
                RdpActiveXHost.WriteLine(
                    "STATE\tRDP_DISCONNECT_SKIPPED " + exception.Message
                );
            }
        };
        FormClosed += delegate
        {
            RdpActiveXHost.WriteLine("STATE\tFORM_CLOSED");
        };
    }

    protected override void Dispose(bool disposing)
    {
        var releaseResources = disposing && !resourcesReleased;
        if (releaseResources)
        {
            resourcesReleased = true;
            CloseConnectionInfo();
            connectionStatusTimer.Stop();
            connectionStatusTimer.Dispose();
            displayController.Dispose();
            host.LoginComplete = null;
            host.Disconnected = null;
            host.FatalError = null;
            host.LogonError = null;
            host.RequestFullScreen = null;
            host.RequestMinimize = null;
            client = null;
        }
        base.Dispose(disposing);
        if (releaseResources)
        {
            if (remoteDesktopIcon != null) remoteDesktopIcon.Dispose();
            RdpActiveXHost.WriteLine("STATE\tRESOURCES_RELEASED");
        }
    }

    public void Connect()
    {
        displayController.OnConnectStarted();
        client.Connect();
        connectionStatusTicks = 0;
        LogConnectedState(true);
        connectionStatusTimer.Start();
    }

    public void FocusClient()
    {
        if (fullScreen || !overlayVisible)
        {
            return;
        }
        Activate();
        host.Select();
        host.Focus();
    }

    public void SetFullScreen(bool enabled)
    {
        if (fullScreen == enabled)
        {
            if (enabled) ActivateDesktop();
            return;
        }
        if (client == null || (enabled && (!overlayVisible || !loginComplete || closing || failureReported)))
        {
            return;
        }
        CloseConnectionInfo();
        Hide();
        if (enabled)
        {
            var screen = Screen.FromRectangle(overlayBounds).Bounds;
            embeddedExStyle = GetWindowLong(Handle, GwlExStyle);
            SetTaskbarWindow(true);
            fullScreen = true;
            WindowState = FormWindowState.Normal;
            Bounds = screen;
            Show();
            client.FullScreen = true;
            displayController.ResizeViewport(ClientSize.Width, ClientSize.Height);
            ActivateDesktop();
        }
        else
        {
            fullScreen = false;
            client.FullScreen = false;
            WindowState = FormWindowState.Normal;
            SetTaskbarWindow(false);
            // Wait for Termora to select and lay out this session before showing it.
            overlayVisible = false;
        }
        PublishPresentation();
    }

    public void ActivateDesktop()
    {
        if (!fullScreen || closing || failureReported) return;
        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
        Show();
        Activate();
        host.Select();
        host.Focus();
    }

    public void CloseSession()
    {
        closing = true;
        Close();
    }

    protected override void OnResize(EventArgs e)
    {
        base.OnResize(e);
        if (!fullScreen || displayController == null) return;
        if (WindowState != FormWindowState.Minimized)
        {
            displayController.ResizeViewport(ClientSize.Width, ClientSize.Height);
        }
        PublishPresentation();
    }

    void PublishPresentation()
    {
        if (closing) return;
        var mode = fullScreen
            ? WindowState == FormWindowState.Minimized ? "MINIMIZED" : "FULLSCREEN"
            : "EMBEDDED";
        if (mode == publishedPresentation) return;
        publishedPresentation = mode;
        RdpActiveXHost.WriteLine("PRESENTATION\t" + mode);
    }

    void SetTaskbarWindow(bool independent)
    {
        SetWindowOwner(Handle, independent ? IntPtr.Zero : overlayOwner);
        var style = independent
            ? new IntPtr((embeddedExStyle.ToInt64() | WsExAppWindow) & ~WsExToolWindow)
            : embeddedExStyle;
        SetWindowLong(Handle, GwlExStyle, style);
        if (!SetWindowPos(Handle, IntPtr.Zero, 0, 0, 0, 0,
            SwpNoSize | SwpNoMove | SwpNoZOrder | SwpNoActivate | SwpFrameChanged))
        {
            throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
        }
    }

    public void ShowConnectionInfo(string command)
    {
        if ((!overlayVisible && !fullScreen) || closing || failureReported)
        {
            return;
        }
        if (fullScreen) ActivateDesktop();
        if (connectionInfo != null && !connectionInfo.IsDisposed)
        {
            connectionInfo.Activate();
            return;
        }
        var fields = command.Split('\t');
        if (fields.Length != 13)
        {
            return;
        }
        var text = Array.ConvertAll(fields, field => Encoding.UTF8.GetString(Convert.FromBase64String(field)));
        connectionInfo = new RdpConnectionInfo(text, smartSizing);
        UpdateConnectionInfo();
        connectionInfo.Show(this);
    }

    void UpdateConnectionInfo()
    {
        if (connectionInfo != null && !connectionInfo.IsDisposed && host.SessionEvents != null)
        {
            connectionInfo.UpdateValues(host.SessionEvents, displayController.RequestedDesktopScale);
        }
    }

    void CloseConnectionInfo()
    {
        if (connectionInfo != null)
        {
            connectionInfo.Dispose();
            connectionInfo = null;
        }
    }

    public void SetOverlayOwner(long ownerHandle)
    {
        var owner = new IntPtr(ownerHandle);
        if (owner == IntPtr.Zero || owner == overlayOwner)
        {
            return;
        }

        overlayOwner = owner;
        if (fullScreen) return;
        CloseConnectionInfo();
        SetWindowOwner(Handle, owner);
        var actualOwner = GetWindow(Handle, GwOwner);
        if (actualOwner != owner)
        {
            throw new InvalidOperationException(
                "Unable to assign the Termora window as the RDP overlay owner."
            );
        }
        RdpActiveXHost.WriteLine(
            "STATE\tOVERLAY_OWNER_SET owner=" + owner.ToInt64()
        );
    }

    public void SetOverlayBounds(
        int left,
        int top,
        int width,
        int height,
        bool visible
    )
    {
        width = Math.Max(1, Math.Min(8192, width));
        height = Math.Max(1, Math.Min(8192, height));
        var bounds = new Rectangle(left, top, width, height);

        if (fullScreen)
        {
            if (visible) overlayBounds = bounds;
            return;
        }

        if (!visible)
        {
            if (overlayVisible)
            {
                CloseConnectionInfo();
                ShowWindow(Handle, SwHide);
                overlayVisible = false;
                RdpActiveXHost.WriteLine("STATE\tOVERLAY_HIDDEN");
            }
            return;
        }

        if (bounds != overlayBounds || !overlayVisible)
        {
            if (!SetWindowPos(
                Handle,
                IntPtr.Zero,
                bounds.Left,
                bounds.Top,
                bounds.Width,
                bounds.Height,
                SwpNoZOrder | SwpNoActivate | SwpShowWindow
            ))
            {
                throw new InvalidOperationException(
                    "Unable to position the RDP overlay (Win32 error " +
                    Marshal.GetLastWin32Error() + ")."
                );
            }
            overlayBounds = bounds;
            overlayVisible = true;
            RdpActiveXHost.WriteLine(
                "STATE\tOVERLAY_BOUNDS left=" + bounds.Left +
                " top=" + bounds.Top + " size=" + bounds.Width + "x" +
                bounds.Height
            );
        }

        displayController.ResizeViewport(bounds.Width, bounds.Height);
    }

    [DllImport("user32.dll", EntryPoint = "SetWindowLongPtr", SetLastError = true)]
    static extern IntPtr SetWindowLongPtr64(
        IntPtr window,
        int index,
        IntPtr newValue
    );

    [DllImport("user32.dll", EntryPoint = "SetWindowLong", SetLastError = true)]
    static extern int SetWindowLong32(
        IntPtr window,
        int index,
        int newValue
    );

    [DllImport("user32.dll", EntryPoint = "GetWindowLongPtr", SetLastError = true)]
    static extern IntPtr GetWindowLong64(IntPtr window, int index);

    [DllImport("user32.dll", EntryPoint = "GetWindowLong", SetLastError = true)]
    static extern int GetWindowLong32(IntPtr window, int index);

    static IntPtr GetWindowLong(IntPtr window, int index)
    {
        return IntPtr.Size == 8 ? GetWindowLong64(window, index) : new IntPtr(GetWindowLong32(window, index));
    }

    static void SetWindowLong(IntPtr window, int index, IntPtr value)
    {
        if (IntPtr.Size == 8) SetWindowLongPtr64(window, index, value);
        else SetWindowLong32(window, index, value.ToInt32());
        if (GetWindowLong(window, index) != value)
            throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
    }

    [DllImport("user32.dll", SetLastError = true)]
    static extern bool SetWindowPos(
        IntPtr window,
        IntPtr insertAfter,
        int left,
        int top,
        int width,
        int height,
        uint flags
    );

    [DllImport("user32.dll")]
    static extern bool ShowWindow(IntPtr window, int command);

    [DllImport("user32.dll")]
    static extern IntPtr GetWindow(IntPtr window, uint command);

    static void SetWindowOwner(IntPtr window, IntPtr owner)
    {
        if (IntPtr.Size == 8)
        {
            SetWindowLongPtr64(window, GwlHwndParent, owner);
        }
        else
        {
            SetWindowLong32(window, GwlHwndParent, owner.ToInt32());
        }
        var error = Marshal.GetLastWin32Error();
        if (GetWindow(window, GwOwner) != owner && error != 0)
        {
            throw new InvalidOperationException(
                "Unable to set RDP overlay owner (Win32 error " + error + ")."
            );
        }
    }

    void HandleDisconnected(int disconnectReason)
    {
        connectionStatusTimer.Stop();
        var extendedReason = 0;
        var description = String.Empty;
        try
        {
            extendedReason = (int)client.ExtendedDisconnectReason;
            description = (string)client.GetErrorDescription(
                (uint)disconnectReason,
                (uint)extendedReason
            );
        }
        catch (Exception exception)
        {
            description = "description unavailable: " + exception.Message;
        }

        description = description
            .Replace('\r', ' ')
            .Replace('\n', ' ')
            .Replace('\t', ' ');
        RdpActiveXHost.WriteLine(
            "STATE\tEVENT DISCONNECTED reason=" + disconnectReason +
            " extendedReason=" + extendedReason +
            " description=" + description
        );

        if (closing)
        {
            return;
        }

        if (loginComplete && disconnectReason == 1 && extendedReason == 0)
        {
            RdpActiveXHost.WriteLine("CLOSED");
            BeginInvoke((Action)CloseSession);
            return;
        }

        var fallback =
            RdpFailureMessages.DescribeDisconnectReason(disconnectReason);
        var detail = String.IsNullOrWhiteSpace(description)
            ? fallback
            : description;
        var kind = loginComplete
            ? "DISCONNECTED"
            : RdpFailureMessages.IsAuthenticationFailure(disconnectReason)
                ? "LOGIN"
                : "CONNECTION";
        ReportFailure(
            kind,
            detail + " (error " + disconnectReason +
            (extendedReason == 0 ? ")" : ", extended " + extendedReason + ")")
        );
    }

    void HandleFatalError(int errorCode)
    {
        ReportFailure(
            "FATAL",
            "The Remote Desktop client encountered a fatal error (code " +
            errorCode + ")."
        );
    }

    void HandleLogonError(int errorCode)
    {
        if (RdpFailureMessages.IsLogonStatusOnly(errorCode))
        {
            return;
        }
        ReportFailure(
            "LOGIN",
            RdpFailureMessages.DescribeLogonFailure(errorCode)
        );
    }

    void ReportFailure(string kind, string message)
    {
        if (closing || failureReported)
        {
            return;
        }
        failureReported = true;
        SetFullScreen(false);
        CloseConnectionInfo();
        RdpActiveXHost.WriteFailure(kind, message);
    }

    void LogConnectedState(bool force)
    {
        try
        {
            var connectedState = (int)client.Connected;
            if (force || connectedState != lastConnectedState)
            {
                lastConnectedState = connectedState;
                RdpActiveXHost.WriteLine(
                    "STATE\tCONNECTION_STATUS connected=" + connectedState +
                    " elapsedSeconds=" + connectionStatusTicks
                );
            }
        }
        catch (Exception exception)
        {
            connectionStatusTimer.Stop();
            RdpActiveXHost.WriteLine(
                "STATE\tCONNECTION_STATUS_FAILED " + exception.Message
            );
        }
    }

    void ConfigureCredentialPromptPolicy()
    {
        RdpComInterop.SetBooleanProperty(
            client,
            "B3378D90-0728-45C7-8ED7-B6159FB92219",
            19,
            20,
            false,
            "PromptForCredentials"
        );
        RdpComInterop.SetBooleanProperty(
            client,
            "F50FA8AA-1C7D-4F59-B15C-A90CACAE1FCB",
            47,
            48,
            false,
            "PromptForCredsOnClient"
        );
        RdpComInterop.SetBooleanProperty(
            client,
            "4F6996D5-D7B1-412C-B0FF-063718566907",
            63,
            64,
            false,
            "AllowPromptingForCredentials"
        );
    }

}

static class RdpActiveXHost
{
    static readonly object OutputLock = new object();
    static readonly IntPtr DpiAwarenessContextPerMonitorAwareV2 = new IntPtr(-4);

    [DllImport("user32.dll")]
    static extern bool SetProcessDpiAwarenessContext(IntPtr dpiContext);

    public static void WriteLine(string line)
    {
        lock (OutputLock)
        {
            Console.WriteLine(line);
            Console.Out.Flush();
        }
    }

    static void WriteError(Exception exception)
    {
        var message = exception.GetType().FullName + ": " + exception.Message;
        WriteLine("ERROR\t" + Convert.ToBase64String(Encoding.UTF8.GetBytes(message)));
    }

    public static void WriteFailure(string kind, string message)
    {
        var encoded = Convert.ToBase64String(Encoding.UTF8.GetBytes(message));
        WriteLine("FAILURE\t" + kind + "\t" + encoded);
    }

    [STAThread]
    static int Main()
    {
        try
        {
            Console.OutputEncoding = new UTF8Encoding(false);
            var configuration = RdpConfiguration.ReadFromStandardInput();
            try
            {
                SetProcessDpiAwarenessContext(DpiAwarenessContextPerMonitorAwareV2);
            }
            catch (EntryPointNotFoundException)
            {
                // Windows versions before 10 1703 do not expose this API.
            }
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);

            using (var form = new RdpSessionForm(configuration))
            {
                var commandThread = new Thread(delegate()
                {
                    string command;
                    while ((command = Console.ReadLine()) != null)
                    {
                        if (!form.IsHandleCreated)
                        {
                            return;
                        }

                        if (String.Equals(command, "CONNECT", StringComparison.Ordinal))
                        {
                            form.BeginInvoke((Action)delegate
                            {
                                try
                                {
                                    WriteLine("STATE\tCONNECTING");
                                    form.Connect();
                                    form.FocusClient();
                                    WriteLine("STATE\tCONNECT_CALLED");
                                }
                                catch (Exception e)
                                {
                                    WriteFailure(
                                        "CONNECTION",
                                        e.GetType().FullName + ": " + e.Message
                                    );
                                    form.Close();
                                }
                            });
                        }
                        else if (String.Equals(command, "CLOSE", StringComparison.Ordinal))
                        {
                            form.BeginInvoke((Action)form.CloseSession);
                            return;
                        }
                        else if (String.Equals(command, "FULLSCREEN", StringComparison.Ordinal))
                        {
                            form.BeginInvoke((Action)delegate { form.SetFullScreen(true); });
                        }
                        else if (String.Equals(command, "ACTIVATE", StringComparison.Ordinal))
                        {
                            form.BeginInvoke((Action)form.ActivateDesktop);
                        }
                        else if (String.Equals(command, "EMBED", StringComparison.Ordinal))
                        {
                            form.BeginInvoke((Action)delegate { form.SetFullScreen(false); });
                        }
                        else if (String.Equals(command, "FOCUS", StringComparison.Ordinal))
                        {
                            form.BeginInvoke((Action)form.FocusClient);
                        }
                        else if (command.StartsWith("INFO\t", StringComparison.Ordinal))
                        {
                            var fields = command.Substring("INFO\t".Length);
                            form.BeginInvoke((Action)delegate { form.ShowConnectionInfo(fields); });
                        }
                        else if (command.StartsWith("OWNER\t", StringComparison.Ordinal))
                        {
                            long ownerHandle;
                            if (Int64.TryParse(
                                command.Substring("OWNER\t".Length),
                                out ownerHandle
                            ))
                            {
                                form.BeginInvoke((Action)delegate
                                {
                                    form.SetOverlayOwner(ownerHandle);
                                });
                            }
                        }
                        else if (command.StartsWith("BOUNDS\t", StringComparison.Ordinal))
                        {
                            var parts = command.Split('\t');
                            int left;
                            int top;
                            int width;
                            int height;
                            if (parts.Length == 6 &&
                                Int32.TryParse(parts[1], out left) &&
                                Int32.TryParse(parts[2], out top) &&
                                Int32.TryParse(parts[3], out width) &&
                                Int32.TryParse(parts[4], out height))
                            {
                                var visible = parts[5] == "1";
                                form.BeginInvoke((Action)delegate
                                {
                                    form.SetOverlayBounds(
                                        left,
                                        top,
                                        width,
                                        height,
                                        visible
                                    );
                                });
                            }
                        }
                    }
                    if (form.IsHandleCreated && !form.IsDisposed)
                    {
                        WriteLine("STATE\tCOMMAND_STREAM_CLOSED");
                        form.BeginInvoke((Action)form.CloseSession);
                    }
                });
                commandThread.IsBackground = true;
                commandThread.Name = "Termora RDP command reader";
                commandThread.Start();

                // READY is emitted from the WinForms message loop so Termora
                // cannot send owner, bounds, or connect commands before this
                // native window is ready to process them.
                form.BeginInvoke((Action)delegate
                {
                    WriteLine("READY\t" + form.Handle.ToInt64());
                });
                Application.Run(new ApplicationContext(form));
            }
            WriteLine("STATE\tHOST_EXIT");
            return 0;
        }
        catch (Exception e)
        {
            WriteError(e);
            return 1;
        }
    }
}
