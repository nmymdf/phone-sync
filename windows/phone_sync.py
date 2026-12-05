# -*- coding: utf-8 -*-
"""
飛鴿傳書 電腦版（Windows）
作者：ArchieKUO

打開視窗才同步，按 X 就完全關閉。同步區預設在 D:\\同步區（沒有 D 槽就放 C:\\同步區），桌面放一個捷徑。
"""
import os
import socket
import subprocess
import sys
import time
from datetime import datetime

import customtkinter as ctk
import qrcode
from PIL import Image
from tkinter import filedialog

import sync_core as core
import firewall
import threading

VERSION = "0.8"
APP_NAME = "飛鴿傳書"
LINE = "#2F4170"
RING = "#1A2848"
ZOOM_MIN, ZOOM_MAX = 0.7, 1.6
NAVY = "#14213D"
CARD = "#1F2E52"
DEEP = "#0E1730"
GOLD = "#D4AF37"
GOLD_HOVER = "#E2C25A"
CREAM = "#F4F1E8"
SUB = "#B9C0D0"
DIM = "#9AA3B5"
GREEN = "#7ED6A5"
AMBER = "#F2C46B"
RED = "#FF8A80"
FONT = "Microsoft JhengHei UI"
SMOKE = os.environ.get("PHONESYNC_SMOKE") == "1"


def F(size, weight="normal", slant="roman"):
    return ctk.CTkFont(family=FONT, size=size, weight=weight, slant=slant)


def app_data_dir():
    base = os.environ.get("APPDATA") or os.path.expanduser("~")
    return os.path.join(base, "PhoneSync")


def default_sync_dir():
    if os.name == "nt":
        return "D:\\同步區" if os.path.exists("D:\\") else "C:\\同步區"
    return os.path.join(os.path.expanduser("~"), "同步區")


def make_desktop_shortcut(target):
    """在桌面放一個「同步區」捷徑（桌面被 OneDrive 接管也找得到正確位置）"""
    if os.name != "nt":
        return
    ps = (
        "$d=[Environment]::GetFolderPath('Desktop');"
        "$s=(New-Object -ComObject WScript.Shell).CreateShortcut((Join-Path $d '同步區.lnk'));"
        "$s.TargetPath='%s';$s.Save()" % target.replace("'", "''")
    )
    try:
        subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", ps],
                       creationflags=0x08000000, timeout=20)
    except Exception as e:
        print("shortcut:", e)


def open_in_explorer(path):
    try:
        os.makedirs(path, exist_ok=True)
        if os.name == "nt":
            os.startfile(path)
    except Exception as e:
        print("open:", e)


def time_text(t):
    if t <= 0:
        return "還沒同步過"
    d = datetime.fromtimestamp(t / 1000)
    return d.strftime("%H:%M") if d.date() == datetime.now().date() else d.strftime("%m/%d %H:%M").lstrip("0")


try:   # 讓檔案可以從檔案總管拖進視窗
    from tkinterdnd2 import TkinterDnD, DND_FILES
    _DnD = TkinterDnD.DnDWrapper
except Exception:
    TkinterDnD = None
    _DnD = object


