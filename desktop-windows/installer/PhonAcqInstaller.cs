using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

[assembly: AssemblyTitle("PhonAcq Setup")]
[assembly: AssemblyDescription("PhonAcq 田野语音与方言字表采录系统 安装程序")]
[assembly: AssemblyCompany("KasumiKitsune")]
[assembly: AssemblyProduct("PhonAcq")]
[assembly: AssemblyCopyright("Copyright (c) KasumiKitsune")]

namespace PhonAcqSetup
{
    internal static class NativeMethods
    {
        [DllImport("user32.dll")]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        public static extern bool ReleaseCapture();

        [DllImport("user32.dll")]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        public static extern IntPtr SendMessage(IntPtr hWnd, int msg, int wParam, int lParam);

        [DllImport("user32.dll")]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        public static extern bool SetProcessDPIAware();

        [DllImport("user32.dll")]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        public static extern bool SetProcessDpiAwarenessContext(IntPtr dpiFlag);

        [DllImport("dwmapi.dll")]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        public static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

        [DllImport("gdi32.dll")]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        public static extern IntPtr CreateRoundRectRgn(int left, int top, int right, int bottom, int widthEllipse, int heightEllipse);

        [DllImport("gdi32.dll")]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static extern bool DeleteObject(IntPtr hObject);

        [DllImport("shell32.dll")]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        public static extern void SHChangeNotify(int wEventId, uint uFlags, IntPtr dwItem1, IntPtr dwItem2);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        private static extern IntPtr GetModuleHandle(string lpModuleName);

        [DllImport("kernel32.dll", CharSet = CharSet.Ansi, SetLastError = true, ExactSpelling = true)]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        private static extern IntPtr GetProcAddress(IntPtr hModule, string procName);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        public static extern bool MoveFileEx(string lpExistingFileName, string lpNewFileName, int dwFlags);

        [UnmanagedFunctionPointer(CallingConvention.Winapi)]
        private delegate bool SetDefaultDllImportDirectoriesDelegate(uint directoryFlags);

        private const uint LOAD_LIBRARY_SEARCH_SYSTEM32 = 0x00000800u;
        public const int MOVEFILE_DELAY_UNTIL_REBOOT = 0x00000004;

        public const int WM_NCLBUTTONDOWN = 0x00A1;
        public const int HTCAPTION = 2;
        public const int DWMWA_USE_IMMERSIVE_DARK_MODE = 20;
        public const int DWMWA_WINDOW_CORNER_PREFERENCE = 33;
        public const int DWMWCP_ROUND = 2;
        public const int SHCNE_ASSOCCHANGED = 0x08000000;
        public const uint SHCNF_IDLIST = 0x0000;

        public static void HardenDllSearchPath()
        {
            try
            {
                IntPtr hKernel32 = GetModuleHandle("kernel32.dll");
                if (hKernel32 != IntPtr.Zero)
                {
                    IntPtr proc = GetProcAddress(hKernel32, "SetDefaultDllImportDirectories");
                    if (proc != IntPtr.Zero)
                    {
                        SetDefaultDllImportDirectoriesDelegate fn =
                            (SetDefaultDllImportDirectoriesDelegate)Marshal.GetDelegateForFunctionPointer(
                                proc, typeof(SetDefaultDllImportDirectoriesDelegate));
                        fn(LOAD_LIBRARY_SEARCH_SYSTEM32);
                    }
                }
            }
            catch
            {
            }
        }

        public static void EnableHighDpi()
        {
            try
            {
                // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = -4
                SetProcessDpiAwarenessContext(new IntPtr(-4));
                return;
            }
            catch
            {
            }
            try
            {
                SetProcessDPIAware();
            }
            catch
            {
            }
        }

        public static bool IsSystemDarkTheme()
        {
            try
            {
                using (RegistryKey key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize"))
                {
                    if (key != null)
                    {
                        object val = key.GetValue("AppsUseLightTheme");
                        if (val is int)
                        {
                            return ((int)val) == 0;
                        }
                    }
                }
            }
            catch
            {
            }
            return false;
        }
    }

    /// <summary>
    /// Modern Windows 10/11 COM IFileOpenDialog (FOS_PICKFOLDERS) for selecting the installation folder.
    /// </summary>
    internal static class ModernFolderBrowser
    {
        [ComImport]
        [Guid("DC1C5A9C-E88A-4dde-A5A1-60F82A20AEF7")]
        private class FileOpenDialogRCW { }

