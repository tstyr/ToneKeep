#ifndef AppVersion
  #define AppVersion "0.1.0"
#endif
; Unsigned, per-user installation. User music and library are never removed by the uninstaller.
#ifndef StageDir
  #define StageDir "..\out\package"
#endif
#ifndef OutputDir
  #define OutputDir "..\out\distribution"
#endif
[Setup]
AppId={{6F0B56D2-3E96-48D9-A1A1-1A3491E69D67}
AppName=ToneKeep
AppVersion={#AppVersion}
AppPublisher=ToneKeep contributors
AppPublisherURL=https://github.com/tstyr/ToneKeep
DefaultDirName={localappdata}\Programs\ToneKeep
DefaultGroupName=ToneKeep
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
OutputDir={#OutputDir}
OutputBaseFilename=ToneKeep-{#AppVersion}-windows-x64-setup
SetupIconFile=..\resources\ToneKeep.ico
UninstallDisplayIcon={app}\ToneKeep.exe
LicenseFile=..\..\LICENSE
Compression=lzma2/fast
SolidCompression=yes
WizardStyle=modern
DisableProgramGroupPage=yes
[Languages]
Name: "japanese"; MessagesFile: "compiler:Languages\Japanese.isl"
Name: "english"; MessagesFile: "compiler:Default.isl"
[Files]
Source: "{#StageDir}\*"; DestDir: "{app}"; Excludes: "portable.mode"; Flags: ignoreversion recursesubdirs createallsubdirs
[Icons]
Name: "{autoprograms}\ToneKeep"; Filename: "{app}\ToneKeep.exe"; AppUserModelID: "ToneKeep.Windows"
[Run]
Filename: "{app}\ToneKeep.exe"; Description: "ToneKeep"; Flags: nowait postinstall skipifsilent unchecked
