# -*- coding: utf-8 -*-
"""Windows 防火牆：檢查／修復／移除「手機同步」用的兩個連接埠（只開放同一個網路）"""
import os
import subprocess
import tempfile

TCP_PORT = 45455
UDP_PORT = 45454
NO_WINDOW = 0x08000000

CHECK = r"""
$ErrorActionPreference = 'SilentlyContinue'
$b = Get-NetFirewallApplicationFilter | Where-Object { $_.Program -like '*PhoneSync*' } | Get-NetFirewallRule | Where-Object { $_.Action -eq 'Block' -and $_.Enabled -eq 'True' -and $_.Direction -eq 'Inbound' }
$a = @(Get-NetFirewallRule -DisplayName 'PhoneSync TCP','PhoneSync UDP' | Where-Object { $_.Enabled -eq 'True' })
if ($b) { 'BLOCK' } elseif ($a.Count -lt 2) { 'MISSING' } else { 'OK' }
"""

REMOVE_OLD = r"""
$ErrorActionPreference = 'SilentlyContinue'
Get-NetFirewallApplicationFilter | Where-Object { $_.Program -like '*PhoneSync*' } | Get-NetFirewallRule | Remove-NetFirewallRule
Remove-NetFirewallRule -DisplayName 'PhoneSync TCP','PhoneSync UDP'
"""

FIX = REMOVE_OLD + r"""
New-NetFirewallRule -DisplayName 'PhoneSync TCP' -Direction Inbound -Protocol TCP -LocalPort %d -RemoteAddress LocalSubnet -Action Allow -Profile Any
New-NetFirewallRule -DisplayName 'PhoneSync UDP' -Direction Inbound -Protocol UDP -LocalPort %d -RemoteAddress LocalSubnet -Action Allow -Profile Any
""" % (TCP_PORT, UDP_PORT)


def status():
    """回傳 'ok'、'block'（被封鎖）、'missing'（還沒設定）或 'na'（不是 Windows／查不到）"""
    if os.name != "nt":
        return "na"
    try:
        r = subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", CHECK],
                           capture_output=True, text=True, timeout=60, creationflags=NO_WINDOW)
        out = (r.stdout or "").strip().upper()
        if "BLOCK" in out:
            return "block"
        if "MISSING" in out:
            return "missing"
        if "OK" in out:
            return "ok"
    except Exception as e:
        print("fw status:", e)
    return "na"


def _run_admin(script):
    """用系統管理員身分執行（Windows 會問「是否允許變更」）。回傳是否成功送出"""
    if os.name != "nt":
        return False
    import ctypes
    fd, path = tempfile.mkstemp(suffix=".ps1", prefix="phonesync_")
    with os.fdopen(fd, "w", encoding="utf-8-sig") as f:
        f.write(script)
    args = '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "%s"' % path
    r = ctypes.windll.shell32.ShellExecuteW(None, "runas", "powershell.exe", args, None, 0)
    return r > 32


def fix():
    return _run_admin(FIX)


def remove():
    return _run_admin(REMOVE_OLD)