        [ComImport]
        [Guid("42f85136-db7e-439c-85f1-e4075d135fc8")]
        [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IFileOpenDialog
        {
            [PreserveSig] int Show([In] IntPtr parent);
            void SetFileTypes();
            void SetFileTypeIndex([In] uint iFileType);
            void GetFileTypeIndex(out uint piFileType);
            void Advise();
            void Unadvise([In] uint dwCookie);
            void SetOptions([In] uint fos);
            void GetOptions(out uint pfos);
            void SetDefaultFolder([In, MarshalAs(UnmanagedType.Interface)] IShellItem psi);
            void SetFolder([In, MarshalAs(UnmanagedType.Interface)] IShellItem psi);
            void GetFolder([MarshalAs(UnmanagedType.Interface)] out IShellItem ppsi);
            void GetCurrentSelection([MarshalAs(UnmanagedType.Interface)] out IShellItem ppsi);
            void SetFileName([In, MarshalAs(UnmanagedType.LPWStr)] string pszName);
            void GetFileName([MarshalAs(UnmanagedType.LPWStr)] out string pszName);
            void SetTitle([In, MarshalAs(UnmanagedType.LPWStr)] string pszTitle);
            void SetOkButtonLabel([In, MarshalAs(UnmanagedType.LPWStr)] string pszText);
            void SetFileNameLabel([In, MarshalAs(UnmanagedType.LPWStr)] string pszLabel);
            void GetResult([MarshalAs(UnmanagedType.Interface)] out IShellItem ppsi);
        }

        [ComImport]
        [Guid("43826D1E-E718-42EE-BC55-A1E261C37BFE")]
        [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IShellItem
        {
            void BindToHandler();
            void GetParent();
            void GetDisplayName([In] uint sigdnName, [MarshalAs(UnmanagedType.LPWStr)] out string ppszName);
            void GetAttributes();
            void Compare();
        }

        [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
        [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
        private static extern int SHCreateItemFromParsingName(
            [MarshalAs(UnmanagedType.LPWStr)] string pszPath,
            IntPtr pbc,
            ref Guid riid,
            [MarshalAs(UnmanagedType.Interface)] out IShellItem ppv);

        private const uint FOS_PICKFOLDERS = 0x00000020;
        private const uint FOS_FORCEFILESYSTEM = 0x00000040;
        private const uint FOS_NOREADONLYRETURN = 0x00008000;
        private const uint SIGDN_FILESYSPATH = 0x80058000;

        public static string PickFolder(IntPtr ownerHandle, string initialDirectory, string title)
        {
            try
            {
                IFileOpenDialog dialog = (IFileOpenDialog)new FileOpenDialogRCW();
                uint options;
                dialog.GetOptions(out options);
                dialog.SetOptions(options | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_NOREADONLYRETURN);
                dialog.SetTitle(title);
                dialog.SetOkButtonLabel("选择文件夹");

                if (!string.IsNullOrEmpty(initialDirectory))
                {
                    string probe = initialDirectory;
                    while (!string.IsNullOrEmpty(probe) && !Directory.Exists(probe))
                    {
                        probe = Path.GetDirectoryName(probe);
                    }
                    if (!string.IsNullOrEmpty(probe) && Directory.Exists(probe))
                    {
                        Guid shellItemGuid = new Guid("43826D1E-E718-42EE-BC55-A1E261C37BFE");
                        IShellItem folderItem;
                        if (SHCreateItemFromParsingName(probe, IntPtr.Zero, ref shellItemGuid, out folderItem) == 0 && folderItem != null)
                        {
                            dialog.SetFolder(folderItem);
                        }
                    }
                }

                int hr = dialog.Show(ownerHandle);
                if (hr == 0)
                {
                    IShellItem resultItem;
                    dialog.GetResult(out resultItem);
                    if (resultItem != null)
                    {
                        string selectedPath;
                        resultItem.GetDisplayName(SIGDN_FILESYSPATH, out selectedPath);
                        if (!string.IsNullOrEmpty(selectedPath))
                        {
                            return selectedPath;
                        }
                    }
                }
                return null;
            }
            catch
            {
                using (FolderBrowserDialog fallback = new FolderBrowserDialog())
                {
                    fallback.Description = title;
                    if (!string.IsNullOrEmpty(initialDirectory) && Directory.Exists(initialDirectory))
                    {
                        fallback.SelectedPath = initialDirectory;
                    }
                    if (fallback.ShowDialog() == DialogResult.OK)
                    {
                        return fallback.SelectedPath;
                    }
                }
                return null;
            }
        }
    }

    /// <summary>
    /// Authentic Google Material You (Material Design 3) Blue-Seed Tonal Palette.
    /// Surface hierarchy: tinted WindowSurface -> elevated SurfaceCard -> SurfaceContainer -> Primary.
    /// </summary>
    internal sealed class GoogleMaterialPalette
    {
        public readonly bool IsDark;
        public readonly Color WindowSurface;
        public readonly Color CardSurface;
        public readonly Color SurfaceContainer;
        public readonly Color SurfaceContainerHigh;
        public readonly Color SurfaceContainerHighest;
        public readonly Color InputSurface;
        public readonly Color Primary;
        public readonly Color PrimaryHover;
        public readonly Color OnPrimary;
        public readonly Color PrimaryContainer;
        public readonly Color PrimaryContainerHover;
        public readonly Color OnPrimaryContainer;
        public readonly Color SecondaryContainer;
        public readonly Color SecondaryContainerHover;
        public readonly Color OnSecondaryContainer;
        public readonly Color OnSurface;
        public readonly Color OnSurfaceVariant;
        public readonly Color Outline;
        public readonly Color OutlineVariant;
        public readonly Color WindowBorder;
        public readonly Color Error;
        public readonly Color ErrorHover;
        public readonly Color OnError;
        public readonly Color ErrorContainer;
        public readonly Color OnErrorContainer;
        public readonly Color StateLayerHover;
        public readonly Color RippleLight;
        public readonly Color RippleDark;

        public GoogleMaterialPalette(bool dark)
        {
            IsDark = dark;
            if (dark)
            {
                WindowSurface = Color.FromArgb(19, 19, 20);              // #131314 Google Dark Surface
                CardSurface = Color.FromArgb(30, 31, 34);                // #1E1F22 Google Dark SurfaceContainer
                SurfaceContainer = Color.FromArgb(40, 42, 46);           // #282A2E SurfaceContainerHigh
                SurfaceContainerHigh = Color.FromArgb(51, 53, 58);       // #33353A SurfaceContainerHighest
                SurfaceContainerHighest = Color.FromArgb(68, 71, 70);    // #444746
                InputSurface = Color.FromArgb(19, 19, 20);               // #131314
                Primary = Color.FromArgb(168, 199, 250);                 // #A8C7FA Google Blue 200
                PrimaryHover = Color.FromArgb(189, 214, 253);            // #BDD6FD
                OnPrimary = Color.FromArgb(6, 46, 111);                  // #062E6F
                PrimaryContainer = Color.FromArgb(8, 66, 160);           // #0842A0
                PrimaryContainerHover = Color.FromArgb(11, 87, 208);     // #0B57D0
                OnPrimaryContainer = Color.FromArgb(211, 227, 253);      // #D3E3FD
                SecondaryContainer = Color.FromArgb(0, 74, 119);         // #004A77
                SecondaryContainerHover = Color.FromArgb(0, 99, 155);    // #00639B
                OnSecondaryContainer = Color.FromArgb(194, 231, 255);    // #C2E7FF
                OnSurface = Color.FromArgb(227, 227, 227);               // #E3E3E3
                OnSurfaceVariant = Color.FromArgb(196, 199, 197);        // #C4C7C5
                Outline = Color.FromArgb(142, 145, 143);                 // #8E918F
                OutlineVariant = Color.FromArgb(68, 71, 70);             // #444746
                WindowBorder = Color.FromArgb(68, 71, 70);               // #444746
                Error = Color.FromArgb(242, 184, 181);                   // #F2B8B5
                ErrorHover = Color.FromArgb(249, 222, 220);              // #F9DEDC
                OnError = Color.FromArgb(96, 20, 16);                    // #601410
                ErrorContainer = Color.FromArgb(140, 29, 24);            // #8C1D18
                OnErrorContainer = Color.FromArgb(249, 222, 220);        // #F9DEDC
                StateLayerHover = Color.FromArgb(20, 227, 227, 227);
                RippleLight = Color.FromArgb(64, 255, 255, 255);
                RippleDark = Color.FromArgb(52, 168, 199, 250);
            }
            else
            {
                WindowSurface = Color.FromArgb(240, 244, 249);           // #F0F4F9 Google M3 Tinted Surface
                CardSurface = Color.FromArgb(255, 255, 255);             // #FFFFFF Elevated Card
                SurfaceContainer = Color.FromArgb(248, 250, 253);        // #F8FAFD Input / Sub-surface
                SurfaceContainerHigh = Color.FromArgb(233, 238, 246);    // #E9EEF6 SurfaceContainerHigh
                SurfaceContainerHighest = Color.FromArgb(221, 227, 234); // #DDE3EA Switch unchecked track
                InputSurface = Color.FromArgb(248, 250, 253);            // #F8FAFD
                Primary = Color.FromArgb(11, 87, 208);                   // #0B57D0 Google Blue 600
                PrimaryHover = Color.FromArgb(8, 76, 184);               // #084CB8
                OnPrimary = Color.FromArgb(255, 255, 255);               // #FFFFFF
                PrimaryContainer = Color.FromArgb(211, 227, 253);        // #D3E3FD
                PrimaryContainerHover = Color.FromArgb(194, 215, 251);   // #C2D7FB
                OnPrimaryContainer = Color.FromArgb(4, 30, 73);          // #041E49
                SecondaryContainer = Color.FromArgb(194, 231, 255);      // #C2E7FF Google Pill / Tonal
                SecondaryContainerHover = Color.FromArgb(174, 220, 252); // #AEDCFC
                OnSecondaryContainer = Color.FromArgb(0, 29, 53);        // #001D35
                OnSurface = Color.FromArgb(31, 31, 31);                  // #1F1F1F
                OnSurfaceVariant = Color.FromArgb(68, 71, 70);           // #444746
                Outline = Color.FromArgb(116, 119, 117);                 // #747775
                OutlineVariant = Color.FromArgb(224, 226, 224);          // #E0E2E0
                WindowBorder = Color.FromArgb(211, 218, 229);            // #D3DAE5
                Error = Color.FromArgb(179, 38, 30);                     // #B3261E Google M3 Error
                ErrorHover = Color.FromArgb(156, 30, 23);                // #9C1E17
                OnError = Color.FromArgb(255, 255, 255);                 // #FFFFFF
                ErrorContainer = Color.FromArgb(249, 222, 220);          // #F9DEDC
                OnErrorContainer = Color.FromArgb(65, 14, 11);           // #410E0B
                StateLayerHover = Color.FromArgb(18, 11, 87, 208);
                RippleLight = Color.FromArgb(68, 255, 255, 255);
                RippleDark = Color.FromArgb(46, 11, 87, 208);
            }
        }
    }

    internal sealed class RippleEffect
    {
        public Point Origin;
        public Rectangle ClipBounds;
        public int CornerRadius;
        public float Progress;
        public float Alpha;
        public bool IsHolding;
        public bool LightRipple;
    }

    /// <summary>
    /// Read-only Seekable window over the appended payload inside the self-extracting setup .exe.
    /// Avoids redundant FileStream.Seek calls during sequential reads so the internal FileStream buffer
    /// is never invalidated across millions of LZMA range-coder reads.
    /// </summary>
    internal sealed class EmbeddedPayloadStream : Stream
    {
        private readonly FileStream _baseStream;
        private readonly long _offset;
        private readonly long _length;
        private readonly byte[] _oneByte = new byte[1];
        private long _position;
        private bool _synced;

        public EmbeddedPayloadStream(FileStream baseStream, long offset, long length)
        {
            _baseStream = baseStream;
            _offset = offset;
            _length = length;
            _position = 0;
            _baseStream.Seek(_offset, SeekOrigin.Begin);
            _synced = true;
        }

        public override bool CanRead { get { return true; } }
        public override bool CanSeek { get { return true; } }
        public override bool CanWrite { get { return false; } }
        public override long Length { get { return _length; } }

        public override long Position
        {
            get { return _position; }
            set { Seek(value, SeekOrigin.Begin); }
        }

        public override void Flush() { }

        public override int ReadByte()
        {
            if (_position >= _length) return -1;
            int n = Read(_oneByte, 0, 1);
            return (n == 1) ? (int)_oneByte[0] : -1;
        }

        public override int Read(byte[] buffer, int offset, int count)
        {
            long remaining = _length - _position;
            if (remaining <= 0 || count <= 0) return 0;
            if (count > remaining) count = (int)remaining;
            if (!_synced || _baseStream.Position != _offset + _position)
            {
                _baseStream.Seek(_offset + _position, SeekOrigin.Begin);
                _synced = true;
            }
            int read = _baseStream.Read(buffer, offset, count);
            _position += read;
            return read;
        }

        public override long Seek(long offset, SeekOrigin origin)
        {
            long nextPos;
            switch (origin)
            {
                case SeekOrigin.Begin:
                    nextPos = offset;
                    break;
                case SeekOrigin.Current:
                    nextPos = _position + offset;
                    break;
                case SeekOrigin.End:
                    nextPos = _length + offset;
                    break;
                default:
                    throw new ArgumentOutOfRangeException("origin");
            }
            if (nextPos < 0) nextPos = 0;
            if (nextPos > _length) nextPos = _length;
            if (nextPos != _position || !_synced)
            {
                _position = nextPos;
                _baseStream.Seek(_offset + _position, SeekOrigin.Begin);
                _synced = true;
            }
            return _position;
        }

        public override void SetLength(long value) { throw new NotSupportedException(); }
        public override void Write(byte[] buffer, int offset, int count) { throw new NotSupportedException(); }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                _baseStream.Dispose();
            }
            base.Dispose(disposing);
        }
    }

    internal enum PayloadFormat
    {
        ZipLegacy = 0,
        SingleSolidLzma = 1,
        MultiSolidLzma = 2
    }

    internal sealed class PayloadDescriptor
    {
        public long PayloadOffset;
        public long PayloadLength;
        public long StubLength;
        public string AppVersion;
        public PayloadFormat Format;
    }

    // Slicing-by-4 IEEE 802.3 CRC32 (4 bytes per iteration, safe managed C# 4.0)
    internal static class Crc32Calculator
    {
        private static readonly uint[] T0;
        private static readonly uint[] T1;
        private static readonly uint[] T2;
        private static readonly uint[] T3;

        static Crc32Calculator()
        {
            T0 = new uint[256];
            T1 = new uint[256];
            T2 = new uint[256];
            T3 = new uint[256];

            for (uint i = 0; i < 256; i++)
            {
                uint c = i;
                for (int k = 0; k < 8; k++)
                {
                    c = ((c & 1u) != 0u) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
                }
                T0[i] = c;
            }

            for (int i = 0; i < 256; i++)
            {
                uint c0 = T0[i];
                uint c1 = (c0 >> 8) ^ T0[c0 & 0xFFu];
                uint c2 = (c1 >> 8) ^ T0[c1 & 0xFFu];
                uint c3 = (c2 >> 8) ^ T0[c2 & 0xFFu];
                T1[i] = c1;
                T2[i] = c2;
                T3[i] = c3;
            }
        }

        public static uint Update(uint crc, byte[] buffer, int offset, int count)
        {
            uint c = crc;
            int i = offset;
            int end = offset + count;
            int end4 = end - 4;
            while (i <= end4)
            {
                uint d = c ^ (
                    (uint)buffer[i] |
                    ((uint)buffer[i + 1] << 8) |
                    ((uint)buffer[i + 2] << 16) |
                    ((uint)buffer[i + 3] << 24));
                c = T3[d & 0xFFu] ^
                    T2[(d >> 8) & 0xFFu] ^
                    T1[(d >> 16) & 0xFFu] ^
                    T0[d >> 24];
                i += 4;
            }
            while (i < end)
            {
                c = T0[(c ^ buffer[i]) & 0xFFu] ^ (c >> 8);
                i++;
            }
            return c;
        }
    }

    // Public-domain 7-Zip LZMA1 managed decoder with flat 64 KB user-space input array buffering
    // (eliminates virtual Stream.ReadByte() calls and per-byte heap allocations)
    internal sealed class LzmaRangeDecoder
    {
        public const uint kTopValue = (1u << 24);
        private const int IN_BUF_SIZE = 65536;

        public uint Range;
        public uint Code;
        private Stream _stream;
        private readonly byte[] _inBuf = new byte[IN_BUF_SIZE];
        private int _inPos;
        private int _inLen;
        private long _remainingBytes;

        public void Init(Stream stream, long maxBytes)
        {
            _stream = stream;
            _inPos = 0;
            _inLen = 0;
            _remainingBytes = (maxBytes >= 0) ? maxBytes : long.MaxValue;
            Code = 0;
            Range = 0xFFFFFFFFu;
            for (int i = 0; i < 5; i++)
            {
                Code = (Code << 8) | ReadByteFast();
            }
        }

        public void ReleaseStream()
        {
            _stream = null;
            _inPos = 0;
            _inLen = 0;
        }

        public uint ReadByteFast()
        {
            if (_inPos < _inLen)
            {
                return _inBuf[_inPos++];
            }
            return RefillAndReadByte();
        }

        private uint RefillAndReadByte()
        {
            if (_remainingBytes <= 0 || _stream == null)
            {
                throw new EndOfStreamException("Unexpected EOF in LZMA range decoder stream.");
            }
            int toRead = (_remainingBytes < IN_BUF_SIZE) ? (int)_remainingBytes : IN_BUF_SIZE;
            int n = _stream.Read(_inBuf, 0, toRead);
            if (n <= 0)
            {
                throw new EndOfStreamException("Unexpected EOF while refilling LZMA input buffer.");
            }
            _remainingBytes -= n;
            _inLen = n;
            _inPos = 1;
            return _inBuf[0];
        }

        public uint DecodeDirectBits(int numTotalBits)
        {
            uint range = Range;
            uint code = Code;
            uint result = 0;
            for (int i = numTotalBits; i > 0; i--)
            {
                range >>= 1;
                uint t = (code - range) >> 31;
                code -= range & (t - 1);
                result = (result << 1) | (1u - t);
                if (range < kTopValue)
                {
                    code = (code << 8) | ReadByteFast();
                    range <<= 8;
                }
            }
            Range = range;
            Code = code;
            return result;
        }
    }

    internal struct LzmaBitDecoder
    {
        public const int kNumBitModelTotalBits = 11;
        public const uint kBitModelTotal = (1u << kNumBitModelTotalBits);
        private const int kNumMoveBits = 5;

        private uint _prob;

        public void Init()
        {
            _prob = kBitModelTotal >> 1;
        }

        public uint Decode(LzmaRangeDecoder rangeDecoder)
        {
            uint newBound = (rangeDecoder.Range >> kNumBitModelTotalBits) * _prob;
            if (rangeDecoder.Code < newBound)
            {
                rangeDecoder.Range = newBound;
                _prob += (kBitModelTotal - _prob) >> kNumMoveBits;
                if (rangeDecoder.Range < LzmaRangeDecoder.kTopValue)
                {
                    rangeDecoder.Code = (rangeDecoder.Code << 8) | rangeDecoder.ReadByteFast();
                    rangeDecoder.Range <<= 8;
                }
                return 0;
            }
            else
            {
                rangeDecoder.Range -= newBound;
                rangeDecoder.Code -= newBound;
                _prob -= _prob >> kNumMoveBits;
                if (rangeDecoder.Range < LzmaRangeDecoder.kTopValue)
                {
                    rangeDecoder.Code = (rangeDecoder.Code << 8) | rangeDecoder.ReadByteFast();
                    rangeDecoder.Range <<= 8;
                }
                return 1;
            }
        }
    }

    internal struct LzmaBitTreeDecoder
    {
        private LzmaBitDecoder[] _models;
        private int _numBitLevels;

        public LzmaBitTreeDecoder(int numBitLevels)
        {
            _numBitLevels = numBitLevels;
            _models = new LzmaBitDecoder[1 << numBitLevels];
        }

        public void Init()
        {
            for (uint i = 1; i < (1u << _numBitLevels); i++)
            {
                _models[i].Init();
            }
        }

        public uint Decode(LzmaRangeDecoder rangeDecoder)
        {
            uint m = 1;
            for (int bitIndex = _numBitLevels; bitIndex > 0; bitIndex--)
            {
                m = (m << 1) + _models[m].Decode(rangeDecoder);
            }
            return m - (1u << _numBitLevels);
        }

        public uint ReverseDecode(LzmaRangeDecoder rangeDecoder)
        {
            uint m = 1;
            uint symbol = 0;
            for (int bitIndex = 0; bitIndex < _numBitLevels; bitIndex++)
            {
                uint bit = _models[m].Decode(rangeDecoder);
                m <<= 1;
                m += bit;
                symbol |= (bit << bitIndex);
            }
            return symbol;
        }

        public static uint ReverseDecode(
            LzmaBitDecoder[] models,
            uint startIndex,
            LzmaRangeDecoder rangeDecoder,
            int numBitLevels)
        {
            uint m = 1;
            uint symbol = 0;
            for (int bitIndex = 0; bitIndex < numBitLevels; bitIndex++)
            {
                uint bit = models[startIndex + m].Decode(rangeDecoder);
                m <<= 1;
                m += bit;
                symbol |= (bit << bitIndex);
            }
            return symbol;
        }
    }

    internal sealed class LzmaOutWindow
    {
        private const uint FLUSH_CHUNK_BYTES = 262144u;
        private byte[] _buffer;
        private uint _pos;
        private uint _windowSize;
        private uint _streamPos;
        private Stream _stream;

        public void Create(uint windowSize)
        {
            if (_windowSize != windowSize)
            {
                _buffer = new byte[windowSize];
            }
            _windowSize = windowSize;
            _pos = 0;
            _streamPos = 0;
        }

        public void Init(Stream stream)
        {
            ReleaseStream();
            _stream = stream;
            _streamPos = 0;
            _pos = 0;
        }

        public void Flush()
        {
            uint size = _pos - _streamPos;
            if (size == 0 || _stream == null) return;
            _stream.Write(_buffer, (int)_streamPos, (int)size);
            if (_pos >= _windowSize)
            {
                _pos = 0;
            }
            _streamPos = _pos;
        }

        public void ReleaseStream()
        {
            Flush();
            _stream = null;
        }

        public void CopyBlock(uint distance, uint len)
        {
            // Fast path 1: non-overlapping match completely within window and current 256 KB flush chunk -> SIMD Buffer.BlockCopy
            if (_pos > distance &&
                len <= distance + 1u &&
                (_pos + len) < _windowSize &&
                (_pos + len - _streamPos) < FLUSH_CHUNK_BYTES)
            {
                Buffer.BlockCopy(_buffer, (int)(_pos - distance - 1u), _buffer, (int)_pos, (int)len);
                _pos += len;
                return;
            }

            // Fast path 2: single-byte RLE repeat (e.g. zero runs in STORED JARs / TTF tables) within window & flush chunk
            if (distance == 0u &&
                _pos > 0u &&
                (_pos + len) < _windowSize &&
                (_pos + len - _streamPos) < FLUSH_CHUNK_BYTES)
            {
                byte fill = _buffer[_pos - 1u];
                int dst = (int)_pos;
                int end = dst + (int)len;
                for (int k = dst; k < end; k++)
                {
                    _buffer[k] = fill;
                }
                _pos += len;
                return;
            }

            uint pos = (_pos > distance) ? (_pos - distance - 1u) : (_windowSize + _pos - distance - 1u);
            for (; len > 0; len--)
            {
                if (pos >= _windowSize)
                {
                    pos = 0;
                }
                _buffer[_pos++] = _buffer[pos++];
                if (_pos >= _windowSize || (_pos - _streamPos) >= FLUSH_CHUNK_BYTES)
                {
                    Flush();
                }
            }
        }

        public void PutByte(byte b)
        {
            _buffer[_pos++] = b;
            if (_pos >= _windowSize || (_pos - _streamPos) >= FLUSH_CHUNK_BYTES)
            {
                Flush();
            }
        }

        public byte GetByte(uint distance)
        {
            uint pos = (_pos > distance) ? (_pos - distance - 1u) : (_windowSize + _pos - distance - 1u);
            return _buffer[pos];
        }
    }

    internal sealed class LzmaDecoder
    {
        private sealed class LenDecoder
        {
            private LzmaBitDecoder _choice = new LzmaBitDecoder();
            private LzmaBitDecoder _choice2 = new LzmaBitDecoder();
            private LzmaBitTreeDecoder[] _lowCoder = new LzmaBitTreeDecoder[16];
            private LzmaBitTreeDecoder[] _midCoder = new LzmaBitTreeDecoder[16];
            private LzmaBitTreeDecoder _highCoder = new LzmaBitTreeDecoder(8);
            private uint _numPosStates = 0;

            public void Create(uint numPosStates)
            {
                for (uint posState = _numPosStates; posState < numPosStates; posState++)
                {
                    _lowCoder[posState] = new LzmaBitTreeDecoder(3);
                    _midCoder[posState] = new LzmaBitTreeDecoder(3);
                }
                _numPosStates = numPosStates;
            }

            public void Init()
            {
                _choice.Init();
                for (uint posState = 0; posState < _numPosStates; posState++)
                {
                    _lowCoder[posState].Init();
                    _midCoder[posState].Init();
                }
                _choice2.Init();
                _highCoder.Init();
            }

            public uint Decode(LzmaRangeDecoder rangeDecoder, uint posState)
            {
                if (_choice.Decode(rangeDecoder) == 0)
                {
                    return _lowCoder[posState].Decode(rangeDecoder);
                }
                uint symbol = 8;
                if (_choice2.Decode(rangeDecoder) == 0)
                {
                    symbol += _midCoder[posState].Decode(rangeDecoder);
                }
                else
                {
                    symbol += 8 + _highCoder.Decode(rangeDecoder);
                }
                return symbol;
            }
        }

        private sealed class LiteralDecoder
        {
            private struct Decoder2
            {
                private LzmaBitDecoder[] _decoders;

                public void Create()
                {
                    _decoders = new LzmaBitDecoder[0x300];
                }

                public void Init()
                {
                    for (int i = 0; i < 0x300; i++)
                    {
                        _decoders[i].Init();
                    }
                }

                public byte DecodeNormal(LzmaRangeDecoder rangeDecoder)
                {
                    uint symbol = 1;
                    do
                    {
                        symbol = (symbol << 1) | _decoders[symbol].Decode(rangeDecoder);
                    }
                    while (symbol < 0x100);
                    return (byte)symbol;
                }

                public byte DecodeWithMatchByte(LzmaRangeDecoder rangeDecoder, byte matchByte)
                {
                    uint symbol = 1;
                    do
                    {
                        uint matchBit = (uint)(matchByte >> 7) & 1u;
                        matchByte <<= 1;
                        uint bit = _decoders[((1u + matchBit) << 8) + symbol].Decode(rangeDecoder);
                        symbol = (symbol << 1) | bit;
                        if (matchBit != bit)
                        {
                            while (symbol < 0x100)
                            {
                                symbol = (symbol << 1) | _decoders[symbol].Decode(rangeDecoder);
                            }
                            break;
                        }
                    }
                    while (symbol < 0x100);
                    return (byte)symbol;
                }
            }

            private Decoder2[] _coders;
            private int _numPrevBits;
            private int _numPosBits;
            private uint _posMask;

            public void Create(int numPosBits, int numPrevBits)
            {
                if (_coders != null && _numPrevBits == numPrevBits && _numPosBits == numPosBits)
                {
                    return;
                }
                _numPosBits = numPosBits;
                _posMask = (1u << numPosBits) - 1u;
                _numPrevBits = numPrevBits;
                uint numStates = 1u << (_numPrevBits + _numPosBits);
                _coders = new Decoder2[numStates];
                for (uint i = 0; i < numStates; i++)
                {
                    _coders[i].Create();
                }
            }

            public void Init()
            {
                uint numStates = 1u << (_numPrevBits + _numPosBits);
                for (uint i = 0; i < numStates; i++)
                {
                    _coders[i].Init();
                }
            }

            private uint GetState(uint pos, byte prevByte)
            {
                return ((pos & _posMask) << _numPrevBits) + ((uint)prevByte >> (8 - _numPrevBits));
            }

            public byte DecodeNormal(LzmaRangeDecoder rangeDecoder, uint pos, byte prevByte)
            {
                return _coders[GetState(pos, prevByte)].DecodeNormal(rangeDecoder);
            }

            public byte DecodeWithMatchByte(LzmaRangeDecoder rangeDecoder, uint pos, byte prevByte, byte matchByte)
            {
                return _coders[GetState(pos, prevByte)].DecodeWithMatchByte(rangeDecoder, matchByte);
            }
        }

        private const uint kNumStates = 12;
        private const int kNumPosSlotBits = 6;
        private const uint kNumLenToPosStates = 4;
        private const uint kMatchMinLen = 2;
        private const int kNumAlignBits = 4;
        private const uint kAlignTableSize = 16;
        private const uint kStartPosModelIndex = 4;
        private const uint kEndPosModelIndex = 14;
        private const uint kNumFullDistances = 128;

        private readonly LzmaOutWindow _outWindow = new LzmaOutWindow();
        private readonly LzmaRangeDecoder _rangeDecoder = new LzmaRangeDecoder();

        private readonly LzmaBitDecoder[] _isMatchDecoders = new LzmaBitDecoder[kNumStates << 4];
        private readonly LzmaBitDecoder[] _isRepDecoders = new LzmaBitDecoder[kNumStates];
        private readonly LzmaBitDecoder[] _isRepG0Decoders = new LzmaBitDecoder[kNumStates];
        private readonly LzmaBitDecoder[] _isRepG1Decoders = new LzmaBitDecoder[kNumStates];
        private readonly LzmaBitDecoder[] _isRepG2Decoders = new LzmaBitDecoder[kNumStates];
        private readonly LzmaBitDecoder[] _isRep0LongDecoders = new LzmaBitDecoder[kNumStates << 4];

        private readonly LzmaBitTreeDecoder[] _posSlotDecoder = new LzmaBitTreeDecoder[kNumLenToPosStates];
        private readonly LzmaBitDecoder[] _posDecoders = new LzmaBitDecoder[kNumFullDistances - kEndPosModelIndex];
        private LzmaBitTreeDecoder _posAlignDecoder = new LzmaBitTreeDecoder(kNumAlignBits);

        private readonly LenDecoder _lenDecoder = new LenDecoder();
        private readonly LenDecoder _repLenDecoder = new LenDecoder();
        private readonly LiteralDecoder _literalDecoder = new LiteralDecoder();

        private uint _dictionarySize;
        private uint _dictionarySizeCheck;
        private uint _posStateMask;

        public LzmaDecoder()
        {
            _dictionarySize = 0xFFFFFFFFu;
            for (int i = 0; i < kNumLenToPosStates; i++)
            {
                _posSlotDecoder[i] = new LzmaBitTreeDecoder(kNumPosSlotBits);
            }
        }

        private void SetDictionarySize(uint dictionarySize)
        {
            if (_dictionarySize != dictionarySize)
            {
                _dictionarySize = dictionarySize;
                _dictionarySizeCheck = Math.Max(_dictionarySize, 1u);
                uint blockSize = Math.Max(_dictionarySizeCheck, 4096u);
                _outWindow.Create(blockSize);
            }
        }

        private void SetLiteralProperties(int lp, int lc)
        {
            if (lp > 4 || lc > 8) throw new InvalidDataException("Invalid LZMA literal properties.");
            _literalDecoder.Create(lp, lc);
        }

        private void SetPosBitsProperties(int pb)
        {
            if (pb > 4) throw new InvalidDataException("Invalid LZMA posBits property.");
            uint numPosStates = 1u << pb;
            _lenDecoder.Create(numPosStates);
            _repLenDecoder.Create(numPosStates);
            _posStateMask = numPosStates - 1u;
        }

        public void SetDecoderProperties(byte[] properties)
        {
            if (properties == null || properties.Length < 5)
            {
                throw new InvalidDataException("LZMA properties header too short.");
            }
            int lc = properties[0] % 9;
            int remainder = properties[0] / 9;
            int lp = remainder % 5;
            int pb = remainder / 5;
            if (pb > 4)
            {
                throw new InvalidDataException("Invalid LZMA header byte.");
            }
            uint dictionarySize = 0;
            for (int i = 0; i < 4; i++)
            {
                dictionarySize += ((uint)properties[1 + i]) << (i * 8);
            }
            SetDictionarySize(dictionarySize);
            SetLiteralProperties(lp, lc);
            SetPosBitsProperties(pb);
        }

        private void Init(Stream inStream, Stream outStream, long maxInBytes)
        {
            _outWindow.Init(outStream);
            _rangeDecoder.Init(inStream, maxInBytes);

            for (uint i = 0; i < kNumStates; i++)
            {
                for (uint j = 0; j <= _posStateMask; j++)
                {
                    uint index = (i << 4) + j;
                    _isMatchDecoders[index].Init();
                    _isRep0LongDecoders[index].Init();
                }
                _isRepDecoders[i].Init();
                _isRepG0Decoders[i].Init();
                _isRepG1Decoders[i].Init();
                _isRepG2Decoders[i].Init();
            }

            _literalDecoder.Init();
            for (uint i = 0; i < kNumLenToPosStates; i++)
            {
                _posSlotDecoder[i].Init();
            }
            for (uint i = 0; i < kNumFullDistances - kEndPosModelIndex; i++)
            {
                _posDecoders[i].Init();
            }

            _lenDecoder.Init();
            _repLenDecoder.Init();
            _posAlignDecoder.Init();
        }

        private static uint StateUpdateChar(uint index)
        {
            if (index < 4) return 0;
            if (index < 10) return index - 3;
            return index - 6;
        }

        private static uint StateUpdateMatch(uint index) { return index < 7 ? 7u : 10u; }
        private static uint StateUpdateRep(uint index) { return index < 7 ? 8u : 11u; }
        private static uint StateUpdateShortRep(uint index) { return index < 7 ? 9u : 11u; }
        private static bool StateIsCharState(uint index) { return index < 7; }

        private static uint GetLenToPosState(uint len)
        {
            len -= kMatchMinLen;
            if (len < kNumLenToPosStates) return len;
            return kNumLenToPosStates - 1u;
        }

        public void Code(Stream inStream, Stream outStream, long outSize)
        {
            Code(inStream, outStream, outSize, -1L);
        }

        public void Code(Stream inStream, Stream outStream, long outSize, long maxInBytes)
        {
            Init(inStream, outStream, maxInBytes);

            uint state = 0;
            uint rep0 = 0, rep1 = 0, rep2 = 0, rep3 = 0;
            ulong nowPos64 = 0;
            ulong outSize64 = (outSize >= 0) ? (ulong)outSize : ulong.MaxValue;

            if (nowPos64 < outSize64)
            {
                if (_isMatchDecoders[state << 4].Decode(_rangeDecoder) != 0)
                {
                    throw new InvalidDataException("Corrupted LZMA stream start.");
                }
                state = StateUpdateChar(state);
                byte b = _literalDecoder.DecodeNormal(_rangeDecoder, 0, 0);
                _outWindow.PutByte(b);
                nowPos64++;
            }

            while (nowPos64 < outSize64)
            {
                uint posState = (uint)nowPos64 & _posStateMask;
                if (_isMatchDecoders[(state << 4) + posState].Decode(_rangeDecoder) == 0)
                {
                    byte b;
                    byte prevByte = _outWindow.GetByte(0);
                    if (!StateIsCharState(state))
                    {
                        b = _literalDecoder.DecodeWithMatchByte(
                            _rangeDecoder, (uint)nowPos64, prevByte, _outWindow.GetByte(rep0));
                    }
                    else
                    {
                        b = _literalDecoder.DecodeNormal(_rangeDecoder, (uint)nowPos64, prevByte);
                    }
                    _outWindow.PutByte(b);
                    state = StateUpdateChar(state);
                    nowPos64++;
                }
                else
                {
                    uint len;
                    if (_isRepDecoders[state].Decode(_rangeDecoder) == 1)
                    {
                        if (_isRepG0Decoders[state].Decode(_rangeDecoder) == 0)
                        {
                            if (_isRep0LongDecoders[(state << 4) + posState].Decode(_rangeDecoder) == 0)
                            {
                                state = StateUpdateShortRep(state);
                                _outWindow.PutByte(_outWindow.GetByte(rep0));
                                nowPos64++;
                                continue;
                            }
                        }
                        else
                        {
                            uint distance;
                            if (_isRepG1Decoders[state].Decode(_rangeDecoder) == 0)
                            {
                                distance = rep1;
                            }
                            else
                            {
                                if (_isRepG2Decoders[state].Decode(_rangeDecoder) == 0)
                                {
                                    distance = rep2;
                                }
                                else
                                {
                                    distance = rep3;
                                    rep3 = rep2;
                                }
                                rep2 = rep1;
                            }
                            rep1 = rep0;
                            rep0 = distance;
                        }
                        len = _repLenDecoder.Decode(_rangeDecoder, posState) + kMatchMinLen;
                        state = StateUpdateRep(state);
                    }
                    else
                    {
                        rep3 = rep2;
                        rep2 = rep1;
                        rep1 = rep0;
                        len = kMatchMinLen + _lenDecoder.Decode(_rangeDecoder, posState);
                        state = StateUpdateMatch(state);
                        uint posSlot = _posSlotDecoder[GetLenToPosState(len)].Decode(_rangeDecoder);
                        if (posSlot >= kStartPosModelIndex)
                        {
                            int numDirectBits = (int)((posSlot >> 1) - 1);
                            rep0 = ((2u | (posSlot & 1u)) << numDirectBits);
                            if (posSlot < kEndPosModelIndex)
                            {
                                rep0 += LzmaBitTreeDecoder.ReverseDecode(
                                    _posDecoders, rep0 - posSlot - 1u, _rangeDecoder, numDirectBits);
                            }
                            else
                            {
                                rep0 += (_rangeDecoder.DecodeDirectBits(numDirectBits - kNumAlignBits) << kNumAlignBits);
                                rep0 += _posAlignDecoder.ReverseDecode(_rangeDecoder);
                            }
                        }
                        else
                        {
                            rep0 = posSlot;
                        }
                    }

                    if (rep0 >= nowPos64 || rep0 >= _dictionarySizeCheck)
                    {
                        if (rep0 == 0xFFFFFFFFu)
                        {
                            break;
                        }
                        throw new InvalidDataException("LZMA dictionary distance out of range.");
                    }

                    _outWindow.CopyBlock(rep0, len);
                    nowPos64 += len;
                }
            }

            _outWindow.Flush();
            _outWindow.ReleaseStream();
            _rangeDecoder.ReleaseStream();
        }
    }

    // Streaming PAQPACK1 solid archive unpacker: writes directly to destination files on disk
    // without buffering the uncompressed archive in memory and verifies per-file CRC32.
    internal sealed class SolidPackExtractorStream : Stream
    {
        private const int STATE_ARCHIVE_HEADER = 0;
        private const int STATE_ENTRY_PATH_LEN = 1;
        private const int STATE_ENTRY_PATH_BYTES = 2;
        private const int STATE_ENTRY_META = 3;
        private const int STATE_ENTRY_DATA = 4;
        private const int STATE_DONE = 5;

        private readonly string _installDir;
        private readonly string _rootPrefix;
        private readonly Action<int, string> _onProgress;

        private int _state = STATE_ARCHIVE_HEADER;
        private readonly byte[] _scratchBuf = new byte[20];
        private int _scratchPos = 0;

        private int _remainingEntries = 0;
        private long _declaredTotalBytes = 0;
        private long _totalExtractedBytes = 0;
        private int _lastReportedPct = -1;

        private byte[] _pathBuf;
        private int _pathPos = 0;
        private string _currentRelPath;
        private string _currentFullDest;
        private long _currentLastModMs = 0;
        private long _currentFileRem = 0;
        private uint _currentExpectedCrc = 0;
        private uint _currentCrc = 0xFFFFFFFFu;
        private FileStream _currentOutStream;

        private readonly List<string> _extractedRelativePaths = new List<string>();

        public long TotalExtractedBytes
        {
            get { return _totalExtractedBytes; }
        }

        public List<string> ExtractedRelativePaths
        {
            get { return _extractedRelativePaths; }
        }

        public SolidPackExtractorStream(string installDir, Action<int, string> onProgress)
        {
            _installDir = installDir;
            string prefix = Path.GetFullPath(installDir);
            if (!prefix.EndsWith(Path.DirectorySeparatorChar.ToString()))
            {
                prefix += Path.DirectorySeparatorChar;
            }
            _rootPrefix = prefix;
            _onProgress = onProgress;
        }

        public override bool CanRead { get { return false; } }
        public override bool CanSeek { get { return false; } }
        public override bool CanWrite { get { return true; } }
        public override long Length { get { throw new NotSupportedException(); } }
        public override long Position
        {
            get { throw new NotSupportedException(); }
            set { throw new NotSupportedException(); }
        }

        public override void Flush()
        {
            if (_currentOutStream != null)
            {
                _currentOutStream.Flush();
            }
        }

        public override int Read(byte[] buffer, int offset, int count) { throw new NotSupportedException(); }
        public override long Seek(long offset, SeekOrigin origin) { throw new NotSupportedException(); }
        public override void SetLength(long value) { throw new NotSupportedException(); }

        public override void Write(byte[] buffer, int offset, int count)
        {
            int cur = offset;
            int rem = count;

            while (rem > 0)
            {
                if (_state == STATE_ARCHIVE_HEADER)
                {
                    int need = 20 - _scratchPos;
                    int take = Math.Min(need, rem);
                    Buffer.BlockCopy(buffer, cur, _scratchBuf, _scratchPos, take);
                    _scratchPos += take;
                    cur += take;
                    rem -= take;

                    if (_scratchPos == 20)
                    {
                        string magic = Encoding.ASCII.GetString(_scratchBuf, 0, 8);
                        if (!string.Equals(magic, "PAQPACK1", StringComparison.Ordinal))
                        {
                            throw new InvalidDataException("Invalid solid pack header magic.");
                        }
                        _remainingEntries = BitConverter.ToInt32(_scratchBuf, 8);
                        _declaredTotalBytes = BitConverter.ToInt64(_scratchBuf, 12);
                        if (_remainingEntries < 0 || _declaredTotalBytes < 0)
                        {
                            throw new InvalidDataException("Negative count in solid pack header.");
                        }
                        _scratchPos = 0;
                        _state = (_remainingEntries == 0) ? STATE_DONE : STATE_ENTRY_PATH_LEN;
                    }
                }
                else if (_state == STATE_ENTRY_PATH_LEN)
                {
                    int need = 4 - _scratchPos;
                    int take = Math.Min(need, rem);
                    Buffer.BlockCopy(buffer, cur, _scratchBuf, _scratchPos, take);
                    _scratchPos += take;
                    cur += take;
                    rem -= take;

                    if (_scratchPos == 4)
                    {
                        int pathLen = BitConverter.ToInt32(_scratchBuf, 0);
                        if (pathLen <= 0 || pathLen > 4096)
                        {
                            throw new InvalidDataException("Invalid entry path length in solid pack.");
                        }
                        _pathBuf = new byte[pathLen];
                        _pathPos = 0;
                        _scratchPos = 0;
                        _state = STATE_ENTRY_PATH_BYTES;
                    }
                }
                else if (_state == STATE_ENTRY_PATH_BYTES)
                {
                    int need = _pathBuf.Length - _pathPos;
                    int take = Math.Min(need, rem);
                    Buffer.BlockCopy(buffer, cur, _pathBuf, _pathPos, take);
                    _pathPos += take;
                    cur += take;
                    rem -= take;

                    if (_pathPos == _pathBuf.Length)
                    {
                        _currentRelPath = Encoding.UTF8.GetString(_pathBuf, 0, _pathBuf.Length);
                        _scratchPos = 0;
                        _state = STATE_ENTRY_META;
                    }
                }
                else if (_state == STATE_ENTRY_META)
                {
                    int need = 20 - _scratchPos;
                    int take = Math.Min(need, rem);
                    Buffer.BlockCopy(buffer, cur, _scratchBuf, _scratchPos, take);
                    _scratchPos += take;
                    cur += take;
                    rem -= take;

                    if (_scratchPos == 20)
                    {
                        _currentLastModMs = BitConverter.ToInt64(_scratchBuf, 0);
                        _currentFileRem = BitConverter.ToInt64(_scratchBuf, 8);
                        _currentExpectedCrc = BitConverter.ToUInt32(_scratchBuf, 16);
                        if (_currentFileRem < 0)
                        {
                            throw new InvalidDataException("Negative file length in solid pack.");
                        }
                        _scratchPos = 0;
                        OpenCurrentEntryFile();
                        if (_currentFileRem == 0)
                        {
                            FinishCurrentEntryFile();
                        }
                        else
                        {
                            _state = STATE_ENTRY_DATA;
                        }
                    }
                }
                else if (_state == STATE_ENTRY_DATA)
                {
                    int take = (int)Math.Min((long)rem, _currentFileRem);
                    _currentOutStream.Write(buffer, cur, take);
                    _currentCrc = Crc32Calculator.Update(_currentCrc, buffer, cur, take);
                    _currentFileRem -= take;
                    _totalExtractedBytes += take;
                    cur += take;
                    rem -= take;

                    ReportProgressIfNeeded();

                    if (_currentFileRem == 0)
                    {
                        FinishCurrentEntryFile();
                    }
                }
                else
                {
                    throw new InvalidDataException("Unexpected trailing bytes after PAQPACK1 end.");
                }
            }
        }

        private void OpenCurrentEntryFile()
        {
            string relNative = _currentRelPath.Replace('/', Path.DirectorySeparatorChar);
            if (string.IsNullOrEmpty(relNative))
            {
                throw new InvalidDataException("Empty relative file path in solid pack.");
            }
            string fullDest = Path.GetFullPath(Path.Combine(_installDir, relNative));
            if (!fullDest.StartsWith(_rootPrefix, StringComparison.OrdinalIgnoreCase))
            {
                throw new InvalidDataException("Blocked path traversal entry in solid pack.");
            }
            _extractedRelativePaths.Add(fullDest.Substring(_rootPrefix.Length));
            string parentDir = Path.GetDirectoryName(fullDest);
            if (!string.IsNullOrEmpty(parentDir) && !Directory.Exists(parentDir))
            {
                Directory.CreateDirectory(parentDir);
            }
            _currentFullDest = fullDest;
            _currentCrc = 0xFFFFFFFFu;
            _currentOutStream = new FileStream(fullDest, FileMode.Create, FileAccess.Write, FileShare.None, 65536, FileOptions.SequentialScan);
            if (_currentFileRem > 0)
            {
                _currentOutStream.SetLength(_currentFileRem);
            }
        }

        private void FinishCurrentEntryFile()
        {
            if (_currentOutStream != null)
            {
                _currentOutStream.Dispose();
                _currentOutStream = null;
            }
            uint actualCrc = _currentCrc ^ 0xFFFFFFFFu;
            if (actualCrc != _currentExpectedCrc)
            {
                throw new InvalidDataException(String.Format("File CRC32 verification failed: {0}", _currentRelPath));
            }
            if (_currentLastModMs > 0 && !string.IsNullOrEmpty(_currentFullDest))
            {
                try
                {
                    DateTime epoch = new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc);
                    File.SetLastWriteTimeUtc(_currentFullDest, epoch.AddMilliseconds(_currentLastModMs));
                }
                catch
                {
                }
            }
            _remainingEntries--;
            _scratchPos = 0;
            _state = (_remainingEntries == 0) ? STATE_DONE : STATE_ENTRY_PATH_LEN;
        }

        private void ReportProgressIfNeeded()
        {
            if (_onProgress == null) return;
            int pct = 90;
            if (_declaredTotalBytes > 0)
            {
                pct = 12 + (int)((_totalExtractedBytes * 78L) / _declaredTotalBytes);
                if (pct < 12) pct = 12;
                if (pct > 90) pct = 90;
            }
            if (pct != _lastReportedPct)
            {
                _lastReportedPct = pct;
                _onProgress(pct, "正在复制程序文件...");
            }
        }

        public void CompleteAndVerify()
        {
            if (_state != STATE_DONE || _remainingEntries != 0 || _totalExtractedBytes != _declaredTotalBytes)
            {
                throw new InvalidDataException("Incomplete solid pack extraction.");
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && _currentOutStream != null)
            {
                _currentOutStream.Dispose();
                _currentOutStream = null;
            }
            base.Dispose(disposing);
        }
    }

