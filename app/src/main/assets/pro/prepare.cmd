@echo off
setlocal EnableExtensions
title Windows 11 Pro
echo Preparing Windows 11 Pro...
wpeinit
set tries=0
:probe
set /a tries+=1
echo Checking NVMe volumes, attempt %tries% of 20...
set "OSVOL="
for %%d in (C D E F G H I J K L M N O P Q R S T U V W Y Z) do if exist %%d:\Windows\System32\winload.efi set "OSVOL=%%d:"
if not defined OSVOL (
    > X:\volumes.txt echo rescan
    diskpart /s X:\volumes.txt
    goto retry
)
echo Windows found on %OSVOL%
if not exist S:\pane.tag mountvol S: /S
if not exist S:\pane.tag (
    > X:\efi.txt echo select volume %OSVOL:~0,1%
    >>X:\efi.txt echo select partition 1
    >>X:\efi.txt echo assign letter=S
    diskpart /s X:\efi.txt
)
if not exist S:\pane.tag goto retry
echo Configuring Windows on %OSVOL%...
if not exist "%OSVOL%\Windows\Panther" md "%OSVOL%\Windows\Panther"
copy /y X:\Pane\account.xml "%OSVOL%\Windows\Panther\unattend.xml" || goto failed
if exist X:\Pane\NetKVM\netkvm.inf dism /Image:%OSVOL%\ /Add-Driver /Driver:X:\Pane\NetKVM\netkvm.inf
bcdboot "%OSVOL%\Windows" /s S: /f UEFI || goto failed
if not exist S:\EFI\Microsoft\Boot\BCD goto failed
if not exist S:\EFI\Boot md S:\EFI\Boot
copy /y S:\EFI\Microsoft\Boot\bootmgfw.efi S:\EFI\Boot\bootaa64.efi || goto failed
echo READY>S:\pane.ok
echo Windows boot files are ready.
wpeutil shutdown
exit /b
:retry
if %tries% GEQ 20 goto failed
ping -n 4 127.0.0.1 >nul
goto probe
:failed
echo Windows preparation did not finish. Close the VM and retry.
ping -n 10 127.0.0.1 >nul
wpeutil shutdown
