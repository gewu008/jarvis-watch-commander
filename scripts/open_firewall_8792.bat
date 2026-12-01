@echo off
echo Adding Windows Firewall inbound rule for TCP 8792 (J.A.R.V.I.S. Watch Commander)...
powershell -NoProfile -Command "Start-Process netsh -ArgumentList 'advfirewall firewall add rule name=\"JarvisWatchCommander-8792\" dir=in action=allow protocol=TCP localport=8792' -Verb RunAs -Wait"
echo Done. Verifying rule:
netsh advfirewall firewall show rule name="JarvisWatchCommander-8792"
pause