    // Multi-core parallel solid archive unpacker (`PAQMPK1!` / `PAQBLK1!`):
    // Pre-creates all directories and pre-allocates multi-slice files once on the coordinator thread,
    // then decodes independent solid LZMA chunks concurrently across CPU cores with
    // per-slice & per-file CRC32 verification and non-overlapping pre-allocated NTFS range writes.
    internal sealed class ParallelSolidExtractor
    {
        internal sealed class ManifestFileEntry
        {
            public string RelPath;
            public string FullDestPath;
            public long TotalLength;
            public long LastModifiedMs;
            public uint WholeFileCrc32;
            public int SliceCount;
            public long ExtractedBytes;
        }

        internal sealed class SolidBlockRecord
        {
            public long CompRelOffset;
            public long CompLength;
            public long RawBlockLength;
        }

        private sealed class BlockSliceExtractorStream : Stream
        {
            private const int STATE_BLOCK_HEADER = 0;
            private const int STATE_SLICE_HEADER = 1;
            private const int STATE_SLICE_DATA = 2;
            private const int STATE_DONE = 3;

            private readonly ParallelSolidExtractor _owner;
            private readonly ManifestFileEntry[] _files;
            private readonly byte[] _scratch = new byte[24];
            private int _scratchPos = 0;
            private int _state = STATE_BLOCK_HEADER;
            private int _remainingSlices = 0;

            private int _curFileId = -1;
            private long _curFileOffset = 0;
            private long _curSliceRem = 0;
            private uint _curExpectedCrc = 0;
            private uint _curCrc = 0xFFFFFFFFu;
            private FileStream _curStream;
            private bool _curStreamShared = false;
            private readonly Dictionary<int, FileStream> _sharedMultiSliceStreams = new Dictionary<int, FileStream>();

            public BlockSliceExtractorStream(ParallelSolidExtractor owner, ManifestFileEntry[] files)
            {
                _owner = owner;
                _files = files;
            }

            public void ResetForBlock()
            {
                CloseCurrentStream();
                _scratchPos = 0;
                _state = STATE_BLOCK_HEADER;
                _remainingSlices = 0;
            }

            public override bool CanRead { get { return false; } }
            public override bool CanSeek { get { return false; } }
            public override bool CanWrite { get { return true; } }
            public override long Length { get { throw new NotSupportedException(); } }
            public override long Position
            {
                get { throw new NotSupportedException(); }
                set { throw new NotSupportedException(); }
            }

            public override void Flush()
            {
                if (_curStream != null) _curStream.Flush();
            }

            public override int Read(byte[] buffer, int offset, int count) { throw new NotSupportedException(); }
            public override long Seek(long offset, SeekOrigin origin) { throw new NotSupportedException(); }
            public override void SetLength(long value) { throw new NotSupportedException(); }

            public override void Write(byte[] buffer, int offset, int count)
            {
                if (_owner._abortFlag != 0)
                {
                    throw new OperationCanceledException("Parallel extraction aborted due to error on another worker.");
                }

                int cur = offset;
                int rem = count;
                while (rem > 0)
                {
                    if (_state == STATE_BLOCK_HEADER)
                    {
                        int need = 12 - _scratchPos;
                        int take = Math.Min(need, rem);
                        Buffer.BlockCopy(buffer, cur, _scratch, _scratchPos, take);
                        _scratchPos += take;
                        cur += take;
                        rem -= take;

                        if (_scratchPos == 12)
                        {
                            string magic = Encoding.ASCII.GetString(_scratch, 0, 8);
                            if (!string.Equals(magic, "PAQBLK1!", StringComparison.Ordinal))
                            {
                                throw new InvalidDataException("Invalid parallel block magic header.");
                            }
                            _remainingSlices = BitConverter.ToInt32(_scratch, 8);
                            if (_remainingSlices < 0)
                            {
                                throw new InvalidDataException("Negative slice count in parallel block.");
                            }
                            _scratchPos = 0;
                            _state = (_remainingSlices == 0) ? STATE_DONE : STATE_SLICE_HEADER;
                        }
                    }
                    else if (_state == STATE_SLICE_HEADER)
                    {
                        int need = 24 - _scratchPos;
                        int take = Math.Min(need, rem);
                        Buffer.BlockCopy(buffer, cur, _scratch, _scratchPos, take);
                        _scratchPos += take;
                        cur += take;
                        rem -= take;

                        if (_scratchPos == 24)
                        {
                            _curFileId = BitConverter.ToInt32(_scratch, 0);
                            _curFileOffset = BitConverter.ToInt64(_scratch, 4);
                            _curSliceRem = BitConverter.ToInt64(_scratch, 12);
                            _curExpectedCrc = BitConverter.ToUInt32(_scratch, 20);

                            if (_curFileId < 0 || _curFileId >= _files.Length)
                            {
                                throw new InvalidDataException("Out-of-range file ID in parallel block slice.");
                            }
                            ManifestFileEntry f = _files[_curFileId];
                            if (_curFileOffset < 0 || _curSliceRem < 0 || (_curFileOffset + _curSliceRem) > f.TotalLength)
                            {
                                throw new InvalidDataException("Invalid file slice bounds in parallel block.");
                            }

                            _scratchPos = 0;
                            _curCrc = 0xFFFFFFFFu;
                            if (_curSliceRem == 0)
                            {
                                FinishCurrentSlice();
                            }
                            else
                            {
                                OpenCurrentSlice(f);
                                _state = STATE_SLICE_DATA;
                            }
                        }
                    }
                    else if (_state == STATE_SLICE_DATA)
                    {
                        int take = (int)Math.Min((long)rem, _curSliceRem);
                        _curStream.Write(buffer, cur, take);
                        _curCrc = Crc32Calculator.Update(_curCrc, buffer, cur, take);
                        _curSliceRem -= take;
                        cur += take;
                        rem -= take;

                        Interlocked.Add(ref _files[_curFileId].ExtractedBytes, (long)take);
                        _owner.AddExtractedBytes(take);

                        if (_curSliceRem == 0)
                        {
                            FinishCurrentSlice();
                        }
                    }
                    else
                    {
                        throw new InvalidDataException("Unexpected trailing bytes after PAQBLK1! block end.");
                    }
                }
            }

            private void OpenCurrentSlice(ManifestFileEntry f)
            {
                if (f.SliceCount <= 1)
                {
                    _curStreamShared = false;
                    _curStream = new FileStream(
                        f.FullDestPath,
                        FileMode.Create,
                        FileAccess.Write,
                        FileShare.None,
                        262144,
                        FileOptions.SequentialScan);
                    if (f.TotalLength > 0)
                    {
                        _curStream.SetLength(f.TotalLength);
                    }
                    if (_curFileOffset > 0)
                    {
                        _curStream.Seek(_curFileOffset, SeekOrigin.Begin);
                    }
                }
                else
                {
                    FileStream sharedFs;
                    if (!_sharedMultiSliceStreams.TryGetValue(_curFileId, out sharedFs))
                    {
                        sharedFs = new FileStream(
                            f.FullDestPath,
                            FileMode.Open,
                            FileAccess.Write,
                            FileShare.ReadWrite,
                            262144,
                            FileOptions.None);
                        _sharedMultiSliceStreams[_curFileId] = sharedFs;
                    }
                    else
                    {
                        sharedFs.Flush();
                    }
                    _curStreamShared = true;
                    _curStream = sharedFs;
                    _curStream.Seek(_curFileOffset, SeekOrigin.Begin);
                }
            }

            private void FinishCurrentSlice()
            {
                CloseCurrentStream();
                uint actualCrc = _curCrc ^ 0xFFFFFFFFu;
                ManifestFileEntry f = _files[_curFileId];
                if (actualCrc != _curExpectedCrc)
                {
                    throw new InvalidDataException(
                        String.Format("Slice CRC32 mismatch on {0} (offset {1})", f.RelPath, _curFileOffset));
                }
                if (f.SliceCount == 1 && actualCrc != f.WholeFileCrc32)
                {
                    throw new InvalidDataException(
                        String.Format("Whole-file CRC32 mismatch on {0} ({1:X8} != {2:X8})", f.RelPath, actualCrc, f.WholeFileCrc32));
                }
                if (f.SliceCount <= 1 && f.LastModifiedMs > 0)
                {
                    ApplyTimestampSafe(f.FullDestPath, f.LastModifiedMs);
                }
                _remainingSlices--;
                _scratchPos = 0;
                _state = (_remainingSlices == 0) ? STATE_DONE : STATE_SLICE_HEADER;
            }

            public void CompleteBlockVerify()
            {
                CloseCurrentStream();
                if (_state != STATE_DONE || _remainingSlices != 0)
                {
                    throw new InvalidDataException("Incomplete parallel solid block extraction.");
                }
            }

            private void CloseCurrentStream()
            {
                if (_curStream != null)
                {
                    if (_curStreamShared)
                    {
                        _curStream.Flush();
                    }
                    else
                    {
                        _curStream.Dispose();
                    }
                    _curStream = null;
                    _curStreamShared = false;
                }
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing)
                {
                    CloseCurrentStream();
                    foreach (KeyValuePair<int, FileStream> kv in _sharedMultiSliceStreams)
                    {
                        try { kv.Value.Dispose(); } catch { }
                    }
                    _sharedMultiSliceStreams.Clear();
                }
                base.Dispose(disposing);
            }
        }

        private readonly string _setupExePath;
        private readonly PayloadDescriptor _desc;
        private readonly string _installDir;
        private readonly string _rootPrefix;
        private readonly Action<int, string> _onProgress;

        private long _declaredTotalBytes = 0;
        private long _totalExtractedBytes = 0;
        private int _lastReportedPct = 12;
        private volatile int _abortFlag = 0;
        private readonly object _errLock = new object();
        private Exception _firstError = null;
        private readonly List<string> _extractedRelativePaths = new List<string>();

        public List<string> ExtractedRelativePaths
        {
            get { return _extractedRelativePaths; }
        }

        public ParallelSolidExtractor(
            string setupExePath,
            PayloadDescriptor desc,
            string installDir,
            Action<int, string> onProgress)
        {
            _setupExePath = setupExePath;
            _desc = desc;
            _installDir = installDir;
            string prefix = Path.GetFullPath(installDir);
            if (!prefix.EndsWith(Path.DirectorySeparatorChar.ToString()))
            {
                prefix += Path.DirectorySeparatorChar;
            }
            _rootPrefix = prefix;
            _onProgress = onProgress;
        }

        private static void ReadExact(Stream s, byte[] buf, int count)
        {
            int pos = 0;
            while (pos < count)
            {
                int n = s.Read(buf, pos, count - pos);
                if (n <= 0) throw new EndOfStreamException("Unexpected EOF while reading PAQMPK1 header.");
                pos += n;
            }
        }

        private static void ApplyTimestampSafe(string fullPath, long lastModifiedMs)
        {
            if (lastModifiedMs <= 0 || string.IsNullOrEmpty(fullPath)) return;
            try
            {
                DateTime epoch = new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc);
                File.SetLastWriteTimeUtc(fullPath, epoch.AddMilliseconds(lastModifiedMs));
            }
            catch
            {
            }
        }

        private void AddExtractedBytes(int delta)
        {
            long cur = Interlocked.Add(ref _totalExtractedBytes, (long)delta);
            if (_onProgress == null || _declaredTotalBytes <= 0) return;
            int pct = 12 + (int)((cur * 78L) / _declaredTotalBytes);
            if (pct < 12) pct = 12;
            if (pct > 90) pct = 90;

            int prev = _lastReportedPct;
            if (pct > prev)
            {
                if (Interlocked.CompareExchange(ref _lastReportedPct, pct, prev) == prev)
                {
                    _onProgress(pct, "正在解压程序文件...");
                }
            }
        }

        public long ExtractAll()
        {
            ManifestFileEntry[] files;
            SolidBlockRecord[] blocks;
            long blocksDataStart;

            using (FileStream fs = new FileStream(
                _setupExePath,
                FileMode.Open,
                FileAccess.Read,
                FileShare.ReadWrite,
                65536,
                FileOptions.SequentialScan))
            using (EmbeddedPayloadStream sub = new EmbeddedPayloadStream(fs, _desc.PayloadOffset, _desc.PayloadLength))
            {
                byte[] hdr = new byte[24];
                ReadExact(sub, hdr, 24);
                string magic = Encoding.ASCII.GetString(hdr, 0, 8);
                if (!string.Equals(magic, "PAQMPK1!", StringComparison.Ordinal))
                {
                    throw new InvalidDataException("Invalid PAQMPK1 master header magic.");
                }
                int fileCount = BitConverter.ToInt32(hdr, 8);
                _declaredTotalBytes = BitConverter.ToInt64(hdr, 12);
                int blockCount = BitConverter.ToInt32(hdr, 20);
                if (fileCount < 0 || _declaredTotalBytes < 0 || blockCount < 0)
                {
                    throw new InvalidDataException("Corrupted counts in PAQMPK1 master header.");
                }

                files = new ManifestFileEntry[fileCount];
                HashSet<string> uniqueDirs = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                byte[] metaBuf = new byte[24];

                for (int i = 0; i < fileCount; i++)
                {
                    ReadExact(sub, metaBuf, 4);
                    int pathLen = BitConverter.ToInt32(metaBuf, 0);
                    if (pathLen <= 0 || pathLen > 4096)
                    {
                        throw new InvalidDataException("Invalid manifest path length in PAQMPK1.");
                    }
                    byte[] pathBytes = new byte[pathLen];
                    ReadExact(sub, pathBytes, pathLen);
                    string relPath = Encoding.UTF8.GetString(pathBytes, 0, pathLen);
                    string relNative = relPath.Replace('/', Path.DirectorySeparatorChar);
                    string fullDest = Path.GetFullPath(Path.Combine(_installDir, relNative));
                    if (!fullDest.StartsWith(_rootPrefix, StringComparison.OrdinalIgnoreCase))
                    {
                        throw new InvalidDataException("Blocked path traversal entry in PAQMPK1 manifest.");
                    }
                    _extractedRelativePaths.Add(fullDest.Substring(_rootPrefix.Length));

                    ReadExact(sub, metaBuf, 24);
                    ManifestFileEntry entry = new ManifestFileEntry();
                    entry.RelPath = relPath;
                    entry.FullDestPath = fullDest;
                    entry.TotalLength = BitConverter.ToInt64(metaBuf, 0);
                    entry.LastModifiedMs = BitConverter.ToInt64(metaBuf, 8);
                    entry.WholeFileCrc32 = BitConverter.ToUInt32(metaBuf, 16);
                    entry.SliceCount = BitConverter.ToInt32(metaBuf, 20);
                    if (entry.TotalLength < 0 || entry.SliceCount < 0)
                    {
                        throw new InvalidDataException("Invalid file metadata in PAQMPK1 manifest.");
                    }
                    files[i] = entry;

                    string parentDir = Path.GetDirectoryName(fullDest);
                    if (!string.IsNullOrEmpty(parentDir))
                    {
                        uniqueDirs.Add(parentDir);
                    }
                }

                blocks = new SolidBlockRecord[blockCount];
                for (int b = 0; b < blockCount; b++)
                {
                    ReadExact(sub, metaBuf, 24);
                    SolidBlockRecord rec = new SolidBlockRecord();
                    rec.CompRelOffset = BitConverter.ToInt64(metaBuf, 0);
                    rec.CompLength = BitConverter.ToInt64(metaBuf, 8);
                    rec.RawBlockLength = BitConverter.ToInt64(metaBuf, 16);
                    if (rec.CompRelOffset < 0 || rec.CompLength < 13 || rec.RawBlockLength < 12)
                    {
                        throw new InvalidDataException("Invalid block directory record in PAQMPK1.");
                    }
                    blocks[b] = rec;
                }

                blocksDataStart = _desc.PayloadOffset + sub.Position;
                long payloadEnd = _desc.PayloadOffset + _desc.PayloadLength;
                for (int b = 0; b < blockCount; b++)
                {
                    if (blocksDataStart + blocks[b].CompRelOffset + blocks[b].CompLength > payloadEnd)
                    {
                        throw new InvalidDataException("PAQMPK1 block exceeds payload bounds.");
                    }
                }

                // 1. Pre-create all unique directories once on coordinator thread (zero worker dir contention)
                foreach (string dir in uniqueDirs)
                {
                    if (!Directory.Exists(dir))
                    {
                        Directory.CreateDirectory(dir);
                    }
                }

                // 2. Create 0-byte files and pre-allocate multi-slice files to exact final length
                for (int i = 0; i < fileCount; i++)
                {
                    ManifestFileEntry entry = files[i];
                    if (entry.SliceCount == 0 || entry.TotalLength == 0)
                    {
                        using (FileStream zeroFs = new FileStream(entry.FullDestPath, FileMode.Create, FileAccess.Write, FileShare.None))
                        {
                        }
                        ApplyTimestampSafe(entry.FullDestPath, entry.LastModifiedMs);
                    }
                    else if (entry.SliceCount > 1)
                    {
                        using (FileStream preFs = new FileStream(entry.FullDestPath, FileMode.Create, FileAccess.Write, FileShare.ReadWrite))
                        {
                            preFs.SetLength(entry.TotalLength);
                        }
                    }
                }
            }

            if (blocks.Length == 0)
            {
                if (_declaredTotalBytes != 0)
                {
                    throw new InvalidDataException("Empty block table with non-zero declared bytes.");
                }
                return 0;
            }

            // 3. Launch parallel LZMA block workers across CPU cores
            int nextBlockIndex = 0;
            int workerCount = Math.Min(blocks.Length, Math.Max(2, Environment.ProcessorCount));
            Thread[] workers = new Thread[workerCount];

            for (int w = 0; w < workerCount; w++)
            {
                Thread t = new Thread(delegate()
                {
                    try
                    {
                        using (FileStream workerFs = new FileStream(
                            _setupExePath,
                            FileMode.Open,
                            FileAccess.Read,
                            FileShare.ReadWrite,
                            65536,
                            FileOptions.SequentialScan))
                        using (BlockSliceExtractorStream sliceStream = new BlockSliceExtractorStream(this, files))
                        {
                            LzmaDecoder decoder = new LzmaDecoder();
                            byte[] lzmaHdr = new byte[13];

                            while (_abortFlag == 0)
                            {
                                int blkIdx = Interlocked.Increment(ref nextBlockIndex) - 1;
                                if (blkIdx >= blocks.Length) break;

                                SolidBlockRecord blk = blocks[blkIdx];
                                workerFs.Seek(blocksDataStart + blk.CompRelOffset, SeekOrigin.Begin);
                                ReadExact(workerFs, lzmaHdr, 13);

                                long hdrOutSize = BitConverter.ToInt64(lzmaHdr, 5);
                                if (hdrOutSize >= 0 && hdrOutSize != blk.RawBlockLength)
                                {
                                    throw new InvalidDataException("Block LZMA header size mismatch.");
                                }

                                sliceStream.ResetForBlock();
                                decoder.SetDecoderProperties(lzmaHdr);
                                decoder.Code(workerFs, sliceStream, blk.RawBlockLength, blk.CompLength - 13L);
                                sliceStream.CompleteBlockVerify();
                            }
                        }
                    }
                    catch (Exception ex)
                    {
                        lock (_errLock)
                        {
                            if (_firstError == null)
                            {
                                _firstError = ex;
                            }
                        }
                        _abortFlag = 1;
                    }
                });
                t.IsBackground = true;
                t.Name = String.Format("PhonAcqUnpack-{0}", w);
                workers[w] = t;
                t.Start();
            }

            for (int w = 0; w < workerCount; w++)
            {
                workers[w].Join();
            }

            if (_firstError != null)
            {
                throw new InvalidDataException("安装文件解压校验失败: " + _firstError.Message, _firstError);
            }

            long actualTotal = Interlocked.Read(ref _totalExtractedBytes);
            if (actualTotal != _declaredTotalBytes)
            {
                throw new InvalidDataException("Incomplete parallel archive byte count.");
            }

            // 4. Verify per-file extracted byte completeness, WholeFileCrc32, and stamp final LastWriteTimeUtc on multi-slice files
            byte[] wholeCrcBuf = null;
            for (int i = 0; i < files.Length; i++)
            {
                ManifestFileEntry f = files[i];
                long fileBytes = Interlocked.Read(ref f.ExtractedBytes);
                if (fileBytes != f.TotalLength)
                {
                    throw new InvalidDataException(
                        String.Format("Incomplete file extraction for {0} ({1} != {2})", f.RelPath, fileBytes, f.TotalLength));
                }
                if (f.SliceCount > 1 && f.TotalLength > 0)
                {
                    if (wholeCrcBuf == null) wholeCrcBuf = new byte[65536];
                    uint crc = 0xFFFFFFFFu;
                    using (FileStream verifyFs = new FileStream(
                        f.FullDestPath,
                        FileMode.Open,
                        FileAccess.Read,
                        FileShare.Read,
                        65536,
                        FileOptions.SequentialScan))
                    {
                        int n;
                        while ((n = verifyFs.Read(wholeCrcBuf, 0, wholeCrcBuf.Length)) > 0)
                        {
                            crc = Crc32Calculator.Update(crc, wholeCrcBuf, 0, n);
                        }
                    }
                    uint actualWholeCrc = crc ^ 0xFFFFFFFFu;
                    if (actualWholeCrc != f.WholeFileCrc32)
                    {
                        throw new InvalidDataException(
                            String.Format("Whole-file CRC32 mismatch on {0} ({1:X8} != {2:X8})", f.RelPath, actualWholeCrc, f.WholeFileCrc32));
                    }
                }
                if (f.SliceCount > 1 && f.LastModifiedMs > 0)
                {
                    ApplyTimestampSafe(f.FullDestPath, f.LastModifiedMs);
                }
            }

            return actualTotal;
        }
    }