class App(ctk.CTk, _DnD):
    W = 600

    def __init__(self, engine):
        super().__init__()
        self.e = engine
        ctk.set_appearance_mode("dark")
        # 整體縮放（字、按鈕、QR Code 一起）：Ctrl＋滾輪、Ctrl＋加號／減號、設定頁的按鈕
        self.zoom = float(self.e.settings.get("zoom", 1.0))
        ctk.set_widget_scaling(self.zoom)
        self.title(APP_NAME)
        self.configure(fg_color=NAVY)
        self.geometry(self.e.settings.get("geom") or "%dx%d" % (self.W, 740))
        self.minsize(320, 380)
        try:
            self.iconbitmap(resource("icon.ico"))
        except Exception:
            pass
        self.protocol("WM_DELETE_WINDOW", self.on_close)
        self.page = None
        self.body = None
        self.sig = None
        self.fw = "checking"
        self.drop_card = None
        self.setup_dnd()
        self.show_main()
        self.after(500, self.tick)
        if not SMOKE:
            self.check_firewall()
        for k in ("<Control-plus>", "<Control-equal>", "<Control-KP_Add>"):
            self.bind_all(k, lambda ev: self.set_zoom(self.zoom + 0.1))
        for k in ("<Control-minus>", "<Control-KP_Subtract>"):
            self.bind_all(k, lambda ev: self.set_zoom(self.zoom - 0.1))
        self.bind_all("<Control-0>", lambda ev: self.set_zoom(1.0))
        self.bind_all("<Control-MouseWheel>", lambda ev: self.set_zoom(self.zoom + (0.1 if ev.delta > 0 else -0.1)) or "break")
        self.last_w = 0
        self.bind("<Configure>", self.on_resize)

    # ---------------- 拖曳加入 ----------------
    def setup_dnd(self):
        self.dnd_ok = False
        if TkinterDnD is None:
            return
        try:
            self.TkdndVersion = TkinterDnD._require(self)
            self.drop_target_register(DND_FILES)
            self.dnd_bind("<<DropEnter>>", self.on_drag_enter)
            self.dnd_bind("<<DropPosition>>", lambda ev: ev.action)
            self.dnd_bind("<<DropLeave>>", self.on_drag_leave)
            self.dnd_bind("<<Drop>>", self.on_drop)
            self.dnd_ok = True
        except Exception as ex:
            print("dnd:", ex)

    def highlight(self, on):
        try:
            if self.drop_card is not None and self.drop_card[0].winfo_exists():
                card, hint = self.drop_card
                card.configure(fg_color="#26365F" if on else CARD, border_color=GOLD_HOVER if on else GOLD, border_width=3 if on else 2)
                hint.configure(text="放開就加入同步區" if on else self.drop_hint_text(), text_color=GOLD if on else SUB)
        except Exception:
            pass

    def drop_hint_text(self):
        return "把檔案或資料夾拖到這裡" if self.dnd_ok else "按「選擇檔案」加入"

    def on_drag_enter(self, ev):
        self.highlight(True)
        return ev.action if ev is not None else None

    def on_drag_leave(self, ev):
        self.highlight(False)
        return ev.action if ev is not None else None

    def on_drop(self, ev):
        self.highlight(False)
        paths = list(self.tk.splitlist(ev.data))
        if self.page != "main":
            self.show_main()
        self.e.import_paths(paths)
        return ev.action

    def pick_files(self):
        fs = filedialog.askopenfilenames(title="選擇要加入同步區的檔案")
        if fs:
            self.e.import_paths(list(fs))

    # ---------------- 防火牆 ----------------
    def check_firewall(self, then=None):
        def go():
            st = firewall.status()
            self.after(0, lambda: self._fw_result(st, then))
        threading.Thread(target=go, daemon=True).start()

    def _fw_result(self, st, then):
        self.fw = st
        if then:
            then(st)
        if self.page == "settings":
            self.show_settings()

    def fw_fix(self):
        if not firewall.fix():
            self.e.show("沒有完成修復：要在 Windows 詢問時按「是」")
            return
        self.e.show("正在修復連線…")
        self.poll_fw(want="ok", left=15)

    def fw_remove(self):
        if firewall.remove():
            self.e.show("正在移除防火牆設定…")
            self.poll_fw(want="missing", left=15)

    def poll_fw(self, want, left):
        def done(st):
            if st == want:
                self.e.show("連線已修復，請在手機上再試一次" if want == "ok" else "已移除防火牆設定")
            elif left > 0:
                self.after(2000, lambda: self.poll_fw(want, left - 1))
        self.check_firewall(then=done)

    def wrap(self):
        """依目前視窗寬度與縮放算出文字換行寬度"""
        try:
            px = self.winfo_width()
            if not self.winfo_ismapped() or px < 300:   # 視窗還沒顯示出來：用設定的寬度
                g = self.e.settings.get("geom") or ""
                px = int(g.split("x")[0]) * self._get_window_scaling() if "x" in g else self.W * self._get_window_scaling()
            w = px / self._get_widget_scaling()
        except Exception:
            w = self.W
        self._wrap_used = max(220, int(w) - 110)
        return self._wrap_used

    def set_zoom(self, z):
        z = round(max(ZOOM_MIN, min(ZOOM_MAX, z)), 1)
        if z == self.zoom:
            return
        old = self.zoom
        self.zoom = z
        self.e.settings["zoom"] = z
        self.e._save_settings()
        ctk.set_widget_scaling(z)
        # 視窗大小跟著一起縮放（不只字變小，整個視窗也變窄變矮）
        try:
            if self.state() == "normal":
                w = self._reverse_window_scaling(self.winfo_width())
                h = self._reverse_window_scaling(self.winfo_height())
                self.geometry("%dx%d" % (max(320, round(w * z / old)), max(380, round(h * z / old))))
        except Exception as ex:
            print("resize:", ex)
        self.after(50, self.rerender)

    def rerender(self):
        {"main": self.show_main, "pair": self.show_pair, "settings": self.show_settings,
         "trash": self.show_trash}.get(self.page, self.show_main)()

    def on_resize(self, ev):
        if ev.widget is not self:
            return
        if abs(ev.width - self.last_w) > 20:
            self.last_w = ev.width
            if getattr(self, "_rz", None):
                self.after_cancel(self._rz)
            self._rz = self.after(250, self.rerender_if_wrap_changed)

    def rerender_if_wrap_changed(self):
        old = getattr(self, "_wrap_used", 0)
        if abs(self.wrap() - old) > 20:
            self.rerender()

    # ---------------- 共用元件 ----------------
    def new_page(self, title):
        if self.body is not None:
            self.body.destroy()
        self.body = ctk.CTkScrollableFrame(self, fg_color=NAVY, corner_radius=0)
        self.body.pack(fill="both", expand=True)
        inner = ctk.CTkFrame(self.body, fg_color=NAVY)
        inner.pack(fill="x", padx=22, pady=(18, 18))
        head = ctk.CTkFrame(inner, fg_color=NAVY)
        head.pack()
        ctk.CTkLabel(head, text="", image=self.dove_img(34)).pack(side="left", padx=(0, 8))
        ctk.CTkLabel(head, text=title, text_color=GOLD, font=F(30, "bold")).pack(side="left")
        ctk.CTkLabel(inner, text="作者：ArchieKUO　v" + VERSION, text_color=GOLD, font=F(15, slant="italic")).pack(fill="x", pady=(0, 14))
        return inner

    def dove_img(self, size):
        if not hasattr(self, "_dove"):
            self._dove = Image.open(resource("dove.png"))
        return ctk.CTkImage(self._dove, size=(size, size))

    def card(self, parent, border=None):
        c = ctk.CTkFrame(parent, fg_color=CARD, corner_radius=16, border_width=2 if border else 1, border_color=border or LINE)
        c.pack(fill="x", pady=(0, 12))
        inner = ctk.CTkFrame(c, fg_color=CARD)
        inner.pack(fill="x", padx=18, pady=14)
        return inner

    def label(self, parent, text, color=CREAM, size=22, anchor="w", wrap=True, **pack):
        l = ctk.CTkLabel(parent, text=text, text_color=color, font=F(size), anchor=anchor,
                         justify="center" if anchor == "center" else "left",
                         wraplength=self.wrap() if wrap else 0)
        l.pack(fill="x", **pack)
        return l

    def button(self, parent, text, cmd, filled=True, color=GOLD, size=23, **pack):
        b = ctk.CTkButton(
            parent, text=text, command=cmd, height=62, corner_radius=16, font=F(size, "bold" if filled else "normal"),
            fg_color=color if filled else "transparent", hover_color=GOLD_HOVER if filled else DEEP,
            text_color=NAVY if filled else color, border_width=0 if filled else 2, border_color=color,
        )
        pack.setdefault("fill", "x")
        b.pack(**pack)
        return b

    def confirm(self, title, text, ok, on_ok, ok_color=RED):
        d = ctk.CTkToplevel(self)
        d.title(title)
        d.configure(fg_color=CARD)
        d.transient(self)
        d.resizable(False, False)
        ctk.CTkLabel(d, text=title, text_color=GOLD, font=F(24, "bold")).pack(padx=24, pady=(20, 8))
        ctk.CTkLabel(d, text=text, text_color=CREAM, font=F(20), wraplength=380, justify="center").pack(padx=24, pady=(0, 18))
        row = ctk.CTkFrame(d, fg_color=CARD)
        row.pack(fill="x", padx=24, pady=(0, 20))
        row.columnconfigure((0, 1), weight=1, uniform="b")

        def yes():
            d.destroy(); on_ok()
        ctk.CTkButton(row, text="取消", command=d.destroy, height=54, font=F(21), fg_color="transparent",
                      border_width=2, border_color=CREAM, text_color=CREAM, hover_color=DEEP).grid(row=0, column=0, sticky="ew", padx=(0, 6))
        ctk.CTkButton(row, text=ok, command=yes, height=54, font=F(21, "bold"), fg_color=ok_color, text_color=NAVY,
                      hover_color=ok_color).grid(row=0, column=1, sticky="ew", padx=(6, 0))
        d.update_idletasks()
        x = self.winfo_rootx() + (self.winfo_width() - d.winfo_width()) // 2
        y = self.winfo_rooty() + (self.winfo_height() - d.winfo_height()) // 3
        d.geometry("+%d+%d" % (x, y))
        d.grab_set()

    def message_box(self, parent, st):
        if st["message"]:
            c = self.card(parent, border=GOLD)
            self.label(c, st["message"], size=20, anchor="center")

    # ---------------- 主畫面 ----------------
    def show_main(self):
        self.page = "main"
        self.sig = None
        self.render_main()

    def main_sig(self, st):
        tr = st["transfer"]
        return (st["phase"], st["message"], tuple((p["name"], p["online"]) for p in st["peers"]),
                st["lastSync"], st["fileCount"], len(st["trash"]), st["on"], self.fw, tuple(sorted(st.get("excluded", ()))), st.get("picking"),
                (tr.dir, tr.file, tr.peer_name, tr.index, tr.count) if tr else None)

    def render_main(self):
        st = self.e.state()
        self.sig = self.main_sig(st)
        p = self.new_page(APP_NAME)
        if self.fw in ("block", "missing"):
            c = self.card(p, border=RED)
            self.label(c, "⚠ 手機連不進這台電腦", RED, 21, anchor="center")
            self.label(c, "Windows 防火牆擋住了。按下面按鈕，Windows 詢問時按「是」", SUB, 16, anchor="center", pady=(6, 10))
            self.button(c, "修復連線", self.fw_fix, size=21)
        self.message_box(p, st)

        self.ring(p, st)

        # 同步區卡片：拖曳加入、選擇檔案、打開同步區
        card = ctk.CTkFrame(p, fg_color=CARD, corner_radius=16, border_width=2, border_color=GOLD)
        card.pack(fill="x", pady=(0, 12))
        inner = ctk.CTkFrame(card, fg_color="transparent")
        inner.pack(fill="x", padx=16, pady=12)
        row = ctk.CTkFrame(inner, fg_color="transparent")
        row.pack(fill="x")
        ctk.CTkLabel(row, text="同步區　", font=F(18), text_color=CREAM).pack(side="left")
        ctk.CTkLabel(row, text=self.e.sync_dir, font=F(16), text_color=SUB, anchor="w").pack(side="left", fill="x", expand=True)
        ctk.CTkLabel(row, text="%s 個檔案" % format(st["fileCount"], ","), font=F(14), text_color=SUB).pack(side="right")
        hint = ctk.CTkLabel(inner, text=self.drop_hint_text(), font=F(16), text_color=SUB)
        hint.pack(fill="x", pady=(10, 10))
        btns = ctk.CTkFrame(inner, fg_color="transparent")
        btns.pack(fill="x")
        btns.columnconfigure((0, 1), weight=1, uniform="d")
        for k, (t, cmd) in enumerate([("＋ 選擇檔案", self.pick_files), ("打開同步區", lambda: open_in_explorer(self.e.sync_dir))]):
            ctk.CTkButton(btns, text=t, command=cmd, height=44, corner_radius=10, font=F(17), fg_color="transparent",
                          border_width=2, border_color=GOLD, text_color=GOLD, hover_color=DEEP).grid(
                row=0, column=k, sticky="ew", padx=(0, 4) if k == 0 else (4, 0))
        self.drop_card = (card, hint)

        # 已配對的裝置（小卡片，兩個一排；點一下切換這次要不要同步）
        hdr = ctk.CTkFrame(p, fg_color=NAVY)
        hdr.pack(fill="x", pady=(2, 6))
        ctk.CTkLabel(hdr, text="已配對的裝置", font=F(15), text_color=SUB).pack(side="left")
        if st["peers"] and not st.get("picking"):
            ctk.CTkLabel(hdr, text="點選只跟它同步", font=F(13), text_color=SUB).pack(side="right")
        elif st["peers"]:
            ctk.CTkButton(hdr, text="改回全部", command=lambda: (self.e.select_all(), self.render_main()), width=80, height=28,
                          font=F(14), fg_color="transparent", hover_color=DEEP, text_color=GOLD).pack(side="right")
        if not st["peers"]:
            c = self.card(p)
            self.label(c, "還沒有配對的裝置，請按下方「加入裝置」", SUB, 16, anchor="center")
        excl = st.get("excluded", set())
        for i in range(0, len(st["peers"]), 2):
            row = ctk.CTkFrame(p, fg_color=NAVY)
            row.pack(fill="x", pady=(0, 8))
            row.columnconfigure((0, 1), weight=1, uniform="c")
            for j, peer in enumerate(st["peers"][i:i + 2]):
                sel = peer["id"] not in excl
                chip = ctk.CTkFrame(row, fg_color="#26365F" if sel else "#1A2443", corner_radius=12,
                                    border_width=2 if sel else 1, border_color=GOLD if sel else "#4A5A80", cursor="hand2")
                chip.grid(row=0, column=j, sticky="ew", padx=(0 if j == 0 else 4, 4 if j == 0 else 0))
                on = st["on"] and peer["online"]
                inner = ctk.CTkFrame(chip, fg_color="transparent")
                inner.pack(pady=9)
                parts = [
                    ctk.CTkLabel(inner, text="☑" if sel else "☐", font=F(19), text_color=GOLD if sel else DIM),
                    ctk.CTkLabel(inner, text="●", font=F(14), text_color=GREEN if on else DIM),
                    ctk.CTkLabel(inner, text=peer["name"], font=F(17), text_color=CREAM if sel else DIM),
                ]
                for k, w in enumerate(parts):
                    w.pack(side="left", padx=(0, 6 if k < 2 else 0))
                click = lambda ev, pid=peer["id"]: (self.e.toggle_selected(pid), self.render_main())
                for w in [chip, inner] + parts:
                    w.bind("<Button-1>", click)
        ph0 = st["phase"]
        if st["peers"] and ph0 not in ("syncing", "off"):
            selected = [pp for pp in st["peers"] if pp["id"] not in excl]
            if not selected:
                txt, col = "請至少勾選一台", RED
            elif len(selected) == len(st["peers"]):
                txt, col = "這次同步：全部（%d 台）" % len(selected), SUB
            else:
                txt, col = "這次同步：" + "、".join(pp["name"] for pp in selected), GOLD
            ctk.CTkLabel(p, text=txt, font=F(14), text_color=col).pack(fill="x", pady=(2, 0))

        # 主要按鈕
        ph = st["phase"]
        if ph == "syncing":
            self.button(p, "暫停", self.e.toggle_pause, filled=False, size=21, pady=(8, 0))
        elif ph == "paused":
            self.button(p, "繼續同步", self.e.toggle_pause, size=21, pady=(8, 0))
        elif ph == "off":
            self.button(p, "開啟同步", self.e.start, size=21, pady=(8, 0))
        else:
            self.button(p, "立即同步", self.e.sync_now, size=21, pady=(8, 0))

        # 下面一排
        nav = ctk.CTkFrame(p, fg_color=NAVY)
        nav.pack(fill="x", pady=(10, 0))
        nav.columnconfigure((0, 1, 2, 3), weight=1, uniform="n")
        items = [("加入裝置", self.show_pair, GOLD),
                 ("回收區" + ("（%d）" % len(st["trash"]) if st["trash"] else ""), self.show_trash, GOLD),
                 ("設定", self.show_settings, GOLD),
                 ("關閉同步", self.e.stop, RED) if st["on"] else ("開啟同步", self.e.start, GREEN)]
        for k, (t, cmd, col) in enumerate(items):
            ctk.CTkButton(nav, text=t, command=cmd, height=48, corner_radius=12, font=F(17), fg_color="transparent",
                          hover_color=DEEP, text_color=col).grid(row=0, column=k, sticky="ew", padx=2)

    def ring(self, p, st):
        """中間的大圓環：平常顯示狀態，傳檔時變成進度環"""
        import tkinter as tk
        sc = self._get_widget_scaling()
        size = int(184 * sc)
        ph, tr = st["phase"], st["transfer"]
        color = {"idle": GREEN, "syncing": GOLD}.get(ph, AMBER)
        cv = tk.Canvas(p, width=size, height=size, bg=NAVY, highlightthickness=0)
        cv.pack(pady=(4, 6))
        w = int(8 * sc)
        pad = w // 2 + 1
        cv.create_oval(pad, pad, size - pad, size - pad, fill=RING, outline=DEEP if ph == "syncing" else color, width=w)
        fnt = lambda px, bold=False: (FONT, -int(px * sc), "bold" if bold else "normal")
        self.prog = None
        if ph == "syncing" and tr:
            arc = cv.create_arc(pad, pad, size - pad, size - pad, start=90, extent=0, style="arc", outline=GOLD, width=w)
            pct = cv.create_text(size / 2, size / 2 - 10 * sc, text="", fill=GOLD, font=fnt(40, True))
            left = cv.create_text(size / 2, size / 2 + 26 * sc, text="", fill=SUB, font=fnt(14))
            self.prog = (cv, arc, pct, left)
            self.update_progress(tr)
            head = ("→ 正在傳給：" + tr.peer_name) if tr.dir == "send" else ("← 正在接收：來自 " + tr.peer_name)
            self.label(p, head, GOLD, 16, anchor="center")
            self.label(p, tr.file, CREAM, 19, anchor="center", pady=(2, 0))
            if tr.count > 1:
                self.label(p, "第 %d 個，共 %d 個" % (tr.index, tr.count), SUB, 14, anchor="center")
            ctk.CTkFrame(p, fg_color=NAVY, height=8).pack()
            return
        table = {
            "off": ("⏸", "同步已關閉", "不會收發檔案"),
            "paused": ("⏸", "已暫停", "按「繼續同步」"),
            "scanning": ("⟳", "整理檔案中…", "第一次比較久"),
            "no_peer": ("⇄", "等待其他裝置", "對方也要打開" + APP_NAME),
        }
        icon, title, sub = table.get(ph, ("✔", "全部同步完成", "最後同步 " + time_text(st["lastSync"])))
        cv.create_text(size / 2, size / 2 - 34 * sc, text=icon, fill=color, font=fnt(40))
        cv.create_text(size / 2, size / 2 + 12 * sc, text=title, fill=color, font=fnt(19))
        cv.create_text(size / 2, size / 2 + 38 * sc, text=sub, fill=SUB, font=fnt(13))
        if ph == "no_peer":
            self.label(p, "兩邊要連同一個網路（Wi-Fi 或網路線都可以）", SUB, 15, anchor="center", pady=(0, 8))
        else:
            ctk.CTkFrame(p, fg_color=NAVY, height=8).pack()

    def update_progress(self, tr):
        if not self.prog or not tr:
            return
        cv, arc, pct, left = self.prog
        try:
            cv.itemconfigure(arc, extent=-3.6 * tr.percent)
            cv.itemconfigure(pct, text="%d%%" % tr.percent)
            s = tr.seconds_left()
            cv.itemconfigure(left, text=core.fmt_size(tr.total) if s < 0 else ("還要約 %d 秒" % s if s < 60 else "還要約 %d 分鐘" % ((s + 30) // 60)))
        except Exception:
            pass

    def tick(self):
        try:
            if self.page == "main":
                st = self.e.state()
                if self.main_sig(st) != self.sig:
                    y = self.body._parent_canvas.yview()[0] if self.body else 0
                    self.render_main()
                    self.after(10, lambda: self.body._parent_canvas.yview_moveto(y))
                else:
                    self.update_progress(st["transfer"])
        except Exception as ex:
            print("tick:", ex)
        self.after(400, self.tick)

    # ---------------- 加入裝置 ----------------
    def show_pair(self):
        self.page = "pair"
        p = self.new_page("加入裝置")
        c = self.card(p)
        self.label(c, "在手機打開「%s」→「加入裝置」→ 按「掃描對方的 QR Code」，掃下面這個圖" % APP_NAME, size=20, anchor="center")
        q = max(200, min(330, self.wrap() - 60))
        img = qrcode.make(self.e.pair_code(), border=2).get_image().convert("RGB").resize((q * 2, q * 2), Image.NEAREST)
        box = ctk.CTkFrame(p, fg_color="white", corner_radius=16)
        box.pack(pady=8)
        ctk.CTkLabel(box, text="", image=ctk.CTkImage(img, size=(q, q))).pack(padx=16, pady=16)
        self.label(p, "這台電腦：" + self.e.name, size=20, anchor="center", pady=(6, 0))
        ips = self.e.local_ips()
        self.label(p, "網路位址：" + ("、".join(ips) if ips else "沒有連上網路"), SUB, 17, anchor="center", pady=(4, 16))
        self.button(p, "返回", self.show_main, filled=False)

    # ---------------- 設定 ----------------
    def show_settings(self):
        self.page = "settings"
        p = self.new_page("設定")

        c = self.card(p)
        self.label(c, "畫面大小", SUB, 18)
        row = ctk.CTkFrame(c, fg_color=CARD)
        row.pack(fill="x", pady=(8, 0))
        kw = dict(height=50, corner_radius=12, fg_color="transparent", border_width=2, border_color=GOLD, text_color=GOLD, hover_color=DEEP)
        ctk.CTkButton(row, text="－", width=60, font=F(26), command=lambda: self.set_zoom(self.zoom - 0.1), **kw).pack(side="left")
        ctk.CTkButton(row, text="預設", width=86, font=F(20), command=lambda: self.set_zoom(1.0), **kw).pack(side="right")
        ctk.CTkButton(row, text="＋", width=60, font=F(26), command=lambda: self.set_zoom(self.zoom + 0.1), **kw).pack(side="right", padx=(0, 10))
        ctk.CTkLabel(row, text="%d%%" % round(self.zoom * 100), font=F(24), text_color=CREAM).pack(side="left", fill="x", expand=True)
        self.label(c, "也可以按 Ctrl＋滾輪、Ctrl＋加號／減號", SUB, 16, pady=(8, 0))

        c = self.card(p)
        self.label(c, "這台電腦的名稱", SUB, 18)
        holder = ctk.CTkFrame(c, fg_color=CARD)
        holder.pack(fill="x", pady=(6, 0))
        self.name_view(holder)

        c = self.card(p)
        self.label(c, "同步資料夾", SUB, 18)
        self.label(c, self.e.sync_dir, pady=(6, 12))
        row = ctk.CTkFrame(c, fg_color=CARD)
        row.pack(fill="x")
        row.columnconfigure((0, 1), weight=1, uniform="b")
        ctk.CTkButton(row, text="更換資料夾", command=self.pick_folder, height=58, corner_radius=14, font=F(21), fg_color="transparent",
                      border_width=2, border_color=GOLD, text_color=GOLD, hover_color=DEEP).grid(row=0, column=0, sticky="ew", padx=(0, 6))
        ctk.CTkButton(row, text="桌面加捷徑", command=lambda: (make_desktop_shortcut(self.e.sync_dir), self.e.show("桌面已放好「同步區」捷徑")),
                      height=58, corner_radius=14, font=F(21), fg_color="transparent", border_width=2, border_color=GOLD,
                      text_color=GOLD, hover_color=DEEP).grid(row=0, column=1, sticky="ew", padx=(6, 0))

        c = self.card(p)
        row = ctk.CTkFrame(c, fg_color=CARD)
        row.pack(fill="x")
        ctk.CTkLabel(row, text="刪除也同步", font=F(22), text_color=CREAM).pack(side="left")
        sw = ctk.CTkSwitch(row, text="", width=60, switch_width=56, switch_height=28, progress_color=GOLD, button_color=CREAM,
                           fg_color=DEEP, command=lambda: self.e.set_prop_delete(sw.get() == 1))
        if self.e.settings["propDel"]:
            sw.select()
        sw.pack(side="right")
        self.label(c, "在這台電腦刪掉檔案時，其他手機也一起刪。對方刪掉的會先放進回收區，30 天內可以救回。", SUB, 17, pady=(6, 0))

        c = self.card(p)
        self.label(c, "防火牆（讓手機連得進來）", SUB, 18)
        fw_text = {"ok": ("已設定好", GREEN), "block": ("被封鎖，手機連不進來", RED), "missing": ("還沒設定，手機連不進來", RED),
                   "checking": ("檢查中…", SUB)}.get(self.fw, ("無法檢查", SUB))
        self.label(c, fw_text[0], fw_text[1], 21, pady=(6, 12))
        if self.fw == "ok":
            self.button(c, "移除防火牆設定", lambda: self.confirm(
                "移除防火牆設定", "移除後手機就連不進這台電腦了。確定嗎？", "移除", self.fw_remove), filled=False, color=RED, size=21)
        else:
            self.button(c, "修復連線", self.fw_fix, size=21)

        st = self.e.state()
        c = self.card(p)
        self.label(c, "已配對的裝置", SUB, 18)
        if not st["peers"]:
            self.label(c, "還沒有配對的手機", pady=(6, 0))
        checks = {}
        for peer in st["peers"]:
            r = ctk.CTkFrame(c, fg_color=CARD)
            r.pack(fill="x", pady=(8, 0))
            cb = ctk.CTkCheckBox(r, text=peer["name"], font=F(22), text_color=CREAM, checkbox_width=28, checkbox_height=28,
                                 fg_color=GOLD, hover_color=GOLD_HOVER, border_color=SUB, checkmark_color=NAVY)
            cb.pack(side="left")
            ctk.CTkLabel(r, text="已連線" if peer["online"] else "離線", font=F(18), text_color=GREEN if peer["online"] else DIM).pack(side="right")
            checks[peer["id"]] = (cb, peer["name"])
        if st["peers"]:
            hint = ctk.CTkLabel(c, text="", font=F(18), text_color=AMBER)

            def remove():
                ids = [i for i, (cb, _) in checks.items() if cb.get() == 1]
                if not ids:
                    hint.configure(text="請先勾選要移除的裝置"); hint.pack(fill="x", pady=(8, 0)); return
                names = "、".join(n for i, (cb, n) in checks.items() if i in ids)
                self.confirm("移除裝置", "確定要移除「%s」嗎？移除後就不會再跟它同步，檔案不會被刪掉。" % names, "移除",
                             lambda: (self.e.remove_peers(ids), self.show_settings()))
            self.button(c, "移除勾選的裝置", remove, filled=False, color=RED, pady=(12, 0))

        self.button(p, "返回", self.show_main, filled=False, pady=(6, 0))

    def name_view(self, holder):
        for w in holder.winfo_children():
            w.destroy()
        row = ctk.CTkFrame(holder, fg_color=CARD)
        row.pack(fill="x")
        ctk.CTkLabel(row, text=self.e.name, font=F(22), text_color=CREAM, anchor="w").pack(side="left")
        ctk.CTkButton(row, text="修改", command=lambda: self.name_edit(holder), width=80, height=42, font=F(19),
                      fg_color="transparent", text_color=GOLD, hover_color=DEEP).pack(side="right")

    def name_edit(self, holder):
        """點「修改」才變成輸入框；Enter 確定"""
        for w in holder.winfo_children():
            w.destroy()
        ent = ctk.CTkEntry(holder, font=F(22), height=50, fg_color=DEEP, border_color=GOLD, border_width=2, text_color=CREAM)
        ent.insert(0, self.e.name)
        ent.pack(fill="x")
        ent.focus_set()
        ent.select_range(0, "end")

        def save(_=None):
            self.e.rename(ent.get())
            self.name_view(holder)
        ent.bind("<Return>", save)
        ent.bind("<Escape>", lambda _: self.name_view(holder))
        ent.bind("<FocusOut>", save)

    def pick_folder(self):
        d = filedialog.askdirectory(title="選擇同步資料夾", initialdir=self.e.sync_dir)
        if not d:
            return
        d = os.path.normpath(d)
        self.confirm("更換同步資料夾", "改用「%s」？\n原本資料夾裡的檔案會留著，但不再同步。" % d, "確定",
                     lambda: (self.e.change_folder(d), self.after(300, self.show_settings)), ok_color=GOLD)

    # ---------------- 回收區 ----------------
    def show_trash(self):
        self.page = "trash"
        p = self.new_page("回收區")
        st = self.e.state()
        self.label(p, "別支手機刪掉或被新版本取代的檔案，保留 30 天。", SUB, 18, anchor="center", pady=(0, 12))
        items = st["trash"]
        if not items:
            c = self.card(p)
            self.label(c, "回收區是空的", anchor="center")
        else:
            checks = {}
            bar = ctk.CTkFrame(p, fg_color=NAVY)
            bar.pack(fill="x")
            bar.columnconfigure((0, 1, 2), weight=1, uniform="b")
            hint = ctk.CTkLabel(p, text="", font=F(18), text_color=AMBER)

            def sel():
                return [i for i, cb in checks.items() if cb.get() == 1]

            def all_toggle():
                on = len(sel()) != len(checks)
                for cb in checks.values():
                    cb.select() if on else cb.deselect()

            def need():
                if sel():
                    return True
                hint.configure(text="請先勾選檔案"); hint.pack(fill="x", pady=(8, 0), after=bar)
                return False

            def restore():
                if need():
                    self.e.restore(set(sel())); self.after(600, self.show_trash)

            def delete():
                if need():
                    ids = set(sel())
                    self.confirm("永久刪除", "確定要永久刪除勾選的 %d 個檔案嗎？刪除後就救不回來了。" % len(ids), "永久刪除",
                                 lambda: (self.e.delete_forever(ids), self.show_trash()))
            for col, (t, cmd, color) in enumerate([("全選", all_toggle, GOLD), ("還原", restore, GOLD), ("永久刪除", delete, RED)]):
                ctk.CTkButton(bar, text=t, command=cmd, height=58, corner_radius=14, font=F(21), fg_color="transparent",
                              border_width=2, border_color=color, text_color=color, hover_color=DEEP).grid(
                    row=0, column=col, sticky="ew", padx=(0 if col == 0 else 5, 0 if col == 2 else 5))
            c = self.card(p)
            c.master.pack_configure(pady=(12, 12))
            for it in items:
                r = ctk.CTkFrame(c, fg_color=CARD)
                r.pack(fill="x", pady=6)
                cb = ctk.CTkCheckBox(r, text="", width=30, checkbox_width=28, checkbox_height=28, fg_color=GOLD,
                                     hover_color=GOLD_HOVER, border_color=SUB, checkmark_color=NAVY)
                cb.pack(side="left", anchor="n", pady=4)
                col = ctk.CTkFrame(r, fg_color=CARD)
                col.pack(side="left", fill="x", expand=True, padx=(6, 0))
                ctk.CTkLabel(col, text=it["p"].split("/")[-1], font=F(20), text_color=CREAM, anchor="w").pack(fill="x")
                ctk.CTkLabel(col, text="還剩 %d 天・%s" % (self.e.days_left(it), it["r"]), font=F(16), text_color=SUB, anchor="w").pack(fill="x")
                checks[it["id"]] = cb
        self.button(p, "返回", self.show_main, filled=False, pady=(6, 0))

    # ---------------- 關閉 ----------------
    def on_close(self):
        """按 X：同步完全關閉、程式結束（記住視窗大小位置）"""
        try:
            if self.state() == "normal":
                self.e.settings["geom"] = self.geometry()
                self.e._save_settings()
        except Exception:
            pass
        self.e.stop()
        self.destroy()


def resource(name):
    base = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, name)


def single_instance():
    """同一時間只能開一個（第二個會直接結束）"""
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        s.bind(("127.0.0.1", 45457))
        s.listen(1)
        return s
    except OSError:
        return None


# ---------------- 自動測試：產生畫面預覽圖 ----------------
def smoke():
    import tempfile
    from PIL import ImageGrab
    tmp = tempfile.mkdtemp()
    e = core.Engine(os.path.join(tmp, "data"), "D:\\同步區")
    e.settings["name"] = "書房電腦"
    t0 = core.now_ms()
    sample_peers = [{"id": "a", "name": "太太的手機", "online": True}, {"id": "b", "name": "Galaxy S23 Ultra", "online": False}]
    trash = [{"id": "1", "p": "相簿/首爾旅遊第一天.jpg", "d": t0 - 2 * core.DAY, "r": "被「太太的手機」刪除", "s": 1},
             {"id": "2", "p": "文件/行程表.xlsx", "d": t0 - 10 * core.DAY, "r": "被「太太的手機」的新版本取代", "s": 1}]
    tr = core.Transfer("recv", "太太的手機", "首爾旅遊.mp4", 650, 1000, 3, 8)
    tr.started = t0 - 10000
    states = {
        "1_main": dict(phase="idle", transfer=None, on=True),
        "2_sending": dict(phase="syncing", transfer=tr, on=True),
        "3_off": dict(phase="off", transfer=None, on=False),
    }
    base = {"message": None, "peers": sample_peers, "lastSync": t0, "fileCount": 1280, "trash": trash, "excluded": {"b"}}
    cur = dict(states["1_main"])
    e.state = lambda: dict(base, **cur)
    e.peers = {p["id"]: {"id": p["id"], "name": p["name"], "ip": "1.2.3.4", "seen": t0 if p["online"] else 0} for p in sample_peers}
    e.trash = trash
    app = App(e)
    app.geometry("600x740+0+0")
    os.makedirs("shots", exist_ok=True)

    def grab(name):
        app.update(); time.sleep(0.6); app.update()
        x, y = app.winfo_rootx(), app.winfo_rooty()
        ImageGrab.grab(bbox=(x, y, x + app.winfo_width(), y + app.winfo_height())).save("shots/%s.png" % name)
    for n, s in states.items():
        cur.clear(); cur.update(s)
        app.fw = "ok"
        app.show_main(); grab(n)
    app.on_drag_enter(None); grab("10_drag"); app.on_drag_leave(None)
    app.fw = "missing"; cur.clear(); cur.update(states["1_main"]); app.show_main(); grab("9_firewall")
    app.fw = "ok"
    cur.clear(); cur.update(phase="idle", transfer=None, on=True)
    app.show_pair(); grab("4_pair")
    app.show_settings(); grab("5_settings")
    app.set_zoom(1.3); app.update(); time.sleep(0.3); app.show_main(); grab("7_zoom130")
    app.set_zoom(0.8); app.update(); time.sleep(0.3); app.show_main(); grab("8_zoom80")
    app.set_zoom(1.0)
    app.show_trash(); grab("6_trash")
    app.destroy()
    print("smoke ok")


def main():
    if SMOKE:
        smoke(); return
    lock = single_instance()
    if lock is None:
        return
    first = not os.path.exists(os.path.join(app_data_dir(), "settings.json"))
    e = core.Engine(app_data_dir(), default_sync_dir())
    try:
        os.makedirs(e.sync_dir, exist_ok=True)
    except Exception:
        pass
    if first or not e.settings.get("shortcutDone"):
        make_desktop_shortcut(e.sync_dir)
        e.settings["shortcutDone"] = True
        e._save_settings()
    # 更新後第一次打開：告訴你新版已經生效
    if e.settings.get("lastVersion") != VERSION:
        if not first:
            e.show("已更新到 v" + VERSION)
        e.settings["lastVersion"] = VERSION
        e._save_settings()
    e.start()      # 打開就開始同步
    App(e).mainloop()
    e.stop()


if __name__ == "__main__":
    main()
