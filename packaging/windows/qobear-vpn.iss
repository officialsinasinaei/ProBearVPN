; QobearVPN Windows Installer Script (Inno Setup 6)
; Bundles Compose Desktop app + JRE, qobear-daemon.exe, wintun.dll, and VPN assets,
; and registers/starts the QobearVpnDaemon Windows Service.

#define MyAppName "ProBearVPN"
#ifndef MyAppVersion
  #define MyAppVersion "1.0.0"
#endif
#define MyAppPublisher "Qorvhex"
#define MyAppExeName "ProBearVPN.exe"
#define MyDaemonExeName "qobear-daemon.exe"
#define MyServiceName "QobearVpnDaemon"

[Setup]
AppId={{9A7E4F12-3B8C-4D6E-9F0A-1B2C3D4E5F60}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={autopf}\{#MyAppName}
DefaultGroupName={#MyAppName}
AllowNoIcons=yes
PrivilegesRequired=admin
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
Compression=lzma2/normal
SolidCompression=yes
WizardStyle=modern
SetupIconFile=qobear.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
OutputDir=dist
OutputBaseFilename=ProBearVPN-Setup-{#MyAppVersion}-win-x64
CloseApplications=yes
RestartApplications=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[InstallDelete]
; Remove previous hashed JARs and JRE runtime on upgrade so stale shared-jvm-*.jar never shadow new builds
Type: filesandordirs; Name: "{app}\app"
Type: filesandordirs; Name: "{app}\runtime"

[Files]
; Compose Desktop distributable (QobearVPN.exe + bundled JRE runtime + app jars)
Source: "..\..\desktopApp\build\compose\binaries\main\app\ProBearVPN\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs
; Privileged C++ OpenVPN 3 daemon + Wintun driver DLL
Source: "..\..\daemon\build\qobear-daemon.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\..\daemon\build\wintun.dll"; DestDir: "{app}"; Flags: ignoreversion
; Bundled OpenVPN profiles and GeoIP CIDR assets
Source: "..\..\app\src\main\assets\*"; DestDir: "{app}\assets"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{group}\{cm:UninstallProgram,{#MyAppName}}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#MyDaemonExeName}"; Parameters: "--install"; StatusMsg: "Registering QobearVPN Daemon Windows Service..."; Flags: runhidden waituntilterminated
Filename: "sc.exe"; Parameters: "start {#MyServiceName}"; StatusMsg: "Starting QobearVPN Daemon Windows Service..."; Flags: runhidden waituntilterminated
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "taskkill.exe"; Parameters: "/F /IM {#MyAppExeName}"; Flags: runhidden waituntilterminated; RunOnceId: "KillQobearGui"
Filename: "sc.exe"; Parameters: "stop {#MyServiceName}"; Flags: runhidden waituntilterminated; RunOnceId: "StopQobearService"
Filename: "{app}\{#MyDaemonExeName}"; Parameters: "--uninstall"; Flags: runhidden waituntilterminated; RunOnceId: "UninstallQobearService"

[Code]
procedure CurStepChanged(CurStep: TSetupStep);
var
  ResultCode: Integer;
begin
  if CurStep = ssInstall then
  begin
    // Stop running GUI and daemon service before overwriting binaries on upgrade
    Exec('taskkill.exe', '/F /IM ProBearVPN.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
    Exec('sc.exe', 'stop QobearVpnDaemon', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
    Sleep(800);
  end;
end;