    internal static class InstallerEngine
    {
        public const string APP_NAME = "PhonAcq";
        public const string PUBLISHER = "KasumiKitsune";
        public const string UNINSTALL_REG_SUBKEY = @"Software\Microsoft\Windows\CurrentVersion\Uninstall\PhonAcq";
        public const string MANIFEST_FILE_NAME = "install-manifest.txt";
        public static readonly byte[] TRAILER_MAGIC_ZIP = Encoding.ASCII.GetBytes("PAQSETUP");
        public static readonly byte[] TRAILER_MAGIC_LZMA = Encoding.ASCII.GetBytes("PAQSETL2");
        public static readonly byte[] TRAILER_MAGIC_MULTI_LZMA = Encoding.ASCII.GetBytes("PAQSETM3");
        private static readonly string[] LEGACY_OWNED_FILES = new string[]
        {
            "PhonAcq.exe",
            "PhonAcq.ico",
            "Uninstall-PhonAcq.exe",
            MANIFEST_FILE_NAME
        };
        private static readonly string[] LEGACY_OWNED_SUBDIRS = new string[]
        {
            "app",
            "runtime",
            "lib"
        };

        public static string NormalizeDirPath(string path)
        {
            if (string.IsNullOrWhiteSpace(path)) return "";
            try
            {
                string full = Path.GetFullPath(path.Trim());
                return full.TrimEnd('\\', '/');
            }
            catch
            {
                return "";
            }
        }

        private static void AddProtectedPath(HashSet<string> protectedDirs, string rawPath)
        {
            string norm = NormalizeDirPath(rawPath);
            if (!string.IsNullOrEmpty(norm))
            {
                protectedDirs.Add(norm);
            }
        }

        public static bool IsProtectedRootOrUserFolder(string path)
        {
            if (string.IsNullOrWhiteSpace(path)) return true;
            string full;
            string root;
            try
            {
                full = Path.GetFullPath(path.Trim());
                root = Path.GetPathRoot(full);
            }
            catch
            {
                return true;
            }

            if (string.IsNullOrEmpty(root)) return true;
            string fullNorm = full.TrimEnd('\\', '/');
            string rootNorm = root.TrimEnd('\\', '/');
            if (string.IsNullOrEmpty(fullNorm) || string.Equals(fullNorm, rootNorm, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }

            HashSet<string> protectedDirs = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

            Environment.SpecialFolder[] specialFolders = new Environment.SpecialFolder[]
            {
                Environment.SpecialFolder.UserProfile,
                Environment.SpecialFolder.Desktop,
                Environment.SpecialFolder.DesktopDirectory,
                Environment.SpecialFolder.CommonDesktopDirectory,
                Environment.SpecialFolder.MyDocuments,
                Environment.SpecialFolder.CommonDocuments,
                Environment.SpecialFolder.Windows,
                Environment.SpecialFolder.System,
                Environment.SpecialFolder.SystemX86,
                Environment.SpecialFolder.ProgramFiles,
                Environment.SpecialFolder.ProgramFilesX86,
                Environment.SpecialFolder.ApplicationData,
                Environment.SpecialFolder.LocalApplicationData,
                Environment.SpecialFolder.CommonApplicationData,
                Environment.SpecialFolder.MyPictures,
                Environment.SpecialFolder.MyMusic,
                Environment.SpecialFolder.MyVideos,
                Environment.SpecialFolder.StartMenu,
                Environment.SpecialFolder.Programs
            };

            for (int i = 0; i < specialFolders.Length; i++)
            {
                try
                {
                    AddProtectedPath(protectedDirs, Environment.GetFolderPath(specialFolders[i]));
                }
                catch
                {
                }
            }

            string userProfile = "";
            try { userProfile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile); } catch { }
            if (string.IsNullOrEmpty(userProfile)) userProfile = Environment.GetEnvironmentVariable("USERPROFILE");
            if (!string.IsNullOrEmpty(userProfile))
            {
                AddProtectedPath(protectedDirs, userProfile);
                AddProtectedPath(protectedDirs, Path.Combine(userProfile, "Downloads"));
                AddProtectedPath(protectedDirs, Path.Combine(userProfile, "Desktop"));
                AddProtectedPath(protectedDirs, Path.Combine(userProfile, "Documents"));
                AddProtectedPath(protectedDirs, Path.Combine(userProfile, "AppData"));
            }

            try
            {
                using (RegistryKey shellFolders = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders"))
                {
                    if (shellFolders != null)
                    {
                        string dlRaw = shellFolders.GetValue("{374DE290-123F-4565-9164-39C4925E467B}") as string;
                        if (!string.IsNullOrEmpty(dlRaw))
                        {
                            AddProtectedPath(protectedDirs, Environment.ExpandEnvironmentVariables(dlRaw));
                        }
                    }
                }
            }
            catch
            {
            }

            string localAppData = "";
            try { localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData); } catch { }
            if (string.IsNullOrEmpty(localAppData)) localAppData = Environment.GetEnvironmentVariable("LOCALAPPDATA");
            if (!string.IsNullOrEmpty(localAppData))
            {
                AddProtectedPath(protectedDirs, localAppData);
                AddProtectedPath(protectedDirs, Path.Combine(localAppData, "Programs"));
                string appDataRoot = Path.GetDirectoryName(localAppData.TrimEnd('\\', '/'));
                if (!string.IsNullOrEmpty(appDataRoot))
                {
                    AddProtectedPath(protectedDirs, appDataRoot);
                }
            }

            string[] envNames = new string[] { "APPDATA", "ProgramFiles", "ProgramFiles(x86)", "ProgramW6432", "SystemRoot", "WINDIR" };
            for (int i = 0; i < envNames.Length; i++)
            {
                AddProtectedPath(protectedDirs, Environment.GetEnvironmentVariable(envNames[i]));
            }

            return protectedDirs.Contains(fullNorm);
        }

        private static bool HasPhonAcqInstallMarker(string fullDir)
        {
            if (string.IsNullOrEmpty(fullDir)) return false;
            return File.Exists(Path.Combine(fullDir, MANIFEST_FILE_NAME)) ||
                   File.Exists(Path.Combine(fullDir, "PhonAcq.exe"));
        }

        private static bool IsDirectoryEmpty(string dir)
        {
            if (string.IsNullOrEmpty(dir) || !Directory.Exists(dir)) return true;
            try
            {
                using (IEnumerator<string> en = Directory.EnumerateFileSystemEntries(dir).GetEnumerator())
                {
                    return !en.MoveNext();
                }
            }
            catch
            {
                return false;
            }
        }

        private static bool IsReparsePoint(string path)
        {
            try
            {
                FileAttributes attrs = File.GetAttributes(path);
                return (attrs & FileAttributes.ReparsePoint) != 0;
            }
            catch
            {
                return false;
            }
        }

        public static bool IsValidPhonAcqInstallDir(string dir)
        {
            string full = NormalizeDirPath(dir);
            if (string.IsNullOrEmpty(full) || !Directory.Exists(full)) return false;
            if (IsProtectedRootOrUserFolder(full)) return false;
            return HasPhonAcqInstallMarker(full);
        }

        public static string ResolveUninstallDir(string detectedDir, string selfExePath)
        {
            if (IsValidPhonAcqInstallDir(detectedDir))
            {
                return NormalizeDirPath(detectedDir);
            }
            if (!string.IsNullOrEmpty(selfExePath))
            {
                string exeDir = Path.GetDirectoryName(selfExePath);
                if (IsValidPhonAcqInstallDir(exeDir))
                {
                    return NormalizeDirPath(exeDir);
                }
            }
            return "";
        }

        public static string ResolveSafeInstallDir(string rawInstallDir)
        {
            if (string.IsNullOrWhiteSpace(rawInstallDir))
            {
                throw new InvalidOperationException("安装目录不能为空，请选择有效的安装文件夹。");
            }
            string fullDir = NormalizeDirPath(rawInstallDir);
            if (string.IsNullOrEmpty(fullDir))
            {
                throw new InvalidOperationException("安装路径格式无效，请重新选择安装目录。");
            }
            if (IsProtectedRootOrUserFolder(fullDir))
            {
                throw new InvalidOperationException("不能直接安装到磁盘根目录、系统目录或用户公共文件夹根目录，请在路径末尾添加 \\PhonAcq 子目录。");
            }
            if (Directory.Exists(fullDir) && !IsDirectoryEmpty(fullDir) && !HasPhonAcqInstallMarker(fullDir))
            {
                fullDir = Path.Combine(fullDir, APP_NAME);
                if (IsProtectedRootOrUserFolder(fullDir) ||
                    (Directory.Exists(fullDir) && !IsDirectoryEmpty(fullDir) && !HasPhonAcqInstallMarker(fullDir)))
                {
                    throw new InvalidOperationException("目标目录非空且不包含现有的 PhonAcq 安装，请选择空目录或新建独立的 PhonAcq 文件夹。");
                }
            }
            return fullDir;
        }

        private static void WriteInstallManifest(string fullInstallDir, IEnumerable<string> relativePaths)
        {
            string rootPrefix = fullInstallDir + Path.DirectorySeparatorChar;
            HashSet<string> unique = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (string rawRel in relativePaths)
            {
                if (string.IsNullOrWhiteSpace(rawRel)) continue;
                string rel = rawRel.Trim().Replace('/', Path.DirectorySeparatorChar).TrimStart(Path.DirectorySeparatorChar);
                if (string.IsNullOrEmpty(rel) || Path.IsPathRooted(rel)) continue;
                string full = Path.GetFullPath(Path.Combine(fullInstallDir, rel));
                if (!full.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) continue;
                unique.Add(full.Substring(rootPrefix.Length));
            }
            List<string> sorted = new List<string>(unique);
            sorted.Sort(StringComparer.OrdinalIgnoreCase);
            string manifestPath = Path.Combine(fullInstallDir, MANIFEST_FILE_NAME);
            File.WriteAllLines(manifestPath, sorted.ToArray(), new UTF8Encoding(false));
        }

        private static void RecordAncestorSubdirs(string fileFullPath, string fullInstallDir, string rootPrefix, HashSet<string> candidateDirs)
        {
            string cur = Path.GetDirectoryName(fileFullPath);
            while (!string.IsNullOrEmpty(cur))
            {
                string norm = cur.TrimEnd('\\', '/');
                if (string.Equals(norm, fullInstallDir, StringComparison.OrdinalIgnoreCase)) break;
                if (!norm.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) break;
                candidateDirs.Add(norm);
                cur = Path.GetDirectoryName(norm);
            }
        }

        private static void TryDeleteEmptySubdirsBottomUp(string rootPrefix, IEnumerable<string> candidateDirs)
        {
            List<string> sorted = new List<string>();
            HashSet<string> seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (string d in candidateDirs)
            {
                if (string.IsNullOrEmpty(d)) continue;
                string norm = d.TrimEnd('\\', '/');
                if (!norm.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) continue;
                if (seen.Add(norm)) sorted.Add(norm);
            }
            sorted.Sort(delegate(string a, string b) { return b.Length.CompareTo(a.Length); });
            for (int i = 0; i < sorted.Count; i++)
            {
                string dir = sorted[i];
                if (Directory.Exists(dir) && !IsReparsePoint(dir) && IsDirectoryEmpty(dir))
                {
                    try { Directory.Delete(dir, false); } catch { }
                }
            }
        }

        private static void DeleteLegacyOwnedSubdirSafe(string fullInstallDir, string rootPrefix, string subDirName, string fullSelfExe)
        {
            string subFull = Path.GetFullPath(Path.Combine(fullInstallDir, subDirName)).TrimEnd('\\', '/');
            if (!subFull.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) return;
            if (!Directory.Exists(subFull) || IsReparsePoint(subFull)) return;

            Stack<string> walk = new Stack<string>();
            List<string> dirsToClean = new List<string>();
            walk.Push(subFull);

            while (walk.Count > 0)
            {
                string cur = walk.Pop();
                if (!cur.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) continue;
                if (!Directory.Exists(cur) || IsReparsePoint(cur)) continue;
                dirsToClean.Add(cur);

                try
                {
                    string[] files = Directory.GetFiles(cur);
                    for (int i = 0; i < files.Length; i++)
                    {
                        string f = Path.GetFullPath(files[i]);
                        if (!f.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) continue;
                        if (!string.IsNullOrEmpty(fullSelfExe) && string.Equals(f, fullSelfExe, StringComparison.OrdinalIgnoreCase)) continue;
                        try { File.Delete(f); } catch { }
                    }
                }
                catch
                {
                }

                try
                {
                    string[] children = Directory.GetDirectories(cur);
                    for (int i = 0; i < children.Length; i++)
                    {
                        string child = Path.GetFullPath(children[i]).TrimEnd('\\', '/');
                        if (!child.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) continue;
                        if (!IsReparsePoint(child)) walk.Push(child);
                    }
                }
                catch
                {
                }
            }

            TryDeleteEmptySubdirsBottomUp(rootPrefix, dirsToClean);
        }

        public static PayloadDescriptor ReadPayloadDescriptor(string exePath, string fallbackVersion)
        {
            FileInfo fi = new FileInfo(exePath);
            if (!fi.Exists || fi.Length < 64) return null;

            using (FileStream fs = new FileStream(exePath, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
            {
                fs.Seek(-32, SeekOrigin.End);
                byte[] trailer = new byte[32];
                int read = fs.Read(trailer, 0, 32);
                if (read != 32) return null;

                bool isZipMagic = true;
                bool isLzmaMagic = true;
                bool isMultiLzmaMagic = true;
                for (int i = 0; i < 8; i++)
                {
                    if (trailer[i] != TRAILER_MAGIC_ZIP[i]) isZipMagic = false;
                    if (trailer[i] != TRAILER_MAGIC_LZMA[i]) isLzmaMagic = false;
                    if (trailer[i] != TRAILER_MAGIC_MULTI_LZMA[i]) isMultiLzmaMagic = false;
                }
                if (!isZipMagic && !isLzmaMagic && !isMultiLzmaMagic) return null;

                long payloadOffset = BitConverter.ToInt64(trailer, 8);
                long payloadLength = BitConverter.ToInt64(trailer, 16);
                long stubLength = BitConverter.ToInt64(trailer, 24);
                if (payloadOffset <= 0 || payloadLength <= 0 || payloadOffset + payloadLength + 32 > fi.Length)
                {
                    return null;
                }

                PayloadDescriptor desc = new PayloadDescriptor();
                desc.PayloadOffset = payloadOffset;
                desc.PayloadLength = payloadLength;
                desc.StubLength = stubLength > 0 ? stubLength : payloadOffset;
                desc.AppVersion = fallbackVersion;
                if (isMultiLzmaMagic)
                {
                    desc.Format = PayloadFormat.MultiSolidLzma;
                }
                else if (isLzmaMagic)
                {
                    desc.Format = PayloadFormat.SingleSolidLzma;
                }
                else
                {
                    desc.Format = PayloadFormat.ZipLegacy;
                }
                return desc;
            }
        }

        public static void DetectExistingInstallation(
            out string existingDir,
            out string existingVersion,
            out List<string> legacyMsiProductCodes)
        {
            existingDir = null;
            existingVersion = null;
            legacyMsiProductCodes = new List<string>();

            try
            {
                using (RegistryKey key = Registry.CurrentUser.OpenSubKey(UNINSTALL_REG_SUBKEY))
                {
                    if (key != null)
                    {
                        string loc = key.GetValue("InstallLocation") as string;
                        string ver = key.GetValue("DisplayVersion") as string;
                        if (!string.IsNullOrEmpty(loc)) existingDir = loc;
                        if (!string.IsNullOrEmpty(ver)) existingVersion = ver;
                    }
                }
            }
            catch
            {
            }

            try
            {
                using (RegistryKey uninstallRoot = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Uninstall"))
                {
                    if (uninstallRoot != null)
                    {
                        foreach (string subName in uninstallRoot.GetSubKeyNames())
                        {
                            if (string.Equals(subName, APP_NAME, StringComparison.OrdinalIgnoreCase)) continue;
                            using (RegistryKey sub = uninstallRoot.OpenSubKey(subName))
                            {
                                if (sub == null) continue;
                                string dispName = sub.GetValue("DisplayName") as string;
                                if (!string.Equals(dispName, APP_NAME, StringComparison.OrdinalIgnoreCase)) continue;

                                string uninst = sub.GetValue("UninstallString") as string;
                                string loc = sub.GetValue("InstallLocation") as string;
                                string ver = sub.GetValue("DisplayVersion") as string;

                                if (string.IsNullOrEmpty(existingVersion) && !string.IsNullOrEmpty(ver))
                                {
                                    existingVersion = ver;
                                }
                                if (string.IsNullOrEmpty(existingDir) && !string.IsNullOrEmpty(loc))
                                {
                                    existingDir = loc.TrimEnd('\\');
                                }

                                Guid parsedProductCode;
                                if (!string.IsNullOrEmpty(uninst) &&
                                    uninst.IndexOf("MsiExec", StringComparison.OrdinalIgnoreCase) >= 0 &&
                                    Guid.TryParseExact(subName, "B", out parsedProductCode))
                                {
                                    legacyMsiProductCodes.Add(parsedProductCode.ToString("B").ToUpperInvariant());
                                }
                            }
                        }
                    }
                }
            }
            catch
            {
            }

            if (string.IsNullOrEmpty(existingDir))
            {
                string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
                string modernDefault = Path.Combine(localAppData, "Programs", APP_NAME);
                string legacyMsiDefault = Path.Combine(localAppData, APP_NAME);

                if (File.Exists(Path.Combine(modernDefault, "PhonAcq.exe")))
                {
                    existingDir = modernDefault;
                }
                else if (File.Exists(Path.Combine(legacyMsiDefault, "PhonAcq.exe")))
                {
                    existingDir = legacyMsiDefault;
                }
            }
        }

        public static string GetDefaultInstallDir(string detectedDir)
        {
            if (!string.IsNullOrEmpty(detectedDir))
            {
                return detectedDir;
            }
            string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            return Path.Combine(localAppData, "Programs", APP_NAME);
        }

        public static void StopRunningPhonAcqProcesses()
        {
            int selfPid = Process.GetCurrentProcess().Id;
            try
            {
                Process[] procs = Process.GetProcessesByName("PhonAcq");
                foreach (Process p in procs)
                {
                    try
                    {
                        if (p.Id == selfPid) continue;
                        if (p.CloseMainWindow())
                        {
                            if (p.WaitForExit(2200)) continue;
                        }
                        if (!p.HasExited)
                        {
                            p.Kill();
                            p.WaitForExit(2000);
                        }
                    }
                    catch
                    {
                    }
                    finally
                    {
                        p.Dispose();
                    }
                }
            }
            catch
            {
            }
        }

        public static void CleanupLegacyPerUserMsi(List<string> productCodes)
        {
            if (productCodes == null || productCodes.Count == 0) return;
            string msiexecPath = Path.Combine(Environment.SystemDirectory, "msiexec.exe");
            foreach (string code in productCodes)
            {
                Guid parsedCode;
                if (string.IsNullOrEmpty(code) || !Guid.TryParseExact(code.Trim(), "B", out parsedCode))
                {
                    continue;
                }
                string safeCode = parsedCode.ToString("B").ToUpperInvariant();
                try
                {
                    ProcessStartInfo psi = new ProcessStartInfo();
                    psi.FileName = msiexecPath;
                    psi.Arguments = String.Format("/x {0} /qn /norestart", safeCode);
                    psi.CreateNoWindow = true;
                    psi.UseShellExecute = false;
                    using (Process p = Process.Start(psi))
                    {
                        if (p != null) p.WaitForExit(15000);
                    }
                }
                catch
                {
                }
            }
        }

        /// <summary>
        /// PhonAcq intentionally does NOT associate .teproj (which belongs to PhonTracer).
        /// If an earlier PhonAcq build wrote a PhonAcq.teproj key, clean only that entry without touching PhonTracer.
        /// </summary>
        public static void CleanupLegacyPhonAcqTeprojAssociation()
        {
            try
            {
                bool changed = false;
                using (RegistryKey progKey = Registry.CurrentUser.OpenSubKey(@"Software\Classes\PhonAcq.teproj"))
                {
                    if (progKey != null) changed = true;
                }
                if (changed)
                {
                    Registry.CurrentUser.DeleteSubKeyTree(@"Software\Classes\PhonAcq.teproj", false);
                }

                bool removeDotKey = false;
                using (RegistryKey extKey = Registry.CurrentUser.OpenSubKey(@"Software\Classes\.teproj", false))
                {
                    if (extKey != null)
                    {
                        string cur = extKey.GetValue("") as string;
                        if (string.Equals(cur, "PhonAcq.teproj", StringComparison.OrdinalIgnoreCase))
                        {
                            removeDotKey = true;
                        }
                    }
                }
                if (removeDotKey)
                {
                    Registry.CurrentUser.DeleteSubKeyTree(@"Software\Classes\.teproj", false);
                    changed = true;
                }

                if (changed)
                {
                    NativeMethods.SHChangeNotify(NativeMethods.SHCNE_ASSOCCHANGED, NativeMethods.SHCNF_IDLIST, IntPtr.Zero, IntPtr.Zero);
                }
            }
            catch
            {
            }
        }

        public static bool CreateShortcut(
            string shortcutPath,
            string targetExe,
            string workingDir,
            string description,
            out string errorMessage)
        {
            errorMessage = null;
            if (Thread.CurrentThread.GetApartmentState() == ApartmentState.STA)
            {
                return CreateShortcutStaCore(shortcutPath, targetExe, workingDir, description, out errorMessage);
            }

            bool ok = false;
            string staErr = null;
            Thread staThread = new Thread(delegate()
            {
                ok = CreateShortcutStaCore(shortcutPath, targetExe, workingDir, description, out staErr);
            });
            staThread.IsBackground = true;
            staThread.SetApartmentState(ApartmentState.STA);
            staThread.Start();
            if (!staThread.Join(5000))
            {
                errorMessage = "创建快捷方式超时";
                return false;
            }
            errorMessage = staErr;
            return ok;
        }

        private static bool CreateShortcutStaCore(
            string shortcutPath,
            string targetExe,
            string workingDir,
            string description,
            out string errorMessage)
        {
            errorMessage = null;
            try
            {
                string parent = Path.GetDirectoryName(shortcutPath);
                if (!string.IsNullOrEmpty(parent) && !Directory.Exists(parent))
                {
                    Directory.CreateDirectory(parent);
                }

                Type shellType = Type.GetTypeFromProgID("WScript.Shell");
                if (shellType == null)
                {
                    errorMessage = "系统未注册 WScript.Shell COM 组件";
                    return false;
                }
                object shell = Activator.CreateInstance(shellType);
                try
                {
                    object shortcut = shellType.InvokeMember(
                        "CreateShortcut",
                        BindingFlags.InvokeMethod,
                        null,
                        shell,
                        new object[] { shortcutPath });
                    if (shortcut == null)
                    {
                        errorMessage = "无法创建快捷方式 COM 对象";
                        return false;
                    }
                    try
                    {
                        Type scType = shortcut.GetType();
                        scType.InvokeMember("TargetPath", BindingFlags.SetProperty, null, shortcut, new object[] { targetExe });
                        scType.InvokeMember("WorkingDirectory", BindingFlags.SetProperty, null, shortcut, new object[] { workingDir });
                        scType.InvokeMember("IconLocation", BindingFlags.SetProperty, null, shortcut, new object[] { targetExe + ",0" });
                        scType.InvokeMember("Description", BindingFlags.SetProperty, null, shortcut, new object[] { description });
                        scType.InvokeMember("Save", BindingFlags.InvokeMethod, null, shortcut, null);
                        return true;
                    }
                    finally
                    {
                        Marshal.FinalReleaseComObject(shortcut);
                    }
                }
                finally
                {
                    Marshal.FinalReleaseComObject(shell);
                }
            }
            catch (Exception ex)
            {
                errorMessage = ex.Message;
                Trace.WriteLine("[PhonAcqInstaller] CreateShortcut failed for " + shortcutPath + ": " + ex);
                return false;
            }
        }

        public static void RegisterUninstaller(string installDir, string targetExe, string uninstallerExe, string version, long totalBytes)
        {
            try
            {
                using (RegistryKey key = Registry.CurrentUser.CreateSubKey(UNINSTALL_REG_SUBKEY))
                {
                    if (key == null) return;
                    key.SetValue("DisplayName", APP_NAME);
                    key.SetValue("DisplayVersion", version);
                    key.SetValue("Publisher", PUBLISHER);
                    key.SetValue("InstallLocation", installDir);
                    key.SetValue("DisplayIcon", targetExe);
                    key.SetValue("UninstallString", String.Format("\"{0}\" --uninstall", uninstallerExe));
                    key.SetValue("QuietUninstallString", String.Format("\"{0}\" --uninstall --silent", uninstallerExe));
                    key.SetValue("InstallDate", DateTime.Now.ToString("yyyyMMdd"));
                    key.SetValue("NoModify", 1, RegistryValueKind.DWord);
                    key.SetValue("NoRepair", 1, RegistryValueKind.DWord);
                    int sizeKb = (int)Math.Max(1024L, totalBytes / 1024L);
                    key.SetValue("EstimatedSize", sizeKb, RegistryValueKind.DWord);
                }
            }
            catch
            {
            }
        }

        private static readonly object _pendingCleanupLock = new object();
        private static string _pendingCleanupSelfExe = null;
        private static string _pendingCleanupInstallDir = null;

        private static void EnsureInstallDirWritable(string targetInstallDir)
        {
            string probeDir = targetInstallDir;
            while (!string.IsNullOrEmpty(probeDir) && !Directory.Exists(probeDir))
            {
                probeDir = Path.GetDirectoryName(probeDir);
            }
            if (string.IsNullOrEmpty(probeDir) || !Directory.Exists(probeDir))
            {
                throw new InvalidOperationException(
                    String.Format("找不到有效的父级目录，无法安装到 \"{0}\"。", targetInstallDir));
            }

            string probeFile = Path.Combine(probeDir, ".phonacq_perm_" + Guid.NewGuid().ToString("N") + ".tmp");
            try
            {
                using (FileStream fs = new FileStream(probeFile, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                {
                }
                File.Delete(probeFile);
            }
            catch (UnauthorizedAccessException ex)
            {
                throw new InvalidOperationException(
                    String.Format("没有写入目标目录的权限（例如 Program Files 需要管理员 UAC 提权）：\"{0}\"。请以管理员身份运行安装程序，或更换至当前用户可写目录。", targetInstallDir),
                    ex);
            }
            catch (System.Security.SecurityException ex)
            {
                throw new InvalidOperationException(
                    String.Format("安全策略拒绝写入目标目录：\"{0}\"。请以管理员身份运行安装程序，或更换至其他安装目录。", targetInstallDir),
                    ex);
            }
        }

        private static void TryDeleteDirectoryBestEffort(string dirPath)
        {
            if (string.IsNullOrEmpty(dirPath) || !Directory.Exists(dirPath)) return;
            if (IsReparsePoint(dirPath)) return;
            try
            {
                Directory.Delete(dirPath, true);
            }
            catch
            {
            }
        }

        private static void MoveFileWithRetry(string srcPath, string dstPath, int maxAttempts, int delayMs)
        {
            string dstParent = Path.GetDirectoryName(dstPath);
            if (!string.IsNullOrEmpty(dstParent) && !Directory.Exists(dstParent))
            {
                Directory.CreateDirectory(dstParent);
            }
            Exception lastErr = null;
            for (int attempt = 0; attempt < maxAttempts; attempt++)
            {
                try
                {
                    if (File.Exists(dstPath)) File.Delete(dstPath);
                    File.Move(srcPath, dstPath);
                    return;
                }
                catch (IOException ex)
                {
                    lastErr = ex;
                }
                catch (UnauthorizedAccessException ex)
                {
                    lastErr = ex;
                }
                Thread.Sleep(delayMs);
            }
            if (lastErr != null) throw lastErr;
        }

        private static void MoveDirectoryWithRetry(string srcDir, string dstDir, int maxAttempts, int delayMs)
        {
            string dstParent = Path.GetDirectoryName(dstDir);
            if (!string.IsNullOrEmpty(dstParent) && !Directory.Exists(dstParent))
            {
                Directory.CreateDirectory(dstParent);
            }
            Exception lastErr = null;
            for (int attempt = 0; attempt < maxAttempts; attempt++)
            {
                try
                {
                    Directory.Move(srcDir, dstDir);
                    return;
                }
                catch (IOException ex)
                {
                    lastErr = ex;
                }
                catch (UnauthorizedAccessException ex)
                {
                    lastErr = ex;
                }
                Thread.Sleep(delayMs);
            }
            if (lastErr != null) throw lastErr;
        }

        private static void ExtractPayloadToDirectory(
            string setupExePath,
            PayloadDescriptor desc,
            string targetDir,
            Action<int, string> onProgress,
            out long totalExtractedBytes,
            out List<string> extractedRelPaths)
        {
            totalExtractedBytes = 0;
            extractedRelPaths = new List<string>();
            if (desc.Format == PayloadFormat.MultiSolidLzma)
            {
                if (onProgress != null) onProgress(12, "正在解压程序文件...");
                ParallelSolidExtractor parallelExtractor = new ParallelSolidExtractor(
                    setupExePath,
                    desc,
                    targetDir,
                    onProgress);
                totalExtractedBytes = parallelExtractor.ExtractAll();
                extractedRelPaths.AddRange(parallelExtractor.ExtractedRelativePaths);
            }
            else
            {
                using (FileStream fs = new FileStream(
                    setupExePath,
                    FileMode.Open,
                    FileAccess.Read,
                    FileShare.ReadWrite,
                    65536,
                    FileOptions.SequentialScan))
                using (EmbeddedPayloadStream sub = new EmbeddedPayloadStream(fs, desc.PayloadOffset, desc.PayloadLength))
                {
                    if (desc.Format == PayloadFormat.SingleSolidLzma)
                    {
                        if (onProgress != null) onProgress(12, "正在复制程序文件...");
                        byte[] lzmaHeader = new byte[13];
                        int headerRead = 0;
                        while (headerRead < 13)
                        {
                            int n = sub.Read(lzmaHeader, headerRead, 13 - headerRead);
                            if (n <= 0) throw new EndOfStreamException("Short LZMA payload header.");
                            headerRead += n;
                        }
                        long uncompressedPackSize = BitConverter.ToInt64(lzmaHeader, 5);
                        LzmaDecoder decoder = new LzmaDecoder();
                        decoder.SetDecoderProperties(lzmaHeader);

                        using (SolidPackExtractorStream extractor = new SolidPackExtractorStream(targetDir, onProgress))
                        {
                            decoder.Code(sub, extractor, uncompressedPackSize, desc.PayloadLength - 13L);
                            extractor.CompleteAndVerify();
                            totalExtractedBytes = extractor.TotalExtractedBytes;
                            extractedRelPaths.AddRange(extractor.ExtractedRelativePaths);
                        }
                    }
                    else
                    {
                        using (ZipArchive archive = new ZipArchive(sub, ZipArchiveMode.Read))
                        {
                            int totalEntries = Math.Max(1, archive.Entries.Count);
                            int index = 0;
                            byte[] copyBuf = new byte[81920];
                            string rootPrefix = Path.GetFullPath(targetDir);
                            if (!rootPrefix.EndsWith(Path.DirectorySeparatorChar.ToString()))
                            {
                                rootPrefix += Path.DirectorySeparatorChar;
                            }

                            foreach (ZipArchiveEntry entry in archive.Entries)
                            {
                                index++;
                                string relPath = entry.FullName.Replace('/', Path.DirectorySeparatorChar);
                                if (string.IsNullOrEmpty(relPath)) continue;

                                string fullDest = Path.GetFullPath(Path.Combine(targetDir, relPath));
                                if (!fullDest.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase))
                                {
                                    continue;
                                }

                                if (string.IsNullOrEmpty(entry.Name) && (entry.FullName.EndsWith("/") || entry.FullName.EndsWith("\\")))
                                {
                                    if (!Directory.Exists(fullDest)) Directory.CreateDirectory(fullDest);
                                    continue;
                                }

                                string parentDir = Path.GetDirectoryName(fullDest);
                                if (!string.IsNullOrEmpty(parentDir) && !Directory.Exists(parentDir))
                                {
                                    Directory.CreateDirectory(parentDir);
                                }

                                using (Stream inStream = entry.Open())
                                using (FileStream outStream = new FileStream(fullDest, FileMode.Create, FileAccess.Write, FileShare.None))
                                {
                                    int r;
                                    while ((r = inStream.Read(copyBuf, 0, copyBuf.Length)) > 0)
                                    {
                                        outStream.Write(copyBuf, 0, r);
                                        totalExtractedBytes += r;
                                    }
                                }
                                extractedRelPaths.Add(fullDest.Substring(rootPrefix.Length));

                                int pct = 12 + (int)((index * 78L) / totalEntries);
                                if (index == 1 || index % 8 == 0 || index == totalEntries)
                                {
                                    if (onProgress != null)
                                    {
                                        onProgress(pct, "正在复制程序文件...");
                                    }
                                }
                            }
                        }
                    }
                }
            }

            string stagedUninstaller = Path.Combine(targetDir, "Uninstall-PhonAcq.exe");
            long copiedStubBytes = 0;
            using (FileStream srcStub = new FileStream(setupExePath, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
            using (FileStream dstStub = new FileStream(stagedUninstaller, FileMode.Create, FileAccess.Write, FileShare.None))
            {
                long remaining = desc.StubLength;
                byte[] buf = new byte[65536];
                while (remaining > 0)
                {
                    int chunk = (int)Math.Min(buf.Length, remaining);
                    int n = srcStub.Read(buf, 0, chunk);
                    if (n <= 0) break;
                    dstStub.Write(buf, 0, n);
                    remaining -= n;
                    copiedStubBytes += n;
                }
            }
            if (copiedStubBytes != desc.StubLength)
            {
                throw new EndOfStreamException("Failed to stage complete Uninstall-PhonAcq.exe stub.");
            }
            extractedRelPaths.Add("Uninstall-PhonAcq.exe");
        }

        private sealed class BackupEntryRecord
        {
            public string OrigPath;
            public string BackupPath;
            public bool IsDir;
        }

        private static void RollbackSwap(
            List<string> committedFiles,
            List<string> committedDirs,
            List<BackupEntryRecord> movedToBackup,
            string installDir,
            string rootPrefix)
        {
            for (int i = committedFiles.Count - 1; i >= 0; i--)
            {
                try { if (File.Exists(committedFiles[i])) File.Delete(committedFiles[i]); } catch { }
            }
            for (int i = committedDirs.Count - 1; i >= 0; i--)
            {
                TryDeleteDirectoryBestEffort(committedDirs[i]);
            }
            for (int i = movedToBackup.Count - 1; i >= 0; i--)
            {
                BackupEntryRecord rec = movedToBackup[i];
                try
                {
                    if (rec.IsDir)
                    {
                        if (Directory.Exists(rec.BackupPath) && !Directory.Exists(rec.OrigPath))
                        {
                            Directory.Move(rec.BackupPath, rec.OrigPath);
                        }
                    }
                    else
                    {
                        if (File.Exists(rec.BackupPath))
                        {
                            string p = Path.GetDirectoryName(rec.OrigPath);
                            if (!string.IsNullOrEmpty(p) && !Directory.Exists(p)) Directory.CreateDirectory(p);
                            if (File.Exists(rec.OrigPath)) File.Delete(rec.OrigPath);
                            File.Move(rec.BackupPath, rec.OrigPath);
                        }
                    }
                }
                catch
                {
                }
            }
            if (!string.IsNullOrEmpty(installDir))
            {
                // Leave installDir intact if existing files were restored
            }
        }

        private static void MergeMoveStagedDirectory(
            string stagedSubDir,
            string destSubDir,
            List<string> committedFiles,
            List<string> committedDirs)
        {
            if (!Directory.Exists(destSubDir))
            {
                Directory.Move(stagedSubDir, destSubDir);
                committedDirs.Add(destSubDir);
                return;
            }
            string[] files = Directory.GetFiles(stagedSubDir);
            for (int i = 0; i < files.Length; i++)
            {
                string srcFile = files[i];
                string dstFile = Path.Combine(destSubDir, Path.GetFileName(srcFile));
                MoveFileWithRetry(srcFile, dstFile, 6, 100);
                committedFiles.Add(dstFile);
            }
            string[] subDirs = Directory.GetDirectories(stagedSubDir);
            for (int i = 0; i < subDirs.Length; i++)
            {
                string srcChild = subDirs[i];
                string dstChild = Path.Combine(destSubDir, Path.GetFileName(srcChild));
                MergeMoveStagedDirectory(srcChild, dstChild, committedFiles, committedDirs);
            }
        }

        private static void SwapStagingIntoInstallDir(
            string installDir,
            string stagingDir,
            List<string> stagedRelPaths,
            out string backupDir)
        {
            string rootPrefix = installDir + Path.DirectorySeparatorChar;
            backupDir = Path.Combine(installDir, "_backup_" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(backupDir);

            List<BackupEntryRecord> movedToBackup = new List<BackupEntryRecord>();
            List<string> committedFiles = new List<string>();
            List<string> committedDirs = new List<string>();
            HashSet<string> backedUpTopDirs = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

            try
            {
                // 1. Move existing owned subdirectories (app, runtime, lib) to backup with lock-release retries
                for (int i = 0; i < LEGACY_OWNED_SUBDIRS.Length; i++)
                {
                    string subName = LEGACY_OWNED_SUBDIRS[i];
                    string origSub = Path.GetFullPath(Path.Combine(installDir, subName)).TrimEnd('\\', '/');
                    if (!origSub.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) continue;
                    if (!Directory.Exists(origSub) || IsReparsePoint(origSub)) continue;

                    string bkpSub = Path.Combine(backupDir, subName);
                    MoveDirectoryWithRetry(origSub, bkpSub, 12, 150);
                    movedToBackup.Add(new BackupEntryRecord { OrigPath = origSub, BackupPath = bkpSub, IsDir = true });
                    backedUpTopDirs.Add(subName);
                }

                // 2. Collect old manifest-tracked files & legacy owned files & colliding staged paths not in backedUpTopDirs
                HashSet<string> filesToBackupRel = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                for (int i = 0; i < LEGACY_OWNED_FILES.Length; i++)
                {
                    filesToBackupRel.Add(LEGACY_OWNED_FILES[i]);
                }
                string oldManifestPath = Path.Combine(installDir, MANIFEST_FILE_NAME);
                if (File.Exists(oldManifestPath))
                {
                    string[] oldLines = File.ReadAllLines(oldManifestPath, Encoding.UTF8);
                    for (int i = 0; i < oldLines.Length; i++)
                    {
                        string rawRel = oldLines[i];
                        if (string.IsNullOrWhiteSpace(rawRel)) continue;
                        string rel = rawRel.Trim().Replace('/', Path.DirectorySeparatorChar).TrimStart(Path.DirectorySeparatorChar);
                        if (!string.IsNullOrEmpty(rel) && !Path.IsPathRooted(rel))
                        {
                            filesToBackupRel.Add(rel);
                        }
                    }
                }
                for (int i = 0; i < stagedRelPaths.Count; i++)
                {
                    string rel = stagedRelPaths[i];
                    if (!string.IsNullOrEmpty(rel))
                    {
                        filesToBackupRel.Add(rel);
                    }
                }

                HashSet<string> oldCandidateEmptyDirs = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                foreach (string rel in filesToBackupRel)
                {
                    int sepIdx = rel.IndexOf(Path.DirectorySeparatorChar);
                    if (sepIdx > 0 && backedUpTopDirs.Contains(rel.Substring(0, sepIdx)))
                    {
                        continue;
                    }
                    string origFile;
                    try
                    {
                        origFile = Path.GetFullPath(Path.Combine(installDir, rel));
                    }
                    catch
                    {
                        continue;
                    }
                    if (!origFile.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) continue;
                    if (!File.Exists(origFile)) continue;

                    string bkpFile = Path.Combine(backupDir, origFile.Substring(rootPrefix.Length));
                    MoveFileWithRetry(origFile, bkpFile, 12, 150);
                    movedToBackup.Add(new BackupEntryRecord { OrigPath = origFile, BackupPath = bkpFile, IsDir = false });
                    RecordAncestorSubdirs(origFile, installDir, rootPrefix, oldCandidateEmptyDirs);
                }
                TryDeleteEmptySubdirsBottomUp(rootPrefix, oldCandidateEmptyDirs);

                // 3. Move verified staged directories and files into installDir
                string[] stagedDirs = Directory.GetDirectories(stagingDir);
                for (int i = 0; i < stagedDirs.Length; i++)
                {
                    string srcDir = stagedDirs[i];
                    string dirName = Path.GetFileName(srcDir);
                    string dstDir = Path.Combine(installDir, dirName);
                    MergeMoveStagedDirectory(srcDir, dstDir, committedFiles, committedDirs);
                }

                string[] stagedFiles = Directory.GetFiles(stagingDir);
                for (int i = 0; i < stagedFiles.Length; i++)
                {
                    string srcFile = stagedFiles[i];
                    string dstFile = Path.Combine(installDir, Path.GetFileName(srcFile));
                    MoveFileWithRetry(srcFile, dstFile, 6, 100);
                    committedFiles.Add(dstFile);
                }
            }
            catch (Exception ex)
            {
                RollbackSwap(committedFiles, committedDirs, movedToBackup, installDir, rootPrefix);
                throw new InvalidOperationException(
                    "无法替换旧版本文件（可能正被其他进程占用或权限不足），已自动回滚并保留原版本：" + ex.Message,
                    ex);
            }
        }

        public static string PerformInstall(
            string setupExePath,
            PayloadDescriptor desc,
            string installDir,
            bool createDesktopShortcut,
            bool createStartMenuShortcut,
            List<string> legacyMsiCodes,
            Action<int, string> onProgress)
        {
            installDir = ResolveSafeInstallDir(installDir);
            EnsureInstallDirWritable(installDir);

            bool createdInstallDir = false;
            if (!Directory.Exists(installDir))
            {
                Directory.CreateDirectory(installDir);
                createdInstallDir = true;
            }

            string stagingDir = Path.Combine(installDir, "_staging_" + Guid.NewGuid().ToString("N"));
            string backupDir = null;
            long totalExtractedBytes = 0;
            List<string> installedRelPaths = null;

            try
            {
                Directory.CreateDirectory(stagingDir);

                if (onProgress != null) onProgress(4, "正在解压并校验安装包...");
                ExtractPayloadToDirectory(
                    setupExePath,
                    desc,
                    stagingDir,
                    onProgress,
                    out totalExtractedBytes,
                    out installedRelPaths);

                if (onProgress != null) onProgress(91, "正在关闭运行中的 PhonAcq...");
                StopRunningPhonAcqProcesses();

                if (legacyMsiCodes != null && legacyMsiCodes.Count > 0)
                {
                    if (onProgress != null) onProgress(92, "正在更新旧版安装记录...");
                    CleanupLegacyPerUserMsi(legacyMsiCodes);
                }

                if (onProgress != null) onProgress(93, "正在应用新版本文件...");
                SwapStagingIntoInstallDir(installDir, stagingDir, installedRelPaths, out backupDir);
            }
            catch
            {
                TryDeleteDirectoryBestEffort(stagingDir);
                if (!string.IsNullOrEmpty(backupDir))
                {
                    TryDeleteDirectoryBestEffort(backupDir);
                }
                if (createdInstallDir && Directory.Exists(installDir) && IsDirectoryEmpty(installDir))
                {
                    try { Directory.Delete(installDir, false); } catch { }
                }
                throw;
            }

            TryDeleteDirectoryBestEffort(stagingDir);
            TryDeleteDirectoryBestEffort(backupDir);

            if (onProgress != null) onProgress(95, "正在注册应用信息...");
            string uninstallerExe = Path.Combine(installDir, "Uninstall-PhonAcq.exe");
            installedRelPaths.Add(MANIFEST_FILE_NAME);
            WriteInstallManifest(installDir, installedRelPaths);

            string mainExe = Path.Combine(installDir, "PhonAcq.exe");
            RegisterUninstaller(installDir, mainExe, uninstallerExe, desc.AppVersion, totalExtractedBytes);
            CleanupLegacyPhonAcqTeprojAssociation();

            if (onProgress != null) onProgress(97, "正在创建快捷方式...");

            string descText = "PhonAcq 田野语音与方言字表采录系统";
            List<string> shortcutWarnings = new List<string>();
            if (createDesktopShortcut)
            {
                string desktopDir = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
                string scErr;
                if (!CreateShortcut(Path.Combine(desktopDir, "PhonAcq.lnk"), mainExe, installDir, descText, out scErr))
                {
                    shortcutWarnings.Add("桌面快捷方式(" + (scErr ?? "未知错误") + ")");
                }
            }
            if (createStartMenuShortcut)
            {
                string programsDir = Environment.GetFolderPath(Environment.SpecialFolder.Programs);
                string groupDir = Path.Combine(programsDir, APP_NAME);
                string scErr;
                if (!CreateShortcut(Path.Combine(groupDir, "PhonAcq.lnk"), mainExe, installDir, descText, out scErr))
                {
                    shortcutWarnings.Add("开始菜单快捷方式(" + (scErr ?? "未知错误") + ")");
                }
            }

            if (shortcutWarnings.Count > 0)
            {
                string warnText = "安装完成（部分快捷方式未创建：" + string.Join("、", shortcutWarnings.ToArray()) + "）";
                Trace.WriteLine("[PhonAcqInstaller] " + warnText);
                if (onProgress != null) onProgress(100, warnText);
            }
            else
            {
                if (onProgress != null) onProgress(100, "安装完成");
            }
            return installDir;
        }

        public static void PerformUninstall(string installDir, string selfExePath, Action<int, string> onProgress)
        {
            string fullInstallDir = NormalizeDirPath(installDir);
            if (string.IsNullOrEmpty(fullInstallDir) || !Directory.Exists(fullInstallDir))
            {
                throw new InvalidOperationException("未在目标路径检测到有效的 PhonAcq 安装目录，为防止误删已中止卸载。");
            }

            string manifestPath = Path.Combine(fullInstallDir, MANIFEST_FILE_NAME);
            string appExePath = Path.Combine(fullInstallDir, "PhonAcq.exe");
            if (IsProtectedRootOrUserFolder(fullInstallDir) || (!File.Exists(manifestPath) && !File.Exists(appExePath)))
            {
                throw new InvalidOperationException("未在目标路径检测到有效的 PhonAcq 安装清单，为防止误删已中止卸载。");
            }

            if (onProgress != null) onProgress(15, "正在关闭运行中的 PhonAcq...");
            StopRunningPhonAcqProcesses();

            if (onProgress != null) onProgress(45, "正在移除快捷方式...");
            try
            {
                string desktopLnk = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), "PhonAcq.lnk");
                if (File.Exists(desktopLnk)) File.Delete(desktopLnk);

                string startMenuGroup = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), APP_NAME);
                if (Directory.Exists(startMenuGroup)) Directory.Delete(startMenuGroup, true);
            }
            catch
            {
            }

            if (onProgress != null) onProgress(70, "正在清理应用注册信息...");
            try
            {
                Registry.CurrentUser.DeleteSubKeyTree(UNINSTALL_REG_SUBKEY, false);
            }
            catch
            {
            }
            CleanupLegacyPhonAcqTeprojAssociation();

            if (onProgress != null) onProgress(88, "正在移除程序文件...");
            string rootPrefix = fullInstallDir + Path.DirectorySeparatorChar;
            string fullSelfExe = "";
            if (!string.IsNullOrEmpty(selfExePath))
            {
                try { fullSelfExe = Path.GetFullPath(selfExePath); } catch { fullSelfExe = ""; }
            }

            if (File.Exists(manifestPath))
            {
                HashSet<string> candidateEmptyDirs = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                string[] lines = File.ReadAllLines(manifestPath, Encoding.UTF8);
                for (int i = 0; i < lines.Length; i++)
                {
                    string rawRel = lines[i];
                    if (string.IsNullOrWhiteSpace(rawRel)) continue;
                    string rel = rawRel.Trim().Replace('/', Path.DirectorySeparatorChar);
                    if (Path.IsPathRooted(rel)) continue;

                    string candidate;
                    try
                    {
                        candidate = Path.GetFullPath(Path.Combine(fullInstallDir, rel));
                    }
                    catch
                    {
                        continue;
                    }
                    if (!candidate.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) continue;
                    if (!string.IsNullOrEmpty(fullSelfExe) && string.Equals(candidate, fullSelfExe, StringComparison.OrdinalIgnoreCase)) continue;

                    RecordAncestorSubdirs(candidate, fullInstallDir, rootPrefix, candidateEmptyDirs);
                    if (File.Exists(candidate))
                    {
                        try { File.Delete(candidate); } catch { }
                    }
                }

                if (File.Exists(manifestPath) &&
                    (string.IsNullOrEmpty(fullSelfExe) || !string.Equals(Path.GetFullPath(manifestPath), fullSelfExe, StringComparison.OrdinalIgnoreCase)))
                {
                    try { File.Delete(manifestPath); } catch { }
                }

                TryDeleteEmptySubdirsBottomUp(rootPrefix, candidateEmptyDirs);
            }
            else
            {
                for (int i = 0; i < LEGACY_OWNED_SUBDIRS.Length; i++)
                {
                    DeleteLegacyOwnedSubdirSafe(fullInstallDir, rootPrefix, LEGACY_OWNED_SUBDIRS[i], fullSelfExe);
                }

                for (int i = 0; i < LEGACY_OWNED_FILES.Length; i++)
                {
                    string candidate = Path.GetFullPath(Path.Combine(fullInstallDir, LEGACY_OWNED_FILES[i]));
                    if (!candidate.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase)) continue;
                    if (!string.IsNullOrEmpty(fullSelfExe) && string.Equals(candidate, fullSelfExe, StringComparison.OrdinalIgnoreCase)) continue;
                    if (File.Exists(candidate))
                    {
                        try { File.Delete(candidate); } catch { }
                    }
                }
            }

            bool selfInsideInstallDir = !string.IsNullOrEmpty(fullSelfExe) &&
                                        fullSelfExe.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase);
            if (selfInsideInstallDir)
            {
                // Defer self-deletion until after GUI form closes / process exits so no 1s ping race occurs
                lock (_pendingCleanupLock)
                {
                    _pendingCleanupSelfExe = fullSelfExe;
                    _pendingCleanupInstallDir = fullInstallDir;
                }
            }
            else if (Directory.Exists(fullInstallDir) && !IsReparsePoint(fullInstallDir) && IsDirectoryEmpty(fullInstallDir))
            {
                try { Directory.Delete(fullInstallDir, false); } catch { }
            }

            if (onProgress != null) onProgress(100, "卸载完成");
        }

        public static void LaunchPendingSelfCleanup()
        {
            string selfExe;
            string installDir;
            lock (_pendingCleanupLock)
            {
                selfExe = _pendingCleanupSelfExe;
                installDir = _pendingCleanupInstallDir;
                _pendingCleanupSelfExe = null;
                _pendingCleanupInstallDir = null;
            }
            if (string.IsNullOrEmpty(selfExe) || string.IsNullOrEmpty(installDir)) return;

            try
            {
                string tempDir = Path.GetTempPath();
                string helperExe = Path.Combine(tempDir, "PhonAcqUninst_" + Guid.NewGuid().ToString("N") + ".exe");
                File.Copy(selfExe, helperExe, true);

                ProcessStartInfo psi = new ProcessStartInfo();
                psi.FileName = helperExe;
                psi.Arguments = "--cleanup-worker";
                psi.WorkingDirectory = tempDir;
                psi.EnvironmentVariables["PHONACQ_CLEANUP_PID"] = Process.GetCurrentProcess().Id.ToString(System.Globalization.CultureInfo.InvariantCulture);
                psi.EnvironmentVariables["PHONACQ_CLEANUP_EXE"] = selfExe;
                psi.EnvironmentVariables["PHONACQ_CLEANUP_DIR"] = installDir;
                psi.CreateNoWindow = true;
                psi.WindowStyle = ProcessWindowStyle.Hidden;
                psi.UseShellExecute = false;
                Process.Start(psi);
            }
            catch
            {
                try
                {
                    NativeMethods.MoveFileEx(selfExe, null, NativeMethods.MOVEFILE_DELAY_UNTIL_REBOOT);
                }
                catch
                {
                }
            }
        }

        public static int RunDeferredCleanupWorker()
        {
            try
            {
                string pidStr = Environment.GetEnvironmentVariable("PHONACQ_CLEANUP_PID");
                string exeRaw = Environment.GetEnvironmentVariable("PHONACQ_CLEANUP_EXE");
                string dirRaw = Environment.GetEnvironmentVariable("PHONACQ_CLEANUP_DIR");

                int parentPid;
                if (!int.TryParse(pidStr, out parentPid) || parentPid <= 0) return 1;
                string fullDir = NormalizeDirPath(dirRaw);
                if (string.IsNullOrEmpty(fullDir) || IsProtectedRootOrUserFolder(fullDir) || IsReparsePoint(fullDir))
                {
                    return 1;
                }
                if (string.IsNullOrWhiteSpace(exeRaw)) return 1;

                string fullExe = Path.GetFullPath(exeRaw);
                string rootPrefix = fullDir + Path.DirectorySeparatorChar;
                if (!fullExe.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase))
                {
                    return 1;
                }
                if (!string.Equals(Path.GetFileName(fullExe), "Uninstall-PhonAcq.exe", StringComparison.OrdinalIgnoreCase))
                {
                    return 1;
                }

                try
                {
                    using (Process parent = Process.GetProcessById(parentPid))
                    {
                        parent.WaitForExit(30000);
                    }
                }
                catch
                {
                }

                for (int attempt = 0; attempt < 30; attempt++)
                {
                    if (File.Exists(fullExe))
                    {
                        try
                        {
                            File.SetAttributes(fullExe, FileAttributes.Normal);
                            File.Delete(fullExe);
                        }
                        catch
                        {
                        }
                    }

                    if (!File.Exists(fullExe))
                    {
                        if (Directory.Exists(fullDir) && !IsReparsePoint(fullDir) && IsDirectoryEmpty(fullDir))
                        {
                            try { Directory.Delete(fullDir, false); } catch { }
                        }
                        if (!Directory.Exists(fullDir) || !IsDirectoryEmpty(fullDir))
                        {
                            break;
                        }
                    }
                    Thread.Sleep(150);
                }

                try
                {
                    NativeMethods.MoveFileEx(Application.ExecutablePath, null, NativeMethods.MOVEFILE_DELAY_UNTIL_REBOOT);
                }
                catch
                {
                }
            }
            catch
            {
            }
            return 0;
        }
    }

