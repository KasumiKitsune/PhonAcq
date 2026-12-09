@echo off
setlocal EnableDelayedExpansion
chcp 65001 >nul
title PhonAcq Windows 桌面版启动与打包工具
echo ============================================================================
echo   PhonAcq - 实验语音学与方言调查采录系统 (Windows 桌面端构建工具)
echo   支持原生 Excel (.xlsx) 汇总、Praat (.TextGrid / .Collection) 与 PhonTracer (.teproj)
echo ============================================================================
echo   [工具链说明] 桌面端锁定 Gradle 8.7-8.10.2 + Kotlin 2.1.10 + Compose 1.7.3 (JDK 17+)
echo                根目录 gradlew.bat 为 Android 专用 (Gradle 9.3.1 + Kotlin 2.2.10)，请勿混用。
echo ============================================================================
echo.
echo   [1] 直接运行 Windows 桌面版 (run)
echo   [2] 生成精简免安装便携版 .exe 文件夹 (createReleaseDistributable)
echo   [3] 生成 Windows 图形化 .exe 安装程序 (packageWindowsSetup，支持覆盖升级)
echo   [4] 生成 Microsoft Store MSIX 安装包 (packageMsix)
echo.
set /p choice="请输入选项序号 (默认 1): "
if "%choice%"=="" set choice=1

where gradle >nul 2>nul
if %errorlevel% neq 0 (
    echo [错误] 未检测到全局 gradle 命令，请安装 Gradle 8.10.2 (8.7-8.10.x) 及 JDK 17+，
    echo        或者直接将本项目推送到 GitHub，通过 GitHub Actions 云端自动生成 .exe 安装包！
    pause
    exit /b 1
)

for /f "tokens=2" %%v in ('gradle --version 2^>nul ^| findstr /R "^Gradle "') do set "GRADLE_VER=%%v"
if defined GRADLE_VER (
    echo [环境] 检测到 Gradle !GRADLE_VER!
    echo !GRADLE_VER! | findstr /R "^8\." >nul
    if errorlevel 1 (
        echo [警告] 当前 Gradle 版本为 !GRADLE_VER!，Compose Multiplatform 1.7.3 需要 Gradle 8.7 - 8.10.2。
        echo        若后续构建报插件不兼容错误，请切换至 Gradle 8.10.2 后重试。
        echo.
    )
)

set "TG_JNI_FOUND=0"
if exist "desktop-windows\src\main\resources\native\win-x64\tg_jni.dll" set "TG_JNI_FOUND=1"
if exist "desktop-windows\src\main\resources\native\windows-x64\tg_jni.dll" set "TG_JNI_FOUND=1"
if exist "native\tg_jni\target\release\tg_jni.dll" set "TG_JNI_FOUND=1"
if "!TG_JNI_FOUND!"=="0" (
    echo [提示] 未检测到原生强制对齐库 tg_jni.dll（desktop-windows\src\main\resources\native\win-x64\tg_jni.dll）。
    echo        程序仍可正常运行与打包，但原生 Rust 声学对齐功能将不可用；如需包含请先在 native\tg_jni 执行 cargo build --release。
    echo.
)

if "%choice%"=="1" (
    echo 正在启动 PhonAcq Windows 桌面版...
    gradle -p desktop-windows run
) else if "%choice%"=="2" (
    echo 正在打包精简免安装便携版 PhonAcq.exe ...
    gradle -p desktop-windows createReleaseDistributable
    if !errorlevel! equ 0 (
        echo.
        echo [完成] 精简免安装版已输出至: desktop-windows\build\compose\binaries\main-release\app\PhonAcq\PhonAcq.exe
        explorer.exe "desktop-windows\build\compose\binaries\main-release\app"
    )
) else if "%choice%"=="3" (
    echo 正在生成 PhonAcq Windows 简体中文图形化 .exe 安装程序...
    gradle -p desktop-windows packageWindowsSetup
    if !errorlevel! equ 0 (
        echo.
        echo [完成] 安装包已输出至: desktop-windows\build\installer\
        explorer.exe "desktop-windows\build\installer"
    )
) else if "%choice%"=="4" (
    echo 正在生成 Microsoft Store MSIX 安装包...
    gradle -p desktop-windows packageMsix
    if !errorlevel! equ 0 (
        echo.
        echo [完成] MSIX 安装包已输出至: desktop-windows\build\msix\
        explorer.exe "desktop-windows\build\msix"
    )
) else (
    echo [错误] 无效选项: %choice%
)
pause
