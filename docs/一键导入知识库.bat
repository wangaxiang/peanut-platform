@echo off
chcp 65001 >nul
cd /d "%~dp0"
python -X utf8 "%~dp0one_click_import_knowledge.py" --menu
echo.
pause