    internal enum SetupStage
    {
        Ready,
        Working,
        Completed,
        Error
    }

    internal sealed class PhonAcqInstallerForm : Form
    {
        private readonly bool _isUninstallMode;
        private readonly string _appVersion;
        private readonly PayloadDescriptor _payload;
        private readonly Image _logoImage;
        private readonly GoogleMaterialPalette _theme;

        private string _installDir;
        private readonly string _existingVersion;
        private readonly bool _isOverwriteUpgrade;
        private readonly List<string> _legacyMsiCodes;

        private SetupStage _stage = SetupStage.Ready;
        private bool _optDesktopShortcut = true;
        private bool _optStartMenuShortcut = true;

        private int _progressPercent = 0;
        private float _visualProgress = 0f;
        private string _statusMessage = "";
        private string _errorMessage = "";

        private float _dpiScale = 1.0f;
        private bool _hasDwmRound = false;
        private readonly TextBox _pathTextBox;
        private Font _pathTextBoxFont = null;
        private Region _customRoundRegion = null;

        // Reusable GDI+ StringFormat instances (disposed in OnFormClosed to prevent 60fps handle leaks)
        private readonly StringFormat _sfCenter;
        private readonly StringFormat _sfLeftMiddle;
        private readonly StringFormat _sfLeftMiddleEllipsis;
        private readonly StringFormat _sfLeftMiddlePath;
        private readonly StringFormat _sfRightTop;

        private Rectangle _rectMinBtn;
        private Rectangle _rectCloseBtn;
        private Rectangle _rectPrimaryBtn;
        private Rectangle _rectSecondaryBtn;
        private Rectangle _rectBrowseBtn;
        private Rectangle _rectRowDesktop;
        private Rectangle _rectRowStartMenu;

        private string _hoveredId = null;
        private string _pressedId = null;

        // 60fps Material You Animation State
        private readonly System.Windows.Forms.Timer _animTimer;
        private long _lastTickMs;
        private readonly Dictionary<string, float> _hoverProgress = new Dictionary<string, float>();
        private readonly Dictionary<string, float> _pressProgress = new Dictionary<string, float>();
        private float _desktopSwitchAnim = 1.0f;
        private float _startSwitchAnim = 1.0f;
        private float _inputFocusAnim = 0.0f;
        private float _stageTransitionAnim = 1.0f;
        private float _completeCheckAnim = 0.0f;
        private float _progressShimmerPhase = 0.0f;
        private readonly List<RippleEffect> _ripples = new List<RippleEffect>();

        public PhonAcqInstallerForm(bool isUninstallMode, string appVersion, PayloadDescriptor payload)
        {
            _isUninstallMode = isUninstallMode;
            _appVersion = appVersion;
            _payload = payload;
            _theme = new GoogleMaterialPalette(NativeMethods.IsSystemDarkTheme());

            SetStyle(
                ControlStyles.AllPaintingInWmPaint |
                ControlStyles.UserPaint |
                ControlStyles.OptimizedDoubleBuffer |
                ControlStyles.ResizeRedraw,
                true);

            AutoScaleMode = AutoScaleMode.None;
            ControlBox = false;
            FormBorderStyle = FormBorderStyle.None;
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = _theme.WindowSurface;
            Text = isUninstallMode ? "卸载 PhonAcq" : "安装 PhonAcq";

            try
            {
                Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            }
            catch
            {
            }

            _logoImage = LoadEmbeddedLogo();

            _sfCenter = new StringFormat();
            _sfCenter.Alignment = StringAlignment.Center;
            _sfCenter.LineAlignment = StringAlignment.Center;

            _sfLeftMiddle = new StringFormat();
            _sfLeftMiddle.LineAlignment = StringAlignment.Center;

            _sfLeftMiddleEllipsis = new StringFormat();
            _sfLeftMiddleEllipsis.LineAlignment = StringAlignment.Center;
            _sfLeftMiddleEllipsis.Trimming = StringTrimming.EllipsisCharacter;
            _sfLeftMiddleEllipsis.FormatFlags = StringFormatFlags.NoWrap;

            _sfLeftMiddlePath = new StringFormat();
            _sfLeftMiddlePath.LineAlignment = StringAlignment.Center;
            _sfLeftMiddlePath.Trimming = StringTrimming.EllipsisPath;
            _sfLeftMiddlePath.FormatFlags = StringFormatFlags.NoWrap;

            _sfRightTop = new StringFormat();
            _sfRightTop.Alignment = StringAlignment.Far;

            string detectedDir;
            string detectedVer;
            List<string> msiCodes;
            InstallerEngine.DetectExistingInstallation(out detectedDir, out detectedVer, out msiCodes);
            _existingVersion = detectedVer;
            _legacyMsiCodes = msiCodes;

            if (_isUninstallMode)
            {
                _installDir = InstallerEngine.ResolveUninstallDir(detectedDir, Application.ExecutablePath);
                _isOverwriteUpgrade = false;
            }
            else
            {
                _installDir = InstallerEngine.GetDefaultInstallDir(detectedDir);
                _isOverwriteUpgrade = !string.IsNullOrEmpty(detectedDir) ||
                                      !string.IsNullOrEmpty(detectedVer) ||
                                      (_legacyMsiCodes != null && _legacyMsiCodes.Count > 0);
            }

            _pathTextBox = new TextBox();
            _pathTextBox.BorderStyle = BorderStyle.None;
            _pathTextBox.BackColor = _theme.InputSurface;
            _pathTextBox.ForeColor = _theme.OnSurface;
            _pathTextBox.Text = _installDir;
            _pathTextBox.Visible = false;
            _pathTextBox.TextChanged += delegate { _installDir = _pathTextBox.Text.Trim(); };
            _pathTextBox.GotFocus += delegate { EnsureAnimRunning(); Invalidate(); };
            _pathTextBox.LostFocus += delegate { EnsureAnimRunning(); Invalidate(); };
            Controls.Add(_pathTextBox);

            _lastTickMs = Environment.TickCount & 0x7FFFFFFF;
            _animTimer = new System.Windows.Forms.Timer();
            _animTimer.Interval = 16;
            _animTimer.Tick += OnAnimTick;
        }

        private static Image LoadEmbeddedLogo()
        {
            try
            {
                Assembly asm = Assembly.GetExecutingAssembly();
                foreach (string resName in asm.GetManifestResourceNames())
                {
                    if (resName.EndsWith("phonacq-logo.png", StringComparison.OrdinalIgnoreCase))
                    {
                        Stream s = asm.GetManifestResourceStream(resName);
                        if (s != null) return Image.FromStream(s);
                    }
                }
            }
            catch
            {
            }
            return null;
        }

        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            using (Graphics g = CreateGraphics())
            {
                _dpiScale = Math.Max(1.0f, g.DpiX / 96.0f);
            }
            ApplyWindowGeometry();
        }

        protected override void OnShown(EventArgs e)
        {
            base.OnShown(e);
            if (_pathTextBox != null && _pathTextBox.Visible)
            {
                _pathTextBox.SelectionLength = 0;
                _pathTextBox.SelectionStart = _pathTextBox.Text.Length;
            }
            ActiveControl = null;
        }

        protected override void OnFormClosed(FormClosedEventArgs e)
        {
            if (_animTimer != null)
            {
                _animTimer.Stop();
                _animTimer.Dispose();
            }
            if (_logoImage != null) _logoImage.Dispose();
            if (_pathTextBoxFont != null)
            {
                _pathTextBoxFont.Dispose();
                _pathTextBoxFont = null;
            }
            if (_customRoundRegion != null)
            {
                Region = null;
                _customRoundRegion.Dispose();
                _customRoundRegion = null;
            }
            if (_sfCenter != null) _sfCenter.Dispose();
            if (_sfLeftMiddle != null) _sfLeftMiddle.Dispose();
            if (_sfLeftMiddleEllipsis != null) _sfLeftMiddleEllipsis.Dispose();
            if (_sfLeftMiddlePath != null) _sfLeftMiddlePath.Dispose();
            if (_sfRightTop != null) _sfRightTop.Dispose();
            base.OnFormClosed(e);
        }

        private int S(float logicalPx)
        {
            return (int)Math.Round(logicalPx * _dpiScale);
        }

        private float Sf(float logicalPx)
        {
            return logicalPx * _dpiScale;
        }

        private void ApplyWindowGeometry()
        {
            int w = S(516);
            int h = S(384);
            MinimumSize = Size.Empty;
            MaximumSize = Size.Empty;
            Size = new Size(w, h);
            MinimumSize = new Size(w, h);
            MaximumSize = new Size(w, h);

            if (_theme.IsDark)
            {
                try
                {
                    int darkPref = 1;
                    NativeMethods.DwmSetWindowAttribute(
                        Handle,
                        NativeMethods.DWMWA_USE_IMMERSIVE_DARK_MODE,
                        ref darkPref,
                        sizeof(int));
                }
                catch
                {
                }
            }

            int cornerPref = NativeMethods.DWMWCP_ROUND;
            int hr = -1;
            try
            {
                hr = NativeMethods.DwmSetWindowAttribute(
                    Handle,
                    NativeMethods.DWMWA_WINDOW_CORNER_PREFERENCE,
                    ref cornerPref,
                    sizeof(int));
            }
            catch
            {
            }
            _hasDwmRound = (hr == 0);
            if (!_hasDwmRound)
            {
                IntPtr rgn = NativeMethods.CreateRoundRectRgn(0, 0, w + 1, h + 1, S(24), S(24));
                if (rgn != IntPtr.Zero)
                {
                    try
                    {
                        Region newRegion = Region.FromHrgn(rgn);
                        Region oldRegion = _customRoundRegion;
                        _customRoundRegion = newRegion;
                        Region = newRegion;
                        if (oldRegion != null) oldRegion.Dispose();
                    }
                    finally
                    {
                        NativeMethods.DeleteObject(rgn);
                    }
                }
            }

            LayoutPathTextBox();
            Invalidate();
        }

        private void LayoutPathTextBox()
        {
            bool showPath = !_isUninstallMode && _stage == SetupStage.Ready;
            _pathTextBox.Visible = showPath;
            if (showPath)
            {
                Font newFont = new Font("Microsoft YaHei UI", Sf(12.5f), FontStyle.Regular, GraphicsUnit.Pixel);
                Font oldFont = _pathTextBoxFont;
                _pathTextBoxFont = newFont;
                _pathTextBox.Font = newFont;
                if (oldFont != null) oldFont.Dispose();
                int boxX = S(44);
                int boxY = S(138);
                int boxW = S(342);
                int boxH = S(40);
                _pathTextBox.Location = new Point(boxX + S(14), boxY + (boxH - _pathTextBox.PreferredHeight) / 2);
                _pathTextBox.Width = boxW - S(28);
            }
        }

        private static GraphicsPath CreateRoundRect(Rectangle r, int radius)
        {
            GraphicsPath path = new GraphicsPath();
            int d = Math.Min(radius * 2, Math.Min(r.Width, r.Height));
            if (d <= 0)
            {
                path.AddRectangle(r);
                return path;
            }
            path.AddArc(r.X, r.Y, d, d, 180, 90);
            path.AddArc(r.Right - d, r.Y, d, d, 270, 90);
            path.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
            path.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
            path.CloseFigure();
            return path;
        }

        private static Color LerpColor(Color a, Color b, float t)
        {
            t = Math.Max(0f, Math.Min(1f, t));
            return Color.FromArgb(
                (int)Math.Round(a.A + (b.A - a.A) * t),
                (int)Math.Round(a.R + (b.R - a.R) * t),
                (int)Math.Round(a.G + (b.G - a.G) * t),
                (int)Math.Round(a.B + (b.B - a.B) * t));
        }

        private static float EaseOutCubic(float t)
        {
            t = Math.Max(0f, Math.Min(1f, t));
            float inv = 1f - t;
            return 1f - inv * inv * inv;
        }

        private static float Approach(float current, float target, float speed, float dt)
        {
            float diff = target - current;
            if (Math.Abs(diff) < 0.004f) return target;
            float factor = 1f - (float)Math.Exp(-speed * dt);
            return current + diff * factor;
        }

        private float GetHover(string id)
        {
            float v;
            return _hoverProgress.TryGetValue(id, out v) ? v : 0f;
        }

        private float GetPress(string id)
        {
            float v;
            return _pressProgress.TryGetValue(id, out v) ? v : 0f;
        }

        private void EnsureAnimRunning()
        {
            if (!_animTimer.Enabled)
            {
                _lastTickMs = Environment.TickCount & 0x7FFFFFFF;
                _animTimer.Start();
            }
        }

