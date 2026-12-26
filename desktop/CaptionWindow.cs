using System;
using System.Diagnostics;
using System.Globalization;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Threading;
using Screen = System.Windows.Forms.Screen;

namespace LiveSubtitles;

internal sealed class CaptionWindow : Window
{
    private readonly CaptionText caption = new();
    private readonly DispatcherTimer timer = new() { Interval = TimeSpan.FromSeconds(7) };
    private IntPtr handle;

    public CaptionWindow()
    {
        WindowStyle = WindowStyle.None;
        ResizeMode = ResizeMode.NoResize;
        AllowsTransparency = true;
        Background = Brushes.Transparent;
        ShowInTaskbar = false;
        ShowActivated = false;
        Topmost = true;
        IsHitTestVisible = false;
        Width = 800;
        Height = 140;
        Content = caption;
        SourceInitialized += (_, _) =>
        {
            handle = new WindowInteropHelper(this).Handle;
            SetWindowLong(handle, -20, GetWindowLong(handle, -20) | 0x20 | 0x80 | 0x08000000);
        };
        timer.Tick += (_, _) => Clear();
    }

    public void Display(string text, int size, int pid)
    {
        caption.Text = text;
        caption.Size = size;
        caption.InvalidateVisual();
        if (!IsVisible) Show();
        var screen = Screen.FromHandle(GetForegroundWindow());
        try
        {
            using var process = Process.GetProcessById(pid);
            if (process.MainWindowHandle != IntPtr.Zero) screen = Screen.FromHandle(process.MainWindowHandle);
        }
        catch (ArgumentException) { }
        var area = screen.WorkingArea;
        int windowWidth = (int)(area.Width * .8);
        int windowHeight = Math.Min(200, area.Height / 4);
        SetWindowPos(handle, new IntPtr(-1), area.Left + (area.Width - windowWidth) / 2,
            area.Bottom - windowHeight - area.Height / 14, windowWidth, windowHeight, 0x10);
        timer.Stop();
        timer.Start();
    }

    public void Clear()
    {
        timer.Stop();
        caption.Text = "";
        Hide();
    }

    [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll", EntryPoint = "GetWindowLongW")] private static extern int GetWindowLong(IntPtr hwnd, int index);
    [DllImport("user32.dll", EntryPoint = "SetWindowLongW")] private static extern int SetWindowLong(IntPtr hwnd, int index, int value);
    [DllImport("user32.dll")] private static extern bool SetWindowPos(IntPtr hwnd, IntPtr after, int x, int y, int w, int h, uint flags);
}

internal sealed class CaptionText : FrameworkElement
{
    public string Text { get; set; } = "";
    public int Size { get; set; } = 32;

    protected override void OnRender(DrawingContext context)
    {
        if (string.IsNullOrWhiteSpace(Text) || ActualWidth < 24) return;
        var formatted = new FormattedText(Text, CultureInfo.CurrentCulture, FlowDirection.LeftToRight,
            new Typeface(new FontFamily("Segoe UI"), FontStyles.Normal, FontWeights.SemiBold, FontStretches.Normal),
            Math.Clamp(Size, 18, 54), Brushes.White, VisualTreeHelper.GetDpi(this).PixelsPerDip)
        {
            MaxTextWidth = ActualWidth - 20,
            MaxLineCount = 3,
            TextAlignment = TextAlignment.Center,
            Trimming = TextTrimming.WordEllipsis,
        };
        var geometry = formatted.BuildGeometry(new Point(10, Math.Max(4, ActualHeight - formatted.Height - 9)));
        var outline = new Pen(Brushes.Black, Math.Max(3, Size / 8.0)) { LineJoin = PenLineJoin.Round };
        context.DrawGeometry(null, outline, geometry);
        context.DrawGeometry(Brushes.White, null, geometry);
    }
}
