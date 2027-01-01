; Windows Firewall rule for Nav Cast, added by the installer (it runs as administrator: perMachine).
; Phones, TVs and other computers connect to this PC's Nav Cast; without a rule, Windows asks on the first start, and if
; that prompt is missed or cancelled, nothing can reach this PC. Private (home) networks only: public Wi-Fi stays closed.
!macro customInstall
  nsExec::Exec 'netsh advfirewall firewall delete rule name="Nav Cast" program="$INSTDIR\${APP_EXECUTABLE_FILENAME}"'
  nsExec::Exec 'netsh advfirewall firewall add rule name="Nav Cast" dir=in action=allow program="$INSTDIR\${APP_EXECUTABLE_FILENAME}" enable=yes profile=private'
!macroend

!macro customUnInstall
  nsExec::Exec 'netsh advfirewall firewall delete rule name="Nav Cast" program="$INSTDIR\${APP_EXECUTABLE_FILENAME}"'
!macroend