        private void TriggerRipple(string id, Point pt)
        {
            Rectangle clip = Rectangle.Empty;
            int radius = S(20);
            bool light = false;

            if (id == "primary")
            {
                clip = _rectPrimaryBtn;
                radius = clip.Height / 2;
                light = true;
            }
            else if (id == "secondary")
            {
                clip = _rectSecondaryBtn;
                radius = clip.Height / 2;
            }
            else if (id == "browse")
            {
                clip = _rectBrowseBtn;
                radius = clip.Height / 2;
            }
            else if (id == "row_desktop")
            {
                clip = _rectRowDesktop;
                radius = S(10);
            }
            else if (id == "row_start")
            {
                clip = _rectRowStartMenu;
                radius = S(10);
            }
            else if (id == "min")
            {
                clip = _rectMinBtn;
                radius = clip.Height / 2;
            }
            else if (id == "close")
            {
                clip = _rectCloseBtn;
                radius = clip.Height / 2;
            }

            if (clip.IsEmpty) return;
            RippleEffect r = new RippleEffect();
            r.Origin = pt;
            r.ClipBounds = clip;
            r.CornerRadius = radius;
            r.Progress = 0.05f;
            r.Alpha = 1.0f;
            r.IsHolding = true;
            r.LightRipple = light;
            _ripples.Add(r);
            EnsureAnimRunning();
        }

        private void ReleaseRipples()
        {
            for (int i = 0; i < _ripples.Count; i++)
            {
                _ripples[i].IsHolding = false;
            }
        }

        private void OnAnimTick(object sender, EventArgs e)
        {
            long now = Environment.TickCount & 0x7FFFFFFF;
            float dt = Math.Max(0.005f, Math.Min(0.05f, (now - _lastTickMs) / 1000.0f));
            _lastTickMs = now;

            bool needsMore = false;
            string[] ids = new string[] { "close", "min", "primary", "secondary", "browse", "row_desktop", "row_start" };
            for (int i = 0; i < ids.Length; i++)
            {
                string id = ids[i];
                float hTarget = (_hoveredId == id) ? 1f : 0f;
                float hCur = GetHover(id);
                float hNext = Approach(hCur, hTarget, 18f, dt);
                _hoverProgress[id] = hNext;
                if (hNext != hTarget) needsMore = true;

                float pTarget = (_pressedId == id) ? 1f : 0f;
                float pCur = GetPress(id);
                float pNext = Approach(pCur, pTarget, 26f, dt);
                _pressProgress[id] = pNext;
                if (pNext != pTarget) needsMore = true;
            }

            float deskTarget = _optDesktopShortcut ? 1f : 0f;
            _desktopSwitchAnim = Approach(_desktopSwitchAnim, deskTarget, 17f, dt);
            if (_desktopSwitchAnim != deskTarget) needsMore = true;

            float startTarget = _optStartMenuShortcut ? 1f : 0f;
            _startSwitchAnim = Approach(_startSwitchAnim, startTarget, 17f, dt);
            if (_startSwitchAnim != startTarget) needsMore = true;

            float focusTarget = _pathTextBox.Focused ? 1f : 0f;
            _inputFocusAnim = Approach(_inputFocusAnim, focusTarget, 20f, dt);
            if (_inputFocusAnim != focusTarget) needsMore = true;

            if (_stageTransitionAnim < 1.0f)
            {
                _stageTransitionAnim = Math.Min(1.0f, _stageTransitionAnim + dt / 0.22f);
                needsMore = true;
            }

            if (_stage == SetupStage.Working)
            {
                _visualProgress = Approach(_visualProgress, _progressPercent, 14f, dt);
                _progressShimmerPhase = (_progressShimmerPhase + dt * 1.15f) % 1.6f;
                needsMore = true;
            }

            if (_stage == SetupStage.Completed && _completeCheckAnim < 1.0f)
            {
                _completeCheckAnim = Math.Min(1.0f, _completeCheckAnim + dt / 0.36f);
                needsMore = true;
            }

            for (int i = _ripples.Count - 1; i >= 0; i--)
            {
                RippleEffect rp = _ripples[i];
                rp.Progress = Math.Min(1.0f, rp.Progress + dt * 3.1f);
                if (!rp.IsHolding)
                {
                    rp.Alpha -= dt * 3.0f;
                }
                if (rp.Alpha <= 0.01f)
                {
                    _ripples.RemoveAt(i);
                }
                else
                {
                    needsMore = true;
                }
            }

            Invalidate();
            if (!needsMore)
            {
                _animTimer.Stop();
            }
        }

        private Rectangle GetActionRect(string id)
        {
            if (id == "primary") return _rectPrimaryBtn;
            if (id == "secondary") return _rectSecondaryBtn;
            if (id == "browse") return _rectBrowseBtn;
            if (id == "row_desktop") return _rectRowDesktop;
            if (id == "row_start") return _rectRowStartMenu;
            if (id == "min") return _rectMinBtn;
            if (id == "close") return _rectCloseBtn;
            return Rectangle.Empty;
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.InterpolationMode = InterpolationMode.HighQualityBicubic;
            g.PixelOffsetMode = PixelOffsetMode.HighQuality;
            g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;

            int w = ClientSize.Width;
            int h = ClientSize.Height;

            // 1. M3 Tinted Window Surface Base
            using (SolidBrush bgBrush = new SolidBrush(_theme.WindowSurface))
            {
                g.FillRectangle(bgBrush, 0, 0, w, h);
            }

            DrawWindowControls(g, w);
            DrawBrandHeader(g);

            _rectPrimaryBtn = Rectangle.Empty;
            _rectSecondaryBtn = Rectangle.Empty;
            _rectBrowseBtn = Rectangle.Empty;
            _rectRowDesktop = Rectangle.Empty;
            _rectRowStartMenu = Rectangle.Empty;

            float stageEase = EaseOutCubic(_stageTransitionAnim);
            int slideY = (int)Math.Round((1.0f - stageEase) * Sf(10f));

            // 2. Elevated M3 White Surface Card (24dp corners, fixed position for rock-solid container geometry)
            Rectangle cardRect = new Rectangle(S(24), S(92), w - S(48), S(206));
            Color cardFill = (_stage == SetupStage.Error) ? _theme.ErrorContainer : _theme.CardSurface;
            using (GraphicsPath cp = CreateRoundRect(cardRect, S(24)))
            using (SolidBrush cb = new SolidBrush(cardFill))
            {
                g.FillPath(cb, cp);
                if (_theme.IsDark && _stage != SetupStage.Error)
                {
                    using (Pen darkCardEdge = new Pen(_theme.OutlineVariant, 1f))
                    {
                        g.DrawPath(darkCardEdge, cp);
                    }
                }
            }

            Rectangle animatedContentCard = new Rectangle(cardRect.X, cardRect.Y + slideY, cardRect.Width, cardRect.Height);
            if (_stage == SetupStage.Ready)
            {
                if (_isUninstallMode)
                {
                    DrawUninstallReadyBody(g, w, animatedContentCard);
                }
                else
                {
                    DrawInstallReadyBody(g, w, animatedContentCard);
                }
            }
            else if (_stage == SetupStage.Working)
            {
                DrawWorkingProgressBody(g, animatedContentCard);
            }
            else if (_stage == SetupStage.Completed)
            {
                DrawCompletedBody(g, w, animatedContentCard);
            }
            else if (_stage == SetupStage.Error)
            {
                DrawErrorBody(g, w, animatedContentCard);
            }

            if (!_hasDwmRound)
            {
                using (GraphicsPath borderPath = CreateRoundRect(new Rectangle(0, 0, w - 1, h - 1), S(12)))
                using (Pen borderPen = new Pen(_theme.WindowBorder, 1f))
                {
                    g.DrawPath(borderPen, borderPath);
                }
            }
        }

        private void DrawRipplesForControl(Graphics g, Rectangle bounds, int radius, bool lightRipple)
        {
            for (int i = 0; i < _ripples.Count; i++)
            {
                RippleEffect rp = _ripples[i];
                if (rp.ClipBounds != bounds) continue;
                float maxDist = (float)Math.Sqrt(bounds.Width * bounds.Width + bounds.Height * bounds.Height);
                float curR = Math.Max(Sf(8f), maxDist * EaseOutCubic(rp.Progress));
                Color baseCol = lightRipple ? _theme.RippleLight : _theme.RippleDark;
                int a = Math.Max(0, Math.Min(255, (int)Math.Round(baseCol.A * rp.Alpha)));
                if (a <= 1) continue;

                GraphicsState saved = g.Save();
                using (GraphicsPath clipPath = CreateRoundRect(bounds, radius))
                using (SolidBrush rb = new SolidBrush(Color.FromArgb(a, baseCol.R, baseCol.G, baseCol.B)))
                {
                    g.SetClip(clipPath, CombineMode.Intersect);
                    g.FillEllipse(rb, rp.Origin.X - curR, rp.Origin.Y - curR, curR * 2f, curR * 2f);
                }
                g.Restore(saved);
            }
        }

        private Rectangle ApplyPressScale(Rectangle rect, float press)
        {
            if (press <= 0.005f) return rect;
            float dx = rect.Width * 0.015f * press;
            float dy = rect.Height * 0.025f * press;
            return new Rectangle(
                (int)Math.Round(rect.X + dx),
                (int)Math.Round(rect.Y + dy),
                Math.Max(4, (int)Math.Round(rect.Width - dx * 2f)),
                Math.Max(4, (int)Math.Round(rect.Height - dy * 2f)));
        }

        private void DrawWindowControls(Graphics g, int w)
        {
            int btnSz = S(32);
            _rectCloseBtn = new Rectangle(w - S(44), S(14), btnSz, btnSz);
            _rectMinBtn = new Rectangle(w - S(80), S(14), btnSz, btnSz);

            bool closeEnabled = _stage != SetupStage.Working;
            float closeHover = closeEnabled ? GetHover("close") : 0f;
            float minHover = GetHover("min");

            if (closeHover > 0.01f)
            {
                int a = (int)Math.Round(_theme.ErrorContainer.A * closeHover);
                using (SolidBrush b = new SolidBrush(Color.FromArgb(a, _theme.ErrorContainer)))
                {
                    g.FillEllipse(b, _rectCloseBtn);
                }
            }
            if (minHover > 0.01f)
            {
                int a = (int)Math.Round(255f * minHover);
                using (SolidBrush b = new SolidBrush(Color.FromArgb(a, _theme.SurfaceContainerHigh)))
                {
                    g.FillEllipse(b, _rectMinBtn);
                }
            }

            DrawRipplesForControl(g, _rectMinBtn, _rectMinBtn.Height / 2, false);
            DrawRipplesForControl(g, _rectCloseBtn, _rectCloseBtn.Height / 2, false);

            float strokeW = Math.Max(1.4f, 1.5f * _dpiScale);
            using (Pen minPen = new Pen(_theme.OnSurfaceVariant, strokeW))
            {
                minPen.StartCap = LineCap.Round;
                minPen.EndCap = LineCap.Round;
                int my = _rectMinBtn.Y + _rectMinBtn.Height / 2;
                g.DrawLine(minPen, _rectMinBtn.X + S(10), my, _rectMinBtn.Right - S(10), my);
            }

            Color closeCol = !closeEnabled
                ? _theme.OutlineVariant
                : LerpColor(_theme.OnSurfaceVariant, _theme.Error, closeHover);
            using (Pen closePen = new Pen(closeCol, strokeW))
            {
                closePen.StartCap = LineCap.Round;
                closePen.EndCap = LineCap.Round;
                int cx1 = _rectCloseBtn.X + S(11);
                int cy1 = _rectCloseBtn.Y + S(11);
                int cx2 = _rectCloseBtn.Right - S(11);
                int cy2 = _rectCloseBtn.Bottom - S(11);
                g.DrawLine(closePen, cx1, cy1, cx2, cy2);
                g.DrawLine(closePen, cx2, cy1, cx1, cy2);
            }
        }

        private void DrawBrandHeader(Graphics g)
        {
            int logoSize = S(46);
            int logoX = S(26);
            int logoY = S(24);
            if (_logoImage != null)
            {
                g.DrawImage(_logoImage, new Rectangle(logoX, logoY, logoSize, logoSize));
            }
            else
            {
                using (GraphicsPath p = CreateRoundRect(new Rectangle(logoX, logoY, logoSize, logoSize), S(14)))
                using (SolidBrush b = new SolidBrush(_theme.PrimaryContainer))
                {
                    g.FillPath(b, p);
                }
            }

            int textLeft = logoX + logoSize + S(14);
            using (Font titleFont = new Font("Segoe UI", Sf(23f), FontStyle.Bold, GraphicsUnit.Pixel))
            using (SolidBrush titleBrush = new SolidBrush(_theme.OnSurface))
            {
                g.DrawString("PhonAcq", titleFont, titleBrush, textLeft - S(2), logoY - S(2));
                SizeF titleSz = g.MeasureString("PhonAcq", titleFont);

                string chipText = _isUninstallMode ? "卸载程序" : ("v" + _appVersion);
                using (Font chipFont = new Font("Microsoft YaHei UI", Sf(11.5f), FontStyle.Bold, GraphicsUnit.Pixel))
                using (SolidBrush chipFill = new SolidBrush(_theme.SecondaryContainer))
                using (SolidBrush chipFg = new SolidBrush(_theme.OnSecondaryContainer))
                {
                    SizeF cSz = g.MeasureString(chipText, chipFont);
                    int chipH = S(22);
                    int chipW = (int)Math.Ceiling(cSz.Width) + S(14);
                    Rectangle chipRect = new Rectangle(
                        textLeft + (int)Math.Ceiling(titleSz.Width) + S(4),
                        logoY + S(5),
                        chipW,
                        chipH);
                    using (GraphicsPath cp = CreateRoundRect(chipRect, chipH / 2))
                    {
                        g.FillPath(chipFill, cp);
                    }
                    g.DrawString(chipText, chipFont, chipFg, chipRect, _sfCenter);
                }
            }

            using (Font subFont = new Font("Microsoft YaHei UI", Sf(12.2f), FontStyle.Regular, GraphicsUnit.Pixel))
            using (SolidBrush subBrush = new SolidBrush(_theme.OnSurfaceVariant))
            {
                string subtitle = _isUninstallMode
                    ? "从本机移除 PhonAcq 桌面端程序"
                    : "田野语音与方言字表采录系统";
                g.DrawString(subtitle, subFont, subBrush, textLeft, logoY + S(29));
            }
        }

        private void DrawInstallReadyBody(Graphics g, int w, Rectangle cardRect)
        {
            // 1. Install Location Field (M3 Filled/Outlined Container)
            using (Font lblFont = new Font("Microsoft YaHei UI", Sf(11.8f), FontStyle.Bold, GraphicsUnit.Pixel))
            using (SolidBrush lblBrush = new SolidBrush(_theme.OnSurfaceVariant))
            {
                g.DrawString("安装位置", lblFont, lblBrush, S(44), cardRect.Y + S(19));
            }

            Rectangle inputRect = new Rectangle(S(44), cardRect.Y + S(46), S(342), S(40));
            Color inputBorder = LerpColor(_theme.OutlineVariant, _theme.Primary, _inputFocusAnim);
            float inputBorderW = (1.0f + 0.9f * _inputFocusAnim) * _dpiScale;
            using (GraphicsPath ip = CreateRoundRect(inputRect, S(12)))
            using (SolidBrush ib = new SolidBrush(_theme.InputSurface))
            using (Pen iPen = new Pen(inputBorder, inputBorderW))
            {
                g.FillPath(ib, ip);
                g.DrawPath(iPen, ip);
            }

            _rectBrowseBtn = new Rectangle(inputRect.Right + S(10), cardRect.Y + S(46), S(76), S(40));
            DrawTonalButton(g, _rectBrowseBtn, "更改...", "browse");

            // Subtle tonal divider inside card
            using (Pen divPen = new Pen(_theme.OutlineVariant, 1f))
            {
                g.DrawLine(divPen, S(44), cardRect.Y + S(104), cardRect.Right - S(20), cardRect.Y + S(104));
            }

            // 2. Two Interactive M3 Switch List Rows
            _rectRowDesktop = new Rectangle(S(34), cardRect.Y + S(114), cardRect.Width - S(20), S(38));
            DrawMaterialSwitchRow(g, _rectRowDesktop, "创建桌面快捷方式", _optDesktopShortcut, _desktopSwitchAnim, "row_desktop");

            _rectRowStartMenu = new Rectangle(S(34), cardRect.Y + S(156), cardRect.Width - S(20), S(38));
            DrawMaterialSwitchRow(g, _rectRowStartMenu, "添加到开始菜单", _optStartMenuShortcut, _startSwitchAnim, "row_start");

            // 3. Bottom M3 Dialog Footer Row
            int btnY = S(316);
            int btnH = S(40);
            int primaryW = S(116);
            int cancelW = S(76);
            int rightEdge = w - S(24);

            _rectPrimaryBtn = new Rectangle(rightEdge - primaryW, btnY, primaryW, btnH);
            _rectSecondaryBtn = new Rectangle(_rectPrimaryBtn.X - S(10) - cancelW, btnY, cancelW, btnH);

            if (_isOverwriteUpgrade)
            {
                int dotSz = S(18);
                Rectangle dotRect = new Rectangle(S(26), btnY + (btnH - dotSz) / 2, dotSz, dotSz);
                using (SolidBrush db = new SolidBrush(_theme.SecondaryContainer))
                using (Pen ckPen = new Pen(_theme.OnSecondaryContainer, Math.Max(1.5f, 1.6f * _dpiScale)))
                {
                    g.FillEllipse(db, dotRect);
                    ckPen.StartCap = LineCap.Round;
                    ckPen.EndCap = LineCap.Round;
                    ckPen.LineJoin = LineJoin.Round;
                    g.DrawLines(ckPen, new Point[]
                    {
                        new Point(dotRect.X + S(4), dotRect.Y + S(9)),
                        new Point(dotRect.X + S(8), dotRect.Y + S(13)),
                        new Point(dotRect.X + S(14), dotRect.Y + S(5))
                    });
                }

                using (Font noteFont = new Font("Microsoft YaHei UI", Sf(11.5f), FontStyle.Regular, GraphicsUnit.Pixel))
                using (SolidBrush noteBrush = new SolidBrush(_theme.OnSurfaceVariant))
                {
                    string verHint = !string.IsNullOrEmpty(_existingVersion)
                        ? String.Format("已安装 v{0} · 覆盖保留本地数据", _existingVersion)
                        : "已安装旧版 · 覆盖保留本地数据";
                    RectangleF nr = new RectangleF(dotRect.Right + S(8), btnY, _rectSecondaryBtn.X - dotRect.Right - S(14), btnH);
                    g.DrawString(verHint, noteFont, noteBrush, nr, _sfLeftMiddleEllipsis);
                }
            }

            DrawTextButton(g, _rectSecondaryBtn, "取消", "secondary");
            string ctaLabel = _isOverwriteUpgrade ? "覆盖安装" : "开始安装";
            DrawPrimaryFilledButton(g, _rectPrimaryBtn, ctaLabel, "primary", false);
        }

        private void DrawUninstallReadyBody(Graphics g, int w, Rectangle cardRect)
        {
            using (Font hFont = new Font("Microsoft YaHei UI", Sf(14.5f), FontStyle.Bold, GraphicsUnit.Pixel))
            using (SolidBrush hb = new SolidBrush(_theme.OnSurface))
            {
                g.DrawString("确认从本机卸载 PhonAcq？", hFont, hb, S(46), cardRect.Y + S(26));
            }

            using (Font bFont = new Font("Microsoft YaHei UI", Sf(12.2f), FontStyle.Regular, GraphicsUnit.Pixel))
            using (SolidBrush bb = new SolidBrush(_theme.OnSurfaceVariant))
            {
                RectangleF bodyLayout = new RectangleF(S(46), cardRect.Y + S(58), cardRect.Width - S(44), S(60));
                g.DrawString(
                    "将移除 PhonAcq 程序文件与桌面快捷方式。\n您在本地保存的所有录音 (.wav) 与调查字表工程将完整保留。",
                    bFont, bb, bodyLayout);
            }

            // Subtle tonal pill showing target uninstall directory
            Rectangle pathPill = new Rectangle(S(46), cardRect.Y + S(136), cardRect.Width - S(44), S(34));
            using (GraphicsPath pp = CreateRoundRect(pathPill, S(10)))
            using (SolidBrush pbFill = new SolidBrush(_theme.SurfaceContainer))
            using (Font pFont = new Font("Microsoft YaHei UI", Sf(11.3f), FontStyle.Regular, GraphicsUnit.Pixel))
            using (SolidBrush pb = new SolidBrush(_theme.OnSurfaceVariant))
            {
                g.FillPath(pbFill, pp);
                RectangleF pr = new RectangleF(pathPill.X + S(12), pathPill.Y, pathPill.Width - S(24), pathPill.Height);
                string displayDir = string.IsNullOrEmpty(_installDir) ? "未检测到有效的 PhonAcq 安装目录" : _installDir;
                g.DrawString("安装目录：" + displayDir, pFont, pb, pr, _sfLeftMiddlePath);
            }

            int btnY = S(316);
            int btnH = S(40);
            int primaryW = S(104);
            int cancelW = S(76);
            int rightEdge = w - S(24);

            _rectPrimaryBtn = new Rectangle(rightEdge - primaryW, btnY, primaryW, btnH);
            _rectSecondaryBtn = new Rectangle(_rectPrimaryBtn.X - S(10) - cancelW, btnY, cancelW, btnH);

            DrawTextButton(g, _rectSecondaryBtn, "取消", "secondary");
            DrawPrimaryFilledButton(g, _rectPrimaryBtn, "卸载", "primary", true);
        }

        private void DrawWorkingProgressBody(Graphics g, Rectangle cardRect)
        {
            string workTitle = _isUninstallMode ? "正在卸载 PhonAcq" : "正在安装 PhonAcq";
            using (Font tFont = new Font("Microsoft YaHei UI", Sf(14.5f), FontStyle.Bold, GraphicsUnit.Pixel))
            using (SolidBrush tb = new SolidBrush(_theme.OnSurface))
            {
                g.DrawString(workTitle, tFont, tb, S(46), cardRect.Y + S(44));
            }

            int shownPct = Math.Max(0, Math.Min(100, (int)Math.Round(_visualProgress)));
            using (Font pctFont = new Font("Segoe UI Semibold", Sf(15f), FontStyle.Bold, GraphicsUnit.Pixel))
            using (SolidBrush pctBrush = new SolidBrush(_theme.Primary))
            {
                g.DrawString(
                    String.Format("{0}%", shownPct),
                    pctFont,
                    pctBrush,
                    new RectangleF(S(46), cardRect.Y + S(43), cardRect.Width - S(44), S(28)),
                    _sfRightTop);
            }

            // Smooth M3 LinearProgressIndicator with subtle moving highlight shimmer
            int trackX = S(46);
            int trackY = cardRect.Y + S(88);
            int trackW = cardRect.Width - S(44);
            int trackH = S(10);
            Rectangle trackRect = new Rectangle(trackX, trackY, trackW, trackH);
            using (GraphicsPath tp = CreateRoundRect(trackRect, trackH / 2))
            using (SolidBrush trkBrush = new SolidBrush(_theme.PrimaryContainer))
            {
                g.FillPath(trkBrush, tp);
            }

            if (_visualProgress > 0.5f)
            {
                int fillW = Math.Max(trackH, (int)Math.Round((trackW * Math.Min(100f, _visualProgress)) / 100.0f));
                Rectangle fillRect = new Rectangle(trackX, trackY, Math.Min(trackW, fillW), trackH);
                using (GraphicsPath fp = CreateRoundRect(fillRect, trackH / 2))
                using (SolidBrush fillBrush = new SolidBrush(_theme.Primary))
                {
                    g.FillPath(fillBrush, fp);

                    // Moving subtle highlight sweep across active progress fill
                    GraphicsState saved = g.Save();
                    g.SetClip(fp, CombineMode.Intersect);
                    float sweepX = fillRect.X - S(40) + (fillRect.Width + S(80)) * (_progressShimmerPhase / 1.6f);
                    RectangleF sweepRect = new RectangleF(sweepX, fillRect.Y, S(56), fillRect.Height);
                    using (LinearGradientBrush shimmer = new LinearGradientBrush(
                        sweepRect,
                        Color.FromArgb(0, 255, 255, 255),
                        Color.FromArgb(_theme.IsDark ? 55 : 75, 255, 255, 255),
                        0f))
                    {
                        ColorBlend blend = new ColorBlend(3);
                        blend.Colors = new Color[]
                        {
                            Color.FromArgb(0, 255, 255, 255),
                            Color.FromArgb(_theme.IsDark ? 55 : 75, 255, 255, 255),
                            Color.FromArgb(0, 255, 255, 255)
                        };
                        blend.Positions = new float[] { 0f, 0.5f, 1f };
                        shimmer.InterpolationColors = blend;
                        g.FillRectangle(shimmer, sweepRect);
                    }
                    g.Restore(saved);
                }
            }

            using (Font stFont = new Font("Microsoft YaHei UI", Sf(12.2f), FontStyle.Regular, GraphicsUnit.Pixel))
            using (SolidBrush stBrush = new SolidBrush(_theme.OnSurfaceVariant))
            {
                g.DrawString(_statusMessage, stFont, stBrush, S(46), cardRect.Y + S(122));
            }
        }

