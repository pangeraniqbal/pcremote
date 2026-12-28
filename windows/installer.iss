; AllDeck Official Windows Installer (Inno Setup 6)
; - Update langsung menimpa versi lama (termasuk upgrade mulus dari PC Remote v24.x -> AllDeck v25.0)
; - Pairing, sertifikat TLS, soundboard, & Task Scheduler Admin otomatis dimigrasikan tanpa perlu pairing ulang!
; - Otomatis menghentikan AllDeck.exe / PCRemote.exe yang berjalan di tray sebelum menyalin file baru
; - Otomatis mengizinkan port Firewall 45820 TCP/UDP
; - Opsional (tercentang bawaan): otomatis memasang driver ViGEmBus (Gamepad Xbox 360) + Virtual Display Driver (Layar Eksternal)
; - Uninstall otomatis menghapus driver yang dipasang AllDeck, Task Scheduler Admin, & aturan Firewall

#ifndef MyAppVersion
  #define MyAppVersion "27.5"
#endif

[Setup]
AppId={{8E9F4A12-6C5B-4B8F-9E2A-71D0C4F93B21}
AppName=AllDeck
AppVersion={#MyAppVersion}
AppVerName=AllDeck {#MyAppVersion}
AppPublisher=AllDeck
DefaultDirName={autopf}\AllDeck
DefaultGroupName=AllDeck
OutputDir=..\out
OutputBaseFilename=all deck_{#MyAppVersion}
SetupIconFile=alldeck.ico
Compression=lzma2/max
SolidCompression=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=admin
CloseApplications=force
CloseApplicationsFilter=AllDeck.exe,PCRemote.exe
RestartApplications=no
WizardStyle=modern
DisableProgramGroupPage=yes
UninstallDisplayName=AllDeck
UninstallDisplayIcon={app}\AllDeck.exe

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Shortcuts:"
Name: "drivers"; Description: "Automatically install Gamepad (ViGEmBus), External Display (Virtual Display), Wireless Mic (VB-CABLE) && USB Plug && Play (ADB)"; GroupDescription: "Extra Drivers (requires internet, automatically removed completely on uninstall):"

[InstallDelete]
; Bersihkan executable & pintasan lama dari versi PC Remote agar tidak terjadi duplikat
Type: files; Name: "{app}\PCRemote.exe"
Type: files; Name: "{autoprograms}\PC Remote.lnk"
Type: files; Name: "{autodesktop}\PC Remote.lnk"

[Files]
Source: "..\out\AllDeck.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\out\AllDeckVCam.dll"; DestDir: "{app}"; Flags: ignoreversion restartreplace uninsrestartdelete

[Icons]
Name: "{autoprograms}\AllDeck"; Filename: "{app}\AllDeck.exe"
Name: "{autodesktop}\AllDeck"; Filename: "{app}\AllDeck.exe"; Tasks: desktopicon

[Run]
; Izinkan port AllDeck di Windows Firewall otomatis (bersihkan rule lama PCRemote bila ada)
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""PCRemote TCP"""; Flags: runhidden waituntilterminated; StatusMsg: "Configuring Firewall rules..."
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""PCRemote UDP"""; Flags: runhidden waituntilterminated; StatusMsg: "Configuring Firewall rules..."
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""AllDeck TCP"""; Flags: runhidden waituntilterminated; StatusMsg: "Configuring Firewall rules..."
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""AllDeck UDP"""; Flags: runhidden waituntilterminated; StatusMsg: "Configuring Firewall rules..."
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""AllDeck TCP"" dir=in action=allow protocol=TCP localport=45820 profile=any"; Flags: runhidden waituntilterminated; StatusMsg: "Configuring Firewall rules..."
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""AllDeck UDP"" dir=in action=allow protocol=UDP localport=45820 profile=any"; Flags: runhidden waituntilterminated; StatusMsg: "Configuring Firewall rules..."
; Migrasikan auto-start Task Scheduler / Registry dari PC Remote ke AllDeck secara otomatis
Filename: "{app}\AllDeck.exe"; Parameters: "--migrate-autostart"; Flags: runhidden waituntilterminated; StatusMsg: "Syncing auto-start settings..."
; Daftarkan komponen Pro Webcam Windows 11 (offline, 0 kamera aktif saat idle, otomatis dihapus saat uninstall)
Filename: "{app}\AllDeck.exe"; Parameters: "--register-vcam"; Flags: runhidden waituntilterminated; StatusMsg: "Registering Pro Webcam component..."
; Pasang otomatis driver ViGEmBus, MttVDD, & VB-CABLE jika belum terpasang (skip otomatis jika sudah ada!)
Filename: "{app}\AllDeck.exe"; Parameters: "--install-drivers"; Tasks: drivers; Flags: runhidden waituntilterminated; StatusMsg: "Installing Gamepad, External Display, Wireless Mic & USB Plug & Play components (may take 20-50 seconds)..."
; Pastikan layar #2 virtual (MttVDD) selalu tersembunyi bersih saat idle setelah install / update
Filename: "{app}\AllDeck.exe"; Parameters: "--vdd-idle-clean"; Flags: runhidden waituntilterminated; StatusMsg: "Finalizing virtual display state..."
; Jalankan AllDeck setelah pemasangan / update selesai (di sesi user normal)
Filename: "{app}\AllDeck.exe"; Description: "Launch AllDeck"; Flags: nowait postinstall skipifsilent runasoriginaluser

[UninstallRun]
; Tutup AllDeck / PCRemote yang mungkin sedang berjalan lalu hapus driver yang dipasang AllDeck + Task Admin + Firewall
Filename: "taskkill.exe"; Parameters: "/F /IM AllDeck.exe"; Flags: runhidden waituntilterminated; RunOnceId: "KillAllDeck"
Filename: "taskkill.exe"; Parameters: "/F /IM PCRemote.exe"; Flags: runhidden waituntilterminated; RunOnceId: "KillPCRemote"
Filename: "{app}\AllDeck.exe"; Parameters: "--uninstall-drivers-owned"; Flags: runhidden waituntilterminated; RunOnceId: "CleanupDrivers"

[UninstallDelete]
Type: filesandordirs; Name: "{commonappdata}\AllDeck"

[Code]
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  ResultCode: Integer;
  I: Integer;
begin
  // Pastikan AllDeck / PC Remote yang berjalan di tray (termasuk mode Admin) ditutup 100% bersih sebelum file ditimpa
  for I := 0 to 4 do
  begin
    Exec('taskkill.exe', '/F /IM AllDeck.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
    Exec('taskkill.exe', '/F /IM PCRemote.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
    Sleep(250);
  end;
  Result := '';
end;
