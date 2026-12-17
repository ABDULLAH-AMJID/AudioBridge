; ============================================================
;  AudioBridge — Windows installer (NSIS, admin for firewall rule)
; ============================================================
!include "MUI2.nsh"

!define PRODUCT_NAME    "AudioBridge"
!define PRODUCT_VERSION     "1.0.2"
!define PRODUCT_PUBLISHER "AudioBridge"
!define PRODUCT_WEB     "https://github.com/ABDULLAH-AMJID/AudioBridge"
!define UNINST_KEY      "Software\Microsoft\Windows\CurrentVersion\Uninstall\AudioBridge"
!define APPREG_KEY      "Software\AudioBridge"

Name "${PRODUCT_NAME} ${PRODUCT_VERSION}"
OutFile "AudioBridge-Setup-${PRODUCT_VERSION}.exe"
InstallDir "$LOCALAPPDATA\${PRODUCT_NAME}"
InstallDirRegKey HKCU "${APPREG_KEY}" "InstallDir"
RequestExecutionLevel admin
Unicode true
SetCompressor /SOLID lzma

; --- Version info for the installer EXE ---
VIProductVersion "${PRODUCT_VERSION}.0"
VIAddVersionKey /LANG=0 "ProductName"      "${PRODUCT_NAME}"
VIAddVersionKey /LANG=0 "FileDescription"  "${PRODUCT_NAME} Installer"
VIAddVersionKey /LANG=0 "FileVersion"      "${PRODUCT_VERSION}.0"
VIAddVersionKey /LANG=0 "ProductVersion"   "${PRODUCT_VERSION}"
VIAddVersionKey /LANG=0 "CompanyName"      "${PRODUCT_PUBLISHER}"
VIAddVersionKey /LANG=0 "LegalCopyright"   "(c) 2026 ${PRODUCT_PUBLISHER}"

; --- Modern UI ---
!define MUI_ICON   "audiobridge.ico"
!define MUI_UNICON "audiobridge.ico"
!define MUI_ABORTWARNING
!define MUI_FINISHPAGE_RUN "$INSTDIR\AudioBridge.exe"
!define MUI_FINISHPAGE_RUN_TEXT "Launch ${PRODUCT_NAME} now"

!insertmacro MUI_PAGE_WELCOME
; No directory page: the app always installs to $LOCALAPPDATA\AudioBridge so
; the uninstaller's RMDir /r can never delete a user-chosen shared folder.
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH

!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES

!insertmacro MUI_LANGUAGE "English"

; ============================================================
Section "AudioBridge program" SecMain
    SectionIn RO

    SetOutPath "$INSTDIR"
    File /r "..\dist\win\*.*"

    ; Uninstaller
    WriteUninstaller "$INSTDIR\Uninstall.exe"

    ; Firewall: allow inbound UDP audio stream (port 47821).
    ; Without this rule Windows silently drops the phone's audio packets.
    ExecWait '"$WINDIR\System32\netsh.exe" advfirewall firewall delete rule name=AudioBridge-UDP47821'
    ; Least privilege: the hole is limited to THIS app's exe (audio arrives at
    ; AudioBridge.exe's socket on UDP 47821, nothing else needs inbound).
    ExecWait '"$WINDIR\System32\netsh.exe" advfirewall firewall add rule name=AudioBridge-UDP47821 dir=in action=allow protocol=UDP localport=47821 program=$\"$INSTDIR\AudioBridge.exe$\"'

    ; App paths / registration
    WriteRegStr HKCU "${APPREG_KEY}" "InstallDir" "$INSTDIR"
    WriteRegStr HKCU "${APPREG_KEY}" "Version" "${PRODUCT_VERSION}"

    ; Add/Remove Programs entry
    WriteRegStr HKCU "${UNINST_KEY}" "DisplayName"     "${PRODUCT_NAME}"
    WriteRegStr HKCU "${UNINST_KEY}" "DisplayVersion"  "${PRODUCT_VERSION}"
    WriteRegStr HKCU "${UNINST_KEY}" "Publisher"       "${PRODUCT_PUBLISHER}"
    WriteRegStr HKCU "${UNINST_KEY}" "DisplayIcon"     "$INSTDIR\AudioBridge.exe"
    WriteRegStr HKCU "${UNINST_KEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
    WriteRegStr HKCU "${UNINST_KEY}" "InstallLocation" "$INSTDIR"
    WriteRegDWORD HKCU "${UNINST_KEY}" "NoModify" 1
    WriteRegDWORD HKCU "${UNINST_KEY}" "NoRepair" 1
    ; Estimated size in KB
    WriteRegDWORD HKCU "${UNINST_KEY}" "EstimatedSize" 214000
SectionEnd

Section "Start menu shortcut" SecStartMenu
    CreateDirectory "$SMPROGRAMS\${PRODUCT_NAME}"
    CreateShortcut "$SMPROGRAMS\${PRODUCT_NAME}\${PRODUCT_NAME}.lnk" "$INSTDIR\AudioBridge.exe"
    CreateShortcut "$SMPROGRAMS\${PRODUCT_NAME}\Uninstall.lnk" "$INSTDIR\Uninstall.exe"
SectionEnd

Section "Desktop shortcut" SecDesktop
    CreateShortcut "$DESKTOP\${PRODUCT_NAME}.lnk" "$INSTDIR\AudioBridge.exe"
SectionEnd

; ============================================================
Section "Uninstall"
    ; Firewall rule
    ExecWait '"$WINDIR\System32\netsh.exe" advfirewall firewall delete rule name=AudioBridge-UDP47821'

    ; Program files
    Delete "$INSTDIR\Uninstall.exe"
    RMDir /r "$INSTDIR"

    ; Shortcuts
    Delete "$DESKTOP\${PRODUCT_NAME}.lnk"
    Delete "$SMPROGRAMS\${PRODUCT_NAME}\${PRODUCT_NAME}.lnk"
    Delete "$SMPROGRAMS\${PRODUCT_NAME}\Uninstall.lnk"
    RMDir  "$SMPROGRAMS\${PRODUCT_NAME}"

    ; Registry
    DeleteRegKey HKCU "${UNINST_KEY}"
    DeleteRegKey HKCU "${APPREG_KEY}"
SectionEnd