        private void DrawCompletedBody(Graphics g, int w, Rectangle cardRect)
        {
            float checkEase = EaseOutCubic(_completeCheckAnim);
            int cSize = S(52);
            Rectangle circleRect = new Rectangle(S(46), cardRect.Y + S(52), cSize, cSize);
            using (SolidBrush fill = new SolidBrush(_theme.SecondaryContainer))
            {
                g.FillEllipse(fill, circleRect);
            }

            if (checkEase > 0.02f)
            {
                PointF p1 = new PointF(circleRect.X + Sf(15f), circleRect.Y + Sf(27f));
                PointF p2 = new PointF(circleRect.X + Sf(22.5f), circleRect.Y + Sf(34.5f));
                PointF p3 = new PointF(circleRect.X + Sf(37.5f), circleRect.Y + Sf(18f));
                using (Pen checkPen = new Pen(_theme.Primary, Math.Max(2.4f, Sf(2.6f))))
                {
                    checkPen.StartCap = LineCap.Round;
                    checkPen.EndCap = LineCap.Round;
                    checkPen.LineJoin = LineJoin.Round;

                    if (checkEase <= 0.4f)
                    {
                        float t1 = checkEase / 0.4f;
                        PointF mid = new PointF(p1.X + (p2.X - p1.X) * t1, p1.Y + (p2.Y - p1.Y) * t1);
                        g.DrawLine(checkPen, p1, mid);
                    }
                    else
                    {
                        float t2 = (checkEase - 0.4f) / 0.6f;
                        PointF end = new PointF(p2.X + (p3.X - p2.X) * t2, p2.Y + (p3.Y - p2.Y) * t2);
                        g.DrawLines(checkPen, new PointF[] { p1, p2, end });
                    }
                }
            }

            int textX = circleRect.Right + S(18);
            using (Font hFont = new Font("Microsoft YaHei UI", Sf(16.5f), FontStyle.Bold, GraphicsUnit.Pixel))
            using (SolidBrush hb = new SolidBrush(_theme.OnSurface))
            {
                string doneTitle = _isUninstallMode ? "PhonAcq 已卸载" : "安装完成";
                g.DrawString(doneTitle, hFont, hb, textX, cardRect.Y + S(50));
            }

            using (Font dFont = new Font("Microsoft YaHei UI", Sf(12.2f), FontStyle.Regular, GraphicsUnit.Pixel))
            using (SolidBrush db = new SolidBrush(_theme.OnSurfaceVariant))
            {
                string doneDesc = _isUninstallMode
                    ? "程序文件已移除，本地录音与调查字表数据均已保留。"
                    : "PhonAcq 已准备就绪，现在可以开始语音采录与声学分析。";
                RectangleF dr = new RectangleF(textX, cardRect.Y + S(82), cardRect.Right - textX - S(22), S(56));
                g.DrawString(doneDesc, dFont, db, dr);
            }

            int btnY = S(316);
            int btnH = S(40);
            int rightEdge = w - S(24);

            if (_isUninstallMode)
            {
                int btnW = S(104);
                _rectPrimaryBtn = new Rectangle(rightEdge - btnW, btnY, btnW, btnH);
                DrawPrimaryFilledButton(g, _rectPrimaryBtn, "完成", "primary", false);
            }
            else
            {
                int openW = S(136);
                int closeW = S(76);
                _rectPrimaryBtn = new Rectangle(rightEdge - openW, btnY, openW, btnH);
                _rectSecondaryBtn = new Rectangle(_rectPrimaryBtn.X - S(10) - closeW, btnY, closeW, btnH);

                DrawTextButton(g, _rectSecondaryBtn, "关闭", "secondary");
                DrawPrimaryFilledButton(g, _rectPrimaryBtn, "打开 PhonAcq", "primary", false);
            }
        }

        private void DrawErrorBody(Graphics g, int w, Rectangle cardRect)
        {
            using (Font hFont = new Font("Microsoft YaHei UI", Sf(14.5f), FontStyle.Bold, GraphicsUnit.Pixel))
            using (SolidBrush hb = new SolidBrush(_theme.OnErrorContainer))
            {
                g.DrawString("未能完成操作", hFont, hb, S(46), cardRect.Y + S(28));
            }

            using (Font f = new Font("Microsoft YaHei UI", Sf(12.2f), FontStyle.Regular, GraphicsUnit.Pixel))
            using (SolidBrush tb = new SolidBrush(_theme.OnErrorContainer))
            {
                RectangleF tr = new RectangleF(S(46), cardRect.Y + S(62), cardRect.Width - S(44), S(120));
                g.DrawString(_errorMessage, f, tb, tr);
            }

            int btnY = S(316);
            int btnH = S(40);
            int retryW = S(96);
            int closeW = S(76);
            int rightEdge = w - S(24);

            _rectPrimaryBtn = new Rectangle(rightEdge - retryW, btnY, retryW, btnH);
            _rectSecondaryBtn = new Rectangle(_rectPrimaryBtn.X - S(10) - closeW, btnY, closeW, btnH);

            DrawTextButton(g, _rectSecondaryBtn, "关闭", "secondary");
            DrawPrimaryFilledButton(g, _rectPrimaryBtn, "重试", "primary", false);
        }

        private void DrawPrimaryFilledButton(Graphics g, Rectangle rawRect, string text, string id, bool danger)
        {
            float hover = GetHover(id);
            float press = GetPress(id);
            Rectangle r = ApplyPressScale(rawRect, press);

            Color baseFill = danger ? _theme.Error : _theme.Primary;
            Color hoverFill = danger ? _theme.ErrorHover : _theme.PrimaryHover;
            Color fill = LerpColor(baseFill, hoverFill, hover);
            Color fg = danger ? _theme.OnError : _theme.OnPrimary;

            using (GraphicsPath p = CreateRoundRect(r, r.Height / 2))
            using (SolidBrush b = new SolidBrush(fill))
            using (Font f = new Font("Microsoft YaHei UI", Sf(13.2f), FontStyle.Bold, GraphicsUnit.Pixel))
            using (SolidBrush tb = new SolidBrush(fg))
            {
                g.FillPath(b, p);
                DrawRipplesForControl(g, rawRect, rawRect.Height / 2, true);
                g.DrawString(text, f, tb, r, _sfCenter);
            }
        }

        private void DrawTonalButton(Graphics g, Rectangle rawRect, string text, string id)
        {
            float hover = GetHover(id);
            float press = GetPress(id);
            Rectangle r = ApplyPressScale(rawRect, press);

            Color fill = LerpColor(_theme.SecondaryContainer, _theme.SecondaryContainerHover, hover);
            using (GraphicsPath p = CreateRoundRect(r, r.Height / 2))
            using (SolidBrush b = new SolidBrush(fill))
            using (Font f = new Font("Microsoft YaHei UI", Sf(12.2f), FontStyle.Bold, GraphicsUnit.Pixel))
            using (SolidBrush tb = new SolidBrush(_theme.OnSecondaryContainer))
            {
                g.FillPath(b, p);
                DrawRipplesForControl(g, rawRect, rawRect.Height / 2, false);
                g.DrawString(text, f, tb, r, _sfCenter);
            }
        }

        private void DrawTextButton(Graphics g, Rectangle rawRect, string text, string id)
        {
            float hover = GetHover(id);
            float press = GetPress(id);
            Rectangle r = ApplyPressScale(rawRect, press);

            if (hover > 0.01f)
            {
                int a = (int)Math.Round(255f * hover);
                using (GraphicsPath p = CreateRoundRect(r, r.Height / 2))
                using (SolidBrush b = new SolidBrush(Color.FromArgb(a, _theme.SurfaceContainerHigh)))
                {
                    g.FillPath(b, p);
                }
            }
            DrawRipplesForControl(g, rawRect, rawRect.Height / 2, false);

            Color fg = LerpColor(_theme.OnSurfaceVariant, _theme.Primary, hover * 0.75f);
            using (Font f = new Font("Microsoft YaHei UI", Sf(12.8f), FontStyle.Bold, GraphicsUnit.Pixel))
            using (SolidBrush tb = new SolidBrush(fg))
            {
                g.DrawString(text, f, tb, r, _sfCenter);
            }
        }

        private void DrawMaterialSwitchRow(
            Graphics g,
            Rectangle rowRect,
            string label,
            bool isChecked,
            float switchAnim,
            string id)
        {
            float hover = GetHover(id);
            float press = GetPress(id);

            // Subtle M3 hover state layer across the row
            if (hover > 0.01f)
            {
                int a = (int)Math.Round(_theme.StateLayerHover.A * hover * 1.4f);
                using (GraphicsPath rp = CreateRoundRect(rowRect, S(10)))
                using (SolidBrush rb = new SolidBrush(Color.FromArgb(Math.Min(255, a), _theme.StateLayerHover.R, _theme.StateLayerHover.G, _theme.StateLayerHover.B)))
                {
                    g.FillPath(rb, rp);
                }
            }
            DrawRipplesForControl(g, rowRect, S(10), false);

            // Label on left
            using (Font f = new Font("Microsoft YaHei UI", Sf(12.5f), FontStyle.Regular, GraphicsUnit.Pixel))
            using (SolidBrush tb = new SolidBrush(_theme.OnSurface))
            {
                g.DrawString(label, f, tb, new RectangleF(rowRect.X + S(10), rowRect.Y, rowRect.Width - S(80), rowRect.Height), _sfLeftMiddle);
            }

            // Google Material 3 Expressive Switch on right
            int swW = S(46);
            int swH = S(26);
            int swX = rowRect.Right - S(10) - swW;
            int swY = rowRect.Y + (rowRect.Height - swH) / 2;
            Rectangle trackRect = new Rectangle(swX, swY, swW, swH);

            float t = Math.Max(0f, Math.Min(1f, switchAnim));
            Color trackFill = LerpColor(_theme.SurfaceContainerHighest, _theme.Primary, t);
            using (GraphicsPath tp = CreateRoundRect(trackRect, swH / 2))
            using (SolidBrush trackBrush = new SolidBrush(trackFill))
            {
                g.FillPath(trackBrush, tp);
                if (t < 0.99f)
                {
                    int borderAlpha = (int)Math.Round(255f * (1f - t));
                    Color borderCol = LerpColor(_theme.Outline, _theme.OnSurface, hover * 0.35f);
                    using (Pen trackBorder = new Pen(Color.FromArgb(borderAlpha, borderCol.R, borderCol.G, borderCol.B), Math.Max(1.4f, Sf(1.6f))))
                    {
                        g.DrawPath(trackBorder, tp);
                    }
                }
            }

            // Thumb morphs from 14px unchecked -> 20px checked, slightly expanding on press
            float baseThumb = Sf(14f) + Sf(6f) * t;
            float thumbSz = baseThumb + Sf(2.2f) * press;
            float leftCx = swX + Sf(13f);
            float rightCx = swX + swW - Sf(13f);
            float thumbCx = leftCx + (rightCx - leftCx) * t;
            float thumbCy = swY + swH / 2.0f;

            RectangleF thumbRect = new RectangleF(thumbCx - thumbSz / 2f, thumbCy - thumbSz / 2f, thumbSz, thumbSz);
            Color thumbCol = LerpColor(_theme.Outline, _theme.OnPrimary, t);
            if (t < 0.5f && hover > 0.01f)
            {
                thumbCol = LerpColor(thumbCol, _theme.OnSurfaceVariant, hover * 0.5f);
            }
            using (SolidBrush thumbBrush = new SolidBrush(thumbCol))
            {
                g.FillEllipse(thumbBrush, thumbRect);
            }

            // Draw M3 checkmark inside thumb when switched ON
            if (t > 0.35f)
            {
                float iconAlpha = Math.Max(0f, Math.Min(1f, (t - 0.35f) / 0.65f));
                int a = (int)Math.Round(255f * iconAlpha);
                using (Pen ckPen = new Pen(Color.FromArgb(a, _theme.Primary.R, _theme.Primary.G, _theme.Primary.B), Math.Max(1.5f, Sf(1.7f))))
                {
                    ckPen.StartCap = LineCap.Round;
                    ckPen.EndCap = LineCap.Round;
                    ckPen.LineJoin = LineJoin.Round;
                    float sScale = 0.7f + 0.3f * iconAlpha;
                    PointF[] ckPts = new PointF[]
                    {
                        new PointF(thumbCx - Sf(3.6f) * sScale, thumbCy + Sf(0.2f) * sScale),
                        new PointF(thumbCx - Sf(0.9f) * sScale, thumbCy + Sf(3.0f) * sScale),
                        new PointF(thumbCx + Sf(3.8f) * sScale, thumbCy - Sf(2.6f) * sScale)
                    };
                    g.DrawLines(ckPen, ckPts);
                }
            }
        }

        private string HitTestId(Point pt)
        {
            if (_rectCloseBtn.Contains(pt) && _stage != SetupStage.Working) return "close";
            if (_rectMinBtn.Contains(pt)) return "min";
            if (_rectPrimaryBtn.Contains(pt)) return "primary";
            if (_rectSecondaryBtn.Contains(pt)) return "secondary";
            if (_rectBrowseBtn.Contains(pt)) return "browse";
            if (_rectRowDesktop.Contains(pt)) return "row_desktop";
            if (_rectRowStartMenu.Contains(pt)) return "row_start";
            return null;
        }

        protected override void OnMouseMove(MouseEventArgs e)
        {
            base.OnMouseMove(e);
            string hit = HitTestId(e.Location);
            if (hit != _hoveredId)
            {
                _hoveredId = hit;
                Cursor = hit != null ? Cursors.Hand : Cursors.Default;
                EnsureAnimRunning();
                Invalidate();
            }
        }

        protected override void OnMouseLeave(EventArgs e)
        {
            base.OnMouseLeave(e);
            if (_hoveredId != null || _pressedId != null)
            {
                _hoveredId = null;
                _pressedId = null;
                ReleaseRipples();
                Cursor = Cursors.Default;
                EnsureAnimRunning();
                Invalidate();
            }
        }

        protected override void OnMouseDown(MouseEventArgs e)
        {
            base.OnMouseDown(e);
            if (e.Button != MouseButtons.Left) return;

            string hit = HitTestId(e.Location);
            if (hit == null && e.Y <= S(88))
            {
                NativeMethods.ReleaseCapture();
                NativeMethods.SendMessage(Handle, NativeMethods.WM_NCLBUTTONDOWN, NativeMethods.HTCAPTION, 0);
                return;
            }

            if (hit != null)
            {
                _pressedId = hit;
                TriggerRipple(hit, e.Location);
                EnsureAnimRunning();
                Invalidate();
            }
        }

        protected override void OnMouseUp(MouseEventArgs e)
        {
            base.OnMouseUp(e);
            if (e.Button != MouseButtons.Left) return;

            string wasPressed = _pressedId;
            _pressedId = null;
            ReleaseRipples();
            if (wasPressed != null)
            {
                EnsureAnimRunning();
                Invalidate();
            }

            string hit = HitTestId(e.Location);
            if (hit == null || hit != wasPressed) return;

            if (hit == "min")
            {
                WindowState = FormWindowState.Minimized;
            }
            else if (hit == "close")
            {
                if (_stage != SetupStage.Working) Close();
            }
            else if (hit == "browse")
            {
                string picked = ModernFolderBrowser.PickFolder(Handle, _installDir, "选择 PhonAcq 安装位置");
                if (!string.IsNullOrEmpty(picked))
                {
                    string pickedLeaf = Path.GetFileName(picked.TrimEnd('\\', '/'));
                    if (InstallerEngine.IsProtectedRootOrUserFolder(picked) ||
                        !string.Equals(pickedLeaf, InstallerEngine.APP_NAME, StringComparison.OrdinalIgnoreCase))
                    {
                        picked = Path.Combine(picked, InstallerEngine.APP_NAME);
                    }
                    _installDir = picked;
                    _pathTextBox.Text = _installDir;
                    _pathTextBox.SelectionLength = 0;
                    _pathTextBox.SelectionStart = _pathTextBox.Text.Length;
                    Invalidate();
                }
            }
            else if (hit == "row_desktop")
            {
                _optDesktopShortcut = !_optDesktopShortcut;
                EnsureAnimRunning();
                Invalidate();
            }
            else if (hit == "row_start")
            {
                _optStartMenuShortcut = !_optStartMenuShortcut;
                EnsureAnimRunning();
                Invalidate();
            }
            else if (hit == "primary")
            {
                HandlePrimaryAction();
            }
            else if (hit == "secondary")
            {
                Close();
            }
        }

        private void HandlePrimaryAction()
        {
            if (_stage == SetupStage.Completed)
            {
                if (!_isUninstallMode)
                {
                    LaunchInstalledApp();
                }
                Close();
                return;
            }

            if (_stage != SetupStage.Ready && _stage != SetupStage.Error) return;

            if (!_isUninstallMode && _payload == null)
            {
                _stage = SetupStage.Error;
                _errorMessage = "安装包数据不完整，请重新下载 PhonAcq 安装程序。";
                _stageTransitionAnim = 0.0f;
                LayoutPathTextBox();
                EnsureAnimRunning();
                Invalidate();
                return;
            }

            _stage = SetupStage.Working;
            _progressPercent = 2;
            _visualProgress = 2f;
            _statusMessage = _isUninstallMode ? "正在准备卸载..." : "正在准备安装...";
            _stageTransitionAnim = 0.0f;
            LayoutPathTextBox();
            EnsureAnimRunning();
            Invalidate();

            string targetDir = _installDir;
            bool mkDesktop = _optDesktopShortcut;
            bool mkStart = _optStartMenuShortcut;
            string selfExe = Application.ExecutablePath;

            Thread worker = new Thread(delegate()
            {
                try
                {
                    string finalInstallDir = targetDir;
                    if (_isUninstallMode)
                    {
                        InstallerEngine.PerformUninstall(targetDir, selfExe, UpdateProgressSafe);
                    }
                    else
                    {
                        finalInstallDir = InstallerEngine.PerformInstall(
                            selfExe,
                            _payload,
                            targetDir,
                            mkDesktop,
                            mkStart,
                            _legacyMsiCodes,
                            UpdateProgressSafe);
                    }

                    if (!IsDisposed)
                    {
                        BeginInvoke((MethodInvoker)delegate
                        {
                            if (!_isUninstallMode && !string.IsNullOrEmpty(finalInstallDir))
                            {
                                _installDir = finalInstallDir;
                            }
                            _stage = SetupStage.Completed;
                            _stageTransitionAnim = 0.0f;
                            _completeCheckAnim = 0.0f;
                            LayoutPathTextBox();
                            EnsureAnimRunning();
                            Invalidate();
                        });
                    }
                }
                catch (Exception ex)
                {
                    if (!IsDisposed)
                    {
                        BeginInvoke((MethodInvoker)delegate
                        {
                            _stage = SetupStage.Error;
                            _errorMessage = ex.Message;
                            _stageTransitionAnim = 0.0f;
                            LayoutPathTextBox();
                            EnsureAnimRunning();
                            Invalidate();
                        });
                    }
                }
            });
            worker.IsBackground = true;
            worker.Start();
        }

        private void UpdateProgressSafe(int pct, string msg)
        {
            if (IsDisposed || !IsHandleCreated) return;
            try
            {
                BeginInvoke((MethodInvoker)delegate
                {
                    _progressPercent = Math.Max(0, Math.Min(100, pct));
                    _statusMessage = msg ?? "";
                    EnsureAnimRunning();
                    Invalidate();
                });
            }
            catch
            {
            }
        }

        private void LaunchInstalledApp()
        {
            try
            {
                string mainExe = Path.Combine(_installDir, "PhonAcq.exe");
                if (File.Exists(mainExe))
                {
                    ProcessStartInfo psi = new ProcessStartInfo();
                    psi.FileName = mainExe;
                    psi.WorkingDirectory = _installDir;
                    psi.UseShellExecute = true;
                    Process.Start(psi);
                }
            }
            catch
            {
            }
        }
    }

    internal static class Program
    {
        // Replaced at build time by Gradle packageWindowsSetup if -PappVersion is provided
        public const string BUILD_APP_VERSION = "__PHONACQ_VERSION__";

        [STAThread]
        public static int Main(string[] args)
        {
            NativeMethods.HardenDllSearchPath();

            if (args != null && args.Length > 0 && string.Equals(args[0], "--cleanup-worker", StringComparison.OrdinalIgnoreCase))
            {
                return InstallerEngine.RunDeferredCleanupWorker();
            }

            NativeMethods.EnableHighDpi();
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);

            string selfExe = Application.ExecutablePath;
            string selfName = Path.GetFileName(selfExe) ?? "";
            bool isUninstall = selfName.StartsWith("Uninstall", StringComparison.OrdinalIgnoreCase);
            bool isSilent = false;
            string customDir = null;

            if (args != null)
            {
                for (int i = 0; i < args.Length; i++)
                {
                    string a = args[i] ?? "";
                    if (string.Equals(a, "--uninstall", StringComparison.OrdinalIgnoreCase) ||
                        string.Equals(a, "/uninstall", StringComparison.OrdinalIgnoreCase))
                    {
                        isUninstall = true;
                    }
                    else if (string.Equals(a, "--silent", StringComparison.OrdinalIgnoreCase) ||
                             string.Equals(a, "/S", StringComparison.OrdinalIgnoreCase) ||
                             string.Equals(a, "/quiet", StringComparison.OrdinalIgnoreCase))
                    {
                        isSilent = true;
                    }
                    else if (a.StartsWith("--dir=", StringComparison.OrdinalIgnoreCase))
                    {
                        customDir = a.Substring(6).Trim('"');
                    }
                }
            }

            string ver = BUILD_APP_VERSION.StartsWith("__") ? "2.0.5" : BUILD_APP_VERSION;
            PayloadDescriptor payload = isUninstall ? null : InstallerEngine.ReadPayloadDescriptor(selfExe, ver);

            if (isSilent)
            {
                try
                {
                    string detectedDir;
                    string detectedVer;
                    List<string> msiCodes;
                    InstallerEngine.DetectExistingInstallation(out detectedDir, out detectedVer, out msiCodes);

                    if (isUninstall)
                    {
                        string target = InstallerEngine.ResolveUninstallDir(detectedDir, selfExe);
                        InstallerEngine.PerformUninstall(target, selfExe, null);
                        InstallerEngine.LaunchPendingSelfCleanup();
                        return 0;
                    }
                    else if (payload != null)
                    {
                        string target = !string.IsNullOrEmpty(customDir)
                            ? customDir
                            : InstallerEngine.GetDefaultInstallDir(detectedDir);
                        InstallerEngine.PerformInstall(selfExe, payload, target, true, true, msiCodes, null);
                        return 0;
                    }
                    return 2;
                }
                catch
                {
                    return 1;
                }
            }

            Application.Run(new PhonAcqInstallerForm(isUninstall, ver, payload));
            InstallerEngine.LaunchPendingSelfCleanup();
            return 0;
        }
    }
}
