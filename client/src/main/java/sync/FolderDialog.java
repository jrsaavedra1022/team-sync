package sync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;

/**
 * El selector de carpetas del Explorador de Windows. Java solo ofrece uno para archivos, así que se
 * abre con PowerShell, sin instalar nada ni escribir ficheros.
 */
final class FolderDialog {
  private FolderDialog() {}

  static boolean available() {
    return System.getProperty("os.name").startsWith("Windows");
  }

  /**
   * Espera a que se cierre el diálogo. Vacío si se cancela; IOException si el equipo no permite
   * abrirlo.
   */
  static Optional<Path> pick(Path start) throws IOException, InterruptedException {
    var builder =
        new ProcessBuilder(
            "powershell.exe",
            "-NoProfile",
            "-NonInteractive",
            "-STA",
            "-Command",
            "Invoke-Expression ([Console]::In.ReadToEnd())");
    builder.environment().put("TS_START", start.toString());
    builder.redirectError(ProcessBuilder.Redirect.DISCARD);
    var process = builder.start();
    try (var in = process.getOutputStream()) {
      in.write(SCRIPT.getBytes(StandardCharsets.US_ASCII));
    }
    String out =
        new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
    int code = process.waitFor();
    if (code == 2) return Optional.empty();
    if (code != 0 || out.isEmpty()) throw new IOException("The Windows folder dialog is blocked");
    return Optional.of(Path.of(out));
  }

  private static final String SCRIPT =
      """
      $ErrorActionPreference = 'Stop'
      try {
      Add-Type -AssemblyName System.Windows.Forms
      Add-Type -TypeDefinition @'
      using System;
      using System.Runtime.InteropServices;
      public static class Picker {
        [ComImport, Guid("DC1C5A9C-E88A-4dde-A5A1-60F82A20AEF7")] class FileOpenDialog {}
        [ComImport, Guid("43826d1e-e718-42ee-bc55-a1e261c37bfe"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        interface IShellItem {
          void BindToHandler(IntPtr pbc, ref Guid bhid, ref Guid riid, out IntPtr ppv);
          void GetParent(out IShellItem ppsi);
          void GetDisplayName(uint sigdn, [MarshalAs(UnmanagedType.LPWStr)] out string name);
        }
        [ComImport, Guid("42f85136-db7e-439c-85f1-e4075d135fc8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        interface IFileDialog {
          [PreserveSig] int Show(IntPtr owner);
          void SetFileTypes(uint count, IntPtr types);
          void SetFileTypeIndex(uint index);
          void GetFileTypeIndex(out uint index);
          void Advise(IntPtr events, out uint cookie);
          void Unadvise(uint cookie);
          void SetOptions(uint options);
          void GetOptions(out uint options);
          void SetDefaultFolder(IShellItem item);
          void SetFolder(IShellItem item);
          void GetFolder(out IShellItem item);
          void GetCurrentSelection(out IShellItem item);
          void SetFileName([MarshalAs(UnmanagedType.LPWStr)] string name);
          void GetFileName([MarshalAs(UnmanagedType.LPWStr)] out string name);
          void SetTitle([MarshalAs(UnmanagedType.LPWStr)] string title);
          void SetOkButtonLabel([MarshalAs(UnmanagedType.LPWStr)] string text);
          void SetFileNameLabel([MarshalAs(UnmanagedType.LPWStr)] string text);
          void GetResult(out IShellItem item);
        }
        [DllImport("shell32.dll", CharSet = CharSet.Unicode, PreserveSig = false)]
        static extern void SHCreateItemFromParsingName(string path, IntPtr pbc, ref Guid riid, out IShellItem item);
        public static string Pick(IntPtr owner, string start) {
          var dialog = (IFileDialog)new FileOpenDialog();
          uint options;
          dialog.GetOptions(out options);
          dialog.SetOptions(options | 0x20 | 0x40);
          dialog.SetTitle("Select the folder to sync");
          try {
            var id = typeof(IShellItem).GUID;
            IShellItem folder;
            SHCreateItemFromParsingName(start, IntPtr.Zero, ref id, out folder);
            dialog.SetFolder(folder);
          } catch (Exception) { }
          if (dialog.Show(owner) != 0) return null;
          IShellItem chosen;
          dialog.GetResult(out chosen);
          string path;
          chosen.GetDisplayName(0x80058000, out path);
          return path;
        }
      }
      '@
      $owner = New-Object System.Windows.Forms.Form -Property @{ TopMost = $true; ShowInTaskbar = $false }
      $path = [Picker]::Pick($owner.Handle, $env:TS_START)
      if ($path -eq $null) { exit 2 }
      [Console]::OutputEncoding = [Text.Encoding]::UTF8
      [Console]::Out.Write($path)
      exit 0
      } catch { exit 1 }
      """;
}
