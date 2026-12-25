using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;

namespace OmniBud.Windows;

/// <summary>
/// Generates crisp 32x32 dynamic system tray icons matching OmniBud's 5-pill circular logo:
/// - Idle (Laptop Speakers): monochrome OmniSlate (#586F7C)
/// - Active (TWS Streaming): exact two-tone mark (#04724D, #B8DBD9, #586F7C, #F4F4F9)
/// </summary>
public static class TrayIconRenderer
{
    private static readonly Color Emerald = Color.FromArgb(0x04, 0x72, 0x4D);
    private static readonly Color Mint = Color.FromArgb(0xB8, 0xDB, 0xD9);
    private static readonly Color Slate = Color.FromArgb(0x58, 0x6F, 0x7C);
    private static readonly Color White = Color.FromArgb(0xF4, 0xF4, 0xF9);

    [DllImport("user32.dll", CharSet = CharSet.Auto)]
    private static extern bool DestroyIcon(IntPtr handle);

    public static Icon CreateTrayIcon(bool active, int size = 32)
    {
        using var bmp = new Bitmap(size, size, System.Drawing.Imaging.PixelFormat.Format32bppArgb);
        using (var g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.Clear(Color.Transparent);

            var pad = size * 0.04f;
            var d = size - pad * 2f;
            using var circlePath = new GraphicsPath();
            circlePath.AddEllipse(pad, pad, d, d);
            g.SetClip(circlePath);

            var barWidth = size * 0.12f;
            var barPitch = size * 0.19f;
            var cx = size / 2f;
            var cy = size / 2f;
            float[] xOff = { -2f, -1f, 0f, 1f, 2f };
            float[] heights = { 0.52f, 0.80f, 0.94f, 0.80f, 0.52f };
            float[] splits = { 0.66f, 0.38f, 0.55f, 0.56f, 0.38f };

            Color[] topCols = { Emerald, Mint, Emerald, Slate, Mint };
            Color[] botCols = { Mint, Slate, Mint, White, Emerald };

            for (var i = 0; i < 5; i++)
            {
                var x = cx + xOff[i] * barPitch - barWidth / 2f;
                var h = size * heights[i];
                var y = cy - h / 2f;

                using var pill = CreateRoundedRect(x, y, barWidth, h, barWidth / 2f);
                if (!active)
                {
                    using var b = new SolidBrush(Slate);
                    g.FillPath(b, pill);
                }
                else
                {
                    g.SetClip(pill, CombineMode.Intersect);
                    using (var botBrush = new SolidBrush(botCols[i]))
                        g.FillPath(botBrush, pill);

                    var capH = Math.Max(barWidth, h * splits[i]);
                    using var topCap = CreateRoundedRect(x, y - barWidth * 0.2f, barWidth, capH + barWidth * 0.2f, barWidth / 2f);
                    using (var topBrush = new SolidBrush(topCols[i]))
                        g.FillPath(topBrush, topCap);

                    g.SetClip(circlePath);
                }
            }
        }

        var hIcon = bmp.GetHicon();
        try
        {
            using var temp = Icon.FromHandle(hIcon);
            return (Icon)temp.Clone();
        }
        finally
        {
            DestroyIcon(hIcon);
        }
    }

    private static GraphicsPath CreateRoundedRect(float x, float y, float w, float h, float r)
    {
        var path = new GraphicsPath();
        var d = Math.Min(r * 2f, Math.Min(w, h));
        path.AddArc(x, y, d, d, 180, 90);
        path.AddArc(x + w - d, y, d, d, 270, 90);
        path.AddArc(x + w - d, y + h - d, d, d, 0, 90);
        path.AddArc(x, y + h - d, d, d, 90, 90);
        path.CloseFigure();
        return path;
    }
}
