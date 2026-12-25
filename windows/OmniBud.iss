#define MyAppName "OmniBud"
#define MyAppVersion "1.2.1"
#define MyAppPublisher "OmniBud"
#define MyAppExeName "OmniBud.Windows.exe"

[Setup]
AppId={{8D6B5A7E-3B2F-4E9C-A7E5-5C8C4E91B201}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={autopf}\{#MyAppName}
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
OutputDir=installer
OutputBaseFilename=OmniBud-Setup-{#MyAppVersion}
SetupIconFile=OmniBud.Windows\omnibud.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
PrivilegesRequired=admin
CloseApplications=yes
RestartApplications=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"
Name: "autostart"; Description: "Start OmniBud automatically when Windows starts"; GroupDescription: "Startup:"
Name: "firewall"; Description: "Add Windows Firewall rules for LAN discovery, control & audio (Private network)"; GroupDescription: "Networking:"

[Files]
Source: "publish\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "OmniBud"; ValueData: """{app}\{#MyAppExeName}"""; Flags: uninsdeletevalue; Tasks: autostart

[Run]
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""OmniBud mDNS Discovery"" dir=in action=allow protocol=UDP localport=5353 profile=private"; Flags: runhidden waituntilterminated; Tasks: firewall
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""OmniBud UDP Discovery Fallback"" dir=in action=allow protocol=UDP localport=49152 profile=private"; Flags: runhidden waituntilterminated; Tasks: firewall
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""OmniBud WebSocket Control"" dir=in action=allow protocol=TCP localport=49153 profile=private"; Flags: runhidden waituntilterminated; Tasks: firewall
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""OmniBud UDP Audio Out"" dir=out action=allow protocol=UDP remoteport=49154 profile=private"; Flags: runhidden waituntilterminated; Tasks: firewall
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""OmniBud mDNS Discovery"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwMdns"
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""OmniBud UDP Discovery Fallback"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwUdpDisc"
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""OmniBud WebSocket Control"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwWs"
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""OmniBud UDP Audio Out"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFwAudio"
