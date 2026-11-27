@echo off
chcp 65001 >nul
cd /d "%~dp0"
rem 测试专用实例：数据落在 data\test\vault.db，与真实的 data\vault.db 完全隔离
set PWGRAPH_DB_PATH=%~dp0data\test\vault.db
set PWGRAPH_PORT=8999
set PWGRAPH_NO_OPEN=1
if not exist "%~dp0data\test" mkdir "%~dp0data\test"

echo ================================================
echo   密码本 · 测试实例（不碰真实密码库）
echo   数据库：%PWGRAPH_DB_PATH%
echo   地址：  http://127.0.0.1:8999/
echo   关掉这个窗口即停止
echo ================================================
echo.
python app.py
pause
