@echo off
setlocal EnableExtensions DisableDelayedExpansion
chcp 65001 >nul
cd /d "%~dp0"
set "APP=io.github.jherobred.pane.preview"
set "APK=PanePreview-0.5.0-RU.apk"
set "IMG=Win11-Pro-RU.qcow2"
set "DST=files/vms/win11-ru.qcow2"
set "ADB=adb.exe"
if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" set "ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"
if exist "%ANDROID_HOME%\platform-tools\adb.exe" set "ADB=%ANDROID_HOME%\platform-tools\adb.exe"
if exist "%~dp0..\work\toolchain\android-sdk\platform-tools\adb.exe" set "ADB=%~dp0..\work\toolchain\android-sdk\platform-tools\adb.exe"
if exist "%~dp0platform-tools\adb.exe" set "ADB=%~dp0platform-tools\adb.exe"
"%ADB%" version >nul 2>nul || goto :tools
if not exist "%IMG%" goto :files
if not exist "%APK%" goto :files
if not exist "%IMG%.sha256" goto :files
set "SHA="
for /f "usebackq tokens=1" %%s in ("%IMG%.sha256") do set "SHA=%%s"
if not defined SHA goto :files
echo Подключите один телефон по USB. Включите отладку по USB и подтвердите доступ на телефоне.
"%ADB%" devices
"%ADB%" get-state 2>nul | findstr /x "device" >nul || goto :phone
"%ADB%" shell getprop ro.product.cpu.abilist | findstr /i "arm64-v8a" >nul || goto :phone
"%ADB%" shell pidof %APP% >nul 2>nul && goto :running
echo Устанавливаю приложение без удаления прежних машин...
"%ADB%" install -r -t "%APK%" || goto :failed
"%ADB%" shell run-as %APP% mkdir -p files/vms || goto :failed
"%ADB%" shell run-as %APP% test -e %DST% && goto :pending
echo Переношу диск Windows 11 Pro. Не отключайте кабель и не открывайте приложение.
"%ADB%" shell -T "run-as %APP% sh -c 'cat > %DST%.part'" < "%IMG%" || goto :failed
echo Проверяю контрольную сумму на телефоне...
"%ADB%" shell run-as %APP% sha256sum %DST%.part | findstr /b /i /l "%SHA% " >nul || goto :failed
"%ADB%" shell run-as %APP% mv -n %DST%.part %DST% || goto :failed
:pending
echo Диск уже на телефоне. Нажмите «Запустить Windows 11 Pro RU».
"%ADB%" shell am start -n %APP%/io.github.jherobred.pane.MainActivity || goto :failed
echo Можно отключить отладку по USB.
pause
exit /b 0
:tools
echo Не найден adb.exe. Нужен Android SDK Platform-Tools. Также можно выбрать диск в приложении вручную.
goto :end
:files
echo Поместите APK, диск QCOW2 и файл SHA256 в папку с установщиком.
goto :end
:phone
echo Нужен один телефон ARM64 с разрешённой отладкой по USB.
goto :end
:running
echo Сначала завершите работу виртуальной машины и закройте приложение. Затем повторите запуск.
goto :end
:failed
echo Установка прервана. Проверьте подключение, разрешения и свободное место.
:end
pause
exit /b 1