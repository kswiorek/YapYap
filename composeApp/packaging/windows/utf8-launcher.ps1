# Declares UTF-8 as the code page of the launcher jpackage made. It hands Java its paths as single-byte text, so without
# this the app does not start from a folder whose name has letters the system's code page lacks, such as the home of a
# user called Lukasz (with a Polish L) on an English Windows. The rest of the launcher's manifest stays.
param([Parameter(Mandatory)][string]$Launcher)
$ErrorActionPreference = 'Stop'
Add-Type @'
using System;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;

public static class LauncherManifest {
    const uint LOAD_LIBRARY_AS_DATAFILE = 2;
    static readonly IntPtr RT_MANIFEST = (IntPtr)24, CREATEPROCESS_MANIFEST = (IntPtr)1;
    static ushort language;

    delegate bool LanguageCallback(IntPtr module, IntPtr type, IntPtr name, ushort language, IntPtr parameter);

    [DllImport("kernel32", CharSet = CharSet.Unicode, SetLastError = true)] static extern IntPtr LoadLibraryExW(string file, IntPtr reserved, uint flags);
    [DllImport("kernel32", SetLastError = true)] static extern bool FreeLibrary(IntPtr module);
    [DllImport("kernel32", SetLastError = true)] static extern bool EnumResourceLanguagesW(IntPtr module, IntPtr type, IntPtr name, LanguageCallback callback, IntPtr parameter);
    [DllImport("kernel32", SetLastError = true)] static extern IntPtr FindResourceExW(IntPtr module, IntPtr type, IntPtr name, ushort language);
    [DllImport("kernel32", SetLastError = true)] static extern IntPtr LoadResource(IntPtr module, IntPtr resource);
    [DllImport("kernel32")] static extern IntPtr LockResource(IntPtr data);
    [DllImport("kernel32")] static extern int SizeofResource(IntPtr module, IntPtr resource);
    [DllImport("kernel32", CharSet = CharSet.Unicode, SetLastError = true)] static extern IntPtr BeginUpdateResourceW(string file, bool deleteExisting);
    [DllImport("kernel32", SetLastError = true)] static extern bool UpdateResourceW(IntPtr update, IntPtr type, IntPtr name, ushort language, byte[] data, int size);
    [DllImport("kernel32", SetLastError = true)] static extern bool EndUpdateResourceW(IntPtr update, bool discard);

    static void Check(bool ok) { if (!ok) throw new Win32Exception(); }

    public static string Read(string file) {
        IntPtr module = LoadLibraryExW(file, IntPtr.Zero, LOAD_LIBRARY_AS_DATAFILE);
        Check(module != IntPtr.Zero);
        try {
            EnumResourceLanguagesW(module, RT_MANIFEST, CREATEPROCESS_MANIFEST, (m, t, n, l, p) => { language = l; return false; }, IntPtr.Zero);
            IntPtr resource = FindResourceExW(module, RT_MANIFEST, CREATEPROCESS_MANIFEST, language);
            Check(resource != IntPtr.Zero);
            byte[] bytes = new byte[SizeofResource(module, resource)];
            Marshal.Copy(LockResource(LoadResource(module, resource)), bytes, 0, bytes.Length);
            return Encoding.UTF8.GetString(bytes);
        } finally { FreeLibrary(module); }
    }

    public static void Write(string file, string manifest) {
        byte[] bytes = Encoding.UTF8.GetBytes(manifest);
        IntPtr update = BeginUpdateResourceW(file, false);
        Check(update != IntPtr.Zero);
        Check(UpdateResourceW(update, RT_MANIFEST, CREATEPROCESS_MANIFEST, language, bytes, bytes.Length));
        Check(EndUpdateResourceW(update, false));
    }
}
'@

$manifest = [LauncherManifest]::Read($Launcher)
if ($manifest -match 'activeCodePage') { exit 0 }
$end = '</assembly>'
if (-not $manifest.TrimEnd().EndsWith($end)) { throw "Unexpected manifest in ${Launcher}: $manifest" }
$utf8 = '<application xmlns="urn:schemas-microsoft-com:asm.v3"><windowsSettings>' +
    '<activeCodePage xmlns="http://schemas.microsoft.com/SMI/2019/WindowsSettings">UTF-8</activeCodePage>' +
    '</windowsSettings></application>'
$file = Get-Item -LiteralPath $Launcher
$readOnly = $file.IsReadOnly
$file.IsReadOnly = $false
[LauncherManifest]::Write($file.FullName, $manifest.TrimEnd().Replace($end, $utf8 + $end))
$file.IsReadOnly = $readOnly
if ([LauncherManifest]::Read($file.FullName) -notmatch 'activeCodePage') { throw "The manifest of $Launcher did not change" }
