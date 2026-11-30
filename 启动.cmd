@echo off
rem Thin wrapper: the real script lives in meter-monitor\start.cmd.
rem This file stays ASCII-only so it parses under any codepage.
call "%~dp0meter-monitor\start.cmd"