# -*- coding: utf-8 -*-
"""
手機同步 電腦版 — 同步核心（跟手機版用同一套通訊方式，可以互相同步）

- 用區網廣播找到同一組配對的手機／電腦
- 「拉」的方式同步：向對方要檔案清單，缺什麼就下載什麼
- 按「立即同步」才同步；按的一方會通知其他手機來拉
"""
import base64
import hashlib
import hmac
import json
import os
import queue
import random
import secrets
import shutil
import socket
import threading
import time
import uuid

UDP_PORT = 45454
TCP_PORT = int(os.environ.get("PHONESYNC_TCP_PORT", "45455"))   # 測試用可改
PEER_TCP_PORT = 45455
SETTLE_MS = 4000
ONLINE_MS = 20000
TRASH_DIR = ".回收區"
TMP_DIR = ".同步暫存"
TRASH_DAYS = 30
DAY = 24 * 3600 * 1000
BAD_WIN_CHARS = set('<>:"\\|?*')


def now_ms():
    return int(time.time() * 1000)


def hmac32(key, msg):
    return hmac.new(key.encode("utf-8"), msg.encode("utf-8"), hashlib.sha256).hexdigest()[:32]


def sign(key, op, dev_id, ts, path="", off=0):
    return hmac32(key, f"{op}|{dev_id}|{ts}|{path}|{off}")


def sha256_file(fp):
    h = hashlib.sha256()
    with open(fp, "rb") as f:
        while True:
            b = f.read(1 << 20)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def safe_path(p):
    if not p or p.startswith("/"):
        return False
    for part in p.split("/"):
        if not part or part == ".." or part.startswith("."):
            return False
        if os.name == "nt" and (any(c in BAD_WIN_CHARS for c in part) or part.endswith((" ", "."))):
            return False
    return True


def fmt_size(b):
    if b >= 1 << 30:
        return "%.1f GB" % (b / (1 << 30))
    if b >= 1 << 20:
        return "%.1f MB" % (b / (1 << 20))
    if b >= 1 << 10:
        return "%d KB" % (b // 1024)
    return "%d B" % b


def set_hidden(path):
    if os.name == "nt":
        try:
            import ctypes
            ctypes.windll.kernel32.SetFileAttributesW(str(path), 0x02)
        except Exception:
            pass


# ---------------- 網路格式：一行 JSON 標頭 + 資料 ----------------

def read_header(f):
    buf = bytearray()
    while True:
        b = f.read(1)
        if not b:
            raise IOError("連線中斷")
        if b == b"\n":
            break
        buf += b
        if len(buf) > 256 * 1024:
            raise IOError("標頭太長")
    return json.loads(buf.decode("utf-8"))


def write_header(f, h):
    f.write((json.dumps(h, ensure_ascii=False) + "\n").encode("utf-8"))
    f.flush()


def read_exact(f, n):
    out = bytearray()
    while len(out) < n:
        b = f.read(n - len(out))
        if not b:
            raise IOError("連線中斷")
        out += b
    return bytes(out)


class Conn:
    def __init__(self, ip, req, port=PEER_TCP_PORT, connect_s=4, read_s=20):
        self.sock = socket.create_connection((ip, port), timeout=connect_s)
        self.sock.settimeout(read_s)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.r = self.sock.makefile("rb", buffering=1 << 16)
        self.w = self.sock.makefile("wb", buffering=1 << 16)
        write_header(self.w, req)
        self.header = read_header(self.r)

    def close(self):
        for x in (self.r, self.w, self.sock):
            try:
                x.close()
            except Exception:
                pass

    def __enter__(self):
        return self

    def __exit__(self, *a):
        self.close()


class Transfer:
    def __init__(self, direction, peer_name, file, done, total, index, count):
        self.dir = direction          # "send" / "recv"
        self.peer_name = peer_name
        self.file = file
        self.done = done
        self.total = total
        self.index = index
        self.count = count
        self.started = now_ms()
        self.start_done = done

    @property
    def percent(self):
        return 100 if self.total <= 0 else max(0, min(100, self.done * 100 // self.total))

    def seconds_left(self):
        el = now_ms() - self.started
        moved = self.done - self.start_done
        if el < 1500 or moved <= 0:
            return -1
        return max(0, int((self.total - self.done) / (moved * 1000.0 / el)))


class Engine:
    def __init__(self, data_dir, default_sync_dir):
        self.data_dir = data_dir
        os.makedirs(data_dir, exist_ok=True)
        self.lock = threading.RLock()
        s = self._read("settings.json", {})
        changed = False
        if "id" not in s:
            s["id"] = uuid.uuid4().hex[:16]; changed = True
        if "key" not in s:
            s["key"] = base64.urlsafe_b64encode(secrets.token_bytes(24)).decode().rstrip("="); changed = True
        if "name" not in s:
            s["name"] = (socket.gethostname() or "電腦"); changed = True
        if "dir" not in s:
            s["dir"] = default_sync_dir; changed = True
        s.setdefault("propDel", False)
        s.setdefault("blocked", [])
        s.setdefault("lastSync", 0)
        s.setdefault("oldKeys", [])      # 以前用過的配對密碼（用來把舊成員拉回同一組）
        s.setdefault("keySince", 0)      # 目前密碼開始使用的時間（合併時新的勝出）
        self.settings = s
        if changed:
            self._save_settings()
        self.index = {e["p"]: e for e in self._read("index.json", [])}
        self.tombs = {t["p"]: t for t in self._read("tombs.json", [])}
        self.trash = self._read("trash.json", [])
        self.peers = {}
        for p in self._read("peers.json", []):
            if p["id"] not in s["blocked"]:
                self.peers[p["id"]] = {"id": p["id"], "name": p["n"], "ip": p.get("ip") or None, "seen": 0}
        self.running = False
        self.paused = False
        self.scanning = False
        self.transfer = None
        self.message = None
        self.wake = threading.Event()
        self.beacon_now = threading.Event()
        self.pull_queue = set()
        self.picking = False        # 是否正在挑選（False = 全部）
        self.excluded = set()       # 這次不同步的裝置（每次打開都是全部勾選）
        self.no_relay = set()       # 對方有指定對象：從它拿到新檔後不轉告別台
        self.manual = False
        self.jobs = queue.Queue()     # 在工作執行緒上執行的動作（還原、刪除、換資料夾）
        self.server = None
        self.udp = None
        self.threads = []

    # ---------------- 設定 ----------------
    @property
    def dev_id(self):
        return self.settings["id"]

    @property
    def key(self):
        return self.settings["key"]

    @property
    def name(self):
        return self.settings["name"]

    @property
    def sync_dir(self):
        return self.settings["dir"]

    def _read(self, name, default):
        try:
            with open(os.path.join(self.data_dir, name), "r", encoding="utf-8") as f:
                return json.load(f)
        except Exception:
            return default

    def _write(self, name, obj):
        tmp = os.path.join(self.data_dir, name + ".tmp")
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(obj, f, ensure_ascii=False)
        os.replace(tmp, os.path.join(self.data_dir, name))

    def _save_settings(self):
        self._write("settings.json", self.settings)

    def _save_index(self):
        self._write("index.json", list(self.index.values()))

    def _save_tombs(self):
        self._write("tombs.json", list(self.tombs.values()))

    def _save_trash(self):
        self._write("trash.json", self.trash)

    def _save_peers(self):
        self._write("peers.json", [{"id": p["id"], "n": p["name"], "ip": p["ip"] or ""} for p in self.peers.values()])

    def show(self, msg):
        self.message = (msg, now_ms())

    # ---------------- 開啟／關閉 ----------------
    def start(self):
        if self.running:
            return
        self.running = True
        self.paused = False
        self.threads = [threading.Thread(target=f, daemon=True) for f in
                        (self._server_loop, self._udp_loop, self._beacon_loop, self._work_loop)]
        for t in self.threads:
            t.start()
        self.wake.set()

    def stop(self):
        if not self.running:
            return
        self.running = False
        self.transfer = None
        self.manual = False
        self.pull_queue.clear()
        for s in (self.server, self.udp):
            try:
                if s:
                    s.close()
            except Exception:
                pass
        self.wake.set()
        self.beacon_now.set()

    def sync_now(self):
        if not self.running:
            self.start()
        self.paused = False
        self.manual = True
        self.wake.set()
        self.beacon_now.set()

    def toggle_pause(self):
        self.paused = not self.paused
        if not self.paused:
            self.sync_now()

    def toggle_selected(self, pid):
        """全部勾選時點一台 → 只跟這台；再點別台 → 加進來；點已選的 → 拿掉（全拿掉就回到全部）"""
        allp = set(self.peers)
        if not self.picking:
            self.picking = True
            self.excluded = allp - {pid}
        elif pid in self.excluded:
            self.excluded.discard(pid)
        else:
            self.excluded.add(pid)
            if allp <= self.excluded:
                self.select_all()

    def select_all(self):
        self.excluded = set()
        self.picking = False

    def rename(self, n):
        n = n.strip() or socket.gethostname()
        self.settings["name"] = n
        self._save_settings()
        self.beacon_now.set()

    def set_prop_delete(self, v):
        self.settings["propDel"] = bool(v)
        self._save_settings()

    def change_folder(self, d):
        def job():
            if os.path.normcase(os.path.abspath(d)) == os.path.normcase(os.path.abspath(self.sync_dir)):
                return
            self.settings["dir"] = d
            self._save_settings()
            self.index, self.tombs, self.trash = {}, {}, []
            self._save_index(); self._save_tombs(); self._save_trash()
            os.makedirs(d, exist_ok=True)
        self.jobs.put(job)
        self.wake.set()

    def remove_peers(self, ids):
        self.settings["blocked"] = list(set(self.settings["blocked"]) | set(ids))
        self._save_settings()
        for i in ids:
            self.peers.pop(i, None)
        self._save_peers()

    # ---------------- 配對 ----------------
    def local_ips(self):
        ips = set()
        try:
            for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
                ip = info[4][0]
                if not ip.startswith("127."):
                    ips.add(ip)
        except Exception:
            pass
        try:   # 找出預設路由用的 IP
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect(("10.255.255.255", 1))
            ip = s.getsockname()[0]
            s.close()
            if not ip.startswith("127."):
                ips.add(ip)
        except Exception:
            pass
        return sorted(ips)

    def pair_code(self):
        return "|".join(["ARCHIESYNC2", self.key, self.dev_id, "1" if self.peers else "0",
                         ",".join(self.local_ips()), self.name.replace("|", " ")])

    # ---------------- 檔案清單 ----------------
    def list_files(self):
        return sorted(self.index.values(), key=lambda e: -e["v"])

    def online_peers(self):
        t = now_ms()
        return [p for p in self.peers.values() if t - p["seen"] < ONLINE_MS and p["ip"]]

    def _scan(self):
        root = self.sync_dir
        if not os.path.isdir(root):
            return False
        t = now_ms()
        self.scanning = not self.index
        out, seen, changed, unsettled = {}, set(), 0, False
        try:
            for dirpath, dirnames, filenames in os.walk(root):
                dirnames[:] = [d for d in dirnames if not d.startswith(".")]
                for fn in filenames:
                    if fn.startswith(".") or fn.lower() == "desktop.ini" or fn.lower() == "thumbs.db":
                        continue
                    if not self.running:
                        return False
                    full = os.path.join(dirpath, fn)
                    rel = os.path.relpath(full, root).replace("\\", "/")
                    try:
                        st = os.stat(full)
                    except OSError:
                        continue
                    seen.add(rel)
                    size, mtime = st.st_size, st.st_mtime_ns // 1_000_000
                    prev = self.index.get(rel)
                    if prev and prev["s"] == size and prev["m"] == mtime:
                        out[rel] = prev
                        continue
                    if t - mtime < SETTLE_MS:
                        unsettled = True
                        if prev:
                            out[rel] = prev
                        continue
                    try:
                        h = sha256_file(full)
                    except OSError:
                        unsettled = True
                        if prev:
                            out[rel] = prev
                        continue
                    if prev and prev["h"] == h:
                        out[rel] = dict(prev, s=size, m=mtime)
                    else:
                        out[rel] = {"p": rel, "s": size, "m": mtime, "h": h, "v": t}
                        changed += 1
        finally:
            self.scanning = False
        removed = [e for p, e in self.index.items() if p not in seen]
        tomb_changed = False
        for e in removed:
            self.tombs[e["p"]] = {"p": e["p"], "h": e["h"], "d": t, "x": bool(self.settings["propDel"])}
            tomb_changed = True
        for p in out:
            if self.tombs.pop(p, None):
                tomb_changed = True
        for p in [p for p, tb in self.tombs.items() if t - tb["d"] > 180 * DAY]:
            del self.tombs[p]; tomb_changed = True
        if out != self.index:
            self.index = out
            self._save_index()
        if tomb_changed:
            self._save_tombs()
        if unsettled:
            threading.Timer(SETTLE_MS / 1000 + 0.5, self.wake.set).start()
        return changed + len(removed) > 0

    # ---------------- 主要工作迴圈 ----------------
    def _work_loop(self):
        while self.running:
            self.wake.wait(15)
            self.wake.clear()
            if not self.running:
                break
            try:
                while not self.jobs.empty():
                    self.jobs.get_nowait()()
                if self.paused:
                    self.manual = False; self.pull_queue.clear(); continue
                root = self.sync_dir
                os.makedirs(root, exist_ok=True)
                for d in (TRASH_DIR, TMP_DIR):
                    p = os.path.join(root, d)
                    if not os.path.isdir(p):
                        os.makedirs(p, exist_ok=True)
                        set_hidden(p)
                is_manual, self.manual = self.manual, False
                self._scan()
                self._purge_trash()
                none_selected = is_manual and self.peers and all(pid in self.excluded for pid in self.peers)
                online = [p for p in self.online_peers() if p["id"] not in self.excluded]
                if is_manual and not online and not none_selected:
                    for _ in range(8):
                        self.beacon_now.set()
                        time.sleep(1)
                        online = [p for p in self.online_peers() if p["id"] not in self.excluded]
                        if online or not self.running:
                            break
                targets = list(self.pull_queue)
                self.pull_queue.clear()
                if is_manual:
                    targets += [p["id"] for p in online if p["id"] not in targets]
                changed_from, all_ok = set(), True
                for pid in targets:
                    if self.paused or not self.running:
                        break
                    p = self.peers.get(pid)
                    if not p or not p["ip"]:
                        continue
                    r = self._pull_from(p)
                    if r == "changed":
                        changed_from.add(pid)
                    elif r == "failed":
                        all_ok = False
                relay_from = changed_from - self.no_relay
                self.no_relay -= set(targets)
                if is_manual:
                    self._notify(set(self.excluded), only_me=bool(self.excluded))
                elif relay_from:
                    self._notify(changed_from | self.excluded)
                if none_selected:
                    self.show("請至少勾選一台要同步的裝置")
                elif is_manual and not online:
                    self.show("找不到其他手機。請在手機上打開「手機同步」，並連同一個網路。")
                if targets and all_ok:
                    self.settings["lastSync"] = now_ms(); self._save_settings()
            except Exception as e:
                print("work:", e)

    def _req(self, op, path="", off=0, **extra):
        ts = now_ms()
        r = {"op": op, "id": self.dev_id, "ts": ts, "p": path, "off": off, "name": self.name,
             "mac": sign(self.key, op, self.dev_id, ts, path, off)}
        if TCP_PORT != PEER_TCP_PORT:
            r["port"] = TCP_PORT
        r.update(extra)
        return r

    def _port(self, p):
        return p.get("port", PEER_TCP_PORT)

    def _pull_from(self, peer):
        try:
            with Conn(peer["ip"], self._req("list"), port=self._port(peer)) as c:
                if not c.header.get("ok"):
                    return "failed"
                listing = json.loads(read_exact(c.r, int(c.header["len"])).decode("utf-8"))
        except Exception as e:
            print("list", peer["name"], e)
            return "failed"
        name = listing.get("name", peer["name"])
        if name != peer["name"]:
            peer["name"] = name; self._save_peers()
        root = self.sync_dir
        changed = False
        # 1) 對方刪掉、要求一起刪的 → 放回收區
        for t in listing.get("tombs", []):
            if not t.get("x") or not safe_path(t["p"]):
                continue
            l = self.index.get(t["p"])
            if not l:
                continue
            if l["h"] != t["h"] and l["v"] > t["d"]:
                continue
            fp = os.path.join(root, *t["p"].split("/"))
            if os.path.exists(fp):
                st = os.stat(fp)
                if not (st.st_size == l["s"] and st.st_mtime_ns // 1_000_000 == l["m"]):
                    continue
            if not os.path.exists(fp) or self._to_trash(fp, t["p"], "被「%s」刪除" % name):
                self.index.pop(t["p"], None)
                self.tombs[t["p"]] = {"p": t["p"], "h": l["h"], "d": t["d"], "x": False}
                changed = True
        if changed:
            self._save_index(); self._save_tombs()
        # 2) 缺的或對方比較新的 → 下載
        need = [e for e in listing.get("files", []) if self._should_download(e)]
        failed = False
        for i, e in enumerate(need, 1):
            if self.paused or not self.running:
                break
            r = self._download(peer, name, e, i, len(need))
            if r is True:
                changed = True
            elif r is False:
                failed = True
        self.transfer = None
        return "changed" if changed else ("failed" if failed else "same")

    def _should_download(self, e):
        if not safe_path(e["p"]):
            return False
        l = self.index.get(e["p"])
        if l:
            return l["h"] != e["h"] and e["v"] > l["v"]
        t = self.tombs.get(e["p"])
        if t and (t["h"] == e["h"] or e["v"] <= t["d"]):
            return False
        return True

    def _download(self, peer, peer_name, e, idx, count):
        root = self.sync_dir
        target = os.path.join(root, *e["p"].split("/"))
        local = self.index.get(e["p"])
        if os.path.exists(target):
            st = os.stat(target)
            if not local or st.st_size != local["s"] or st.st_mtime_ns // 1_000_000 != local["m"]:
                return None
        tmp_dir = os.path.join(root, TMP_DIR)
        os.makedirs(tmp_dir, exist_ok=True)
        part = os.path.join(tmp_dir, hashlib.sha1((e["p"] + "|" + e["h"]).encode("utf-8")).hexdigest()[:24] + ".part")
        off = os.path.getsize(part) if os.path.exists(part) else 0
        if off > e["s"]:
            os.remove(part); off = 0
        self.transfer = Transfer("recv", peer_name, e["p"].split("/")[-1], off, e["s"], idx, count)
        try:
            if off < e["s"]:
                with Conn(peer["ip"], self._req("get", e["p"], off, i=idx, n=count), port=self._port(peer), read_s=30) as c:
                    h = c.header
                    if not h.get("ok") or h.get("hash") != e["h"]:
                        return False
                    remaining = int(h["len"])
                    if remaining != e["s"] - off:
                        os.remove(part); return False
                    done = off
                    with open(part, "ab" if off else "wb") as out:
                        while remaining > 0:
                            if self.paused or not self.running:
                                raise IOError("已暫停")
                            b = c.r.read(min(1 << 16, remaining))
                            if not b:
                                raise IOError("連線中斷")
                            out.write(b)
                            remaining -= len(b)
                            done += len(b)
                            self.transfer.done = done
            self.transfer.done = e["s"]
            if os.path.getsize(part) != e["s"] or sha256_file(part) != e["h"]:
                os.remove(part); return False
            if os.path.exists(target) and not self._to_trash(target, e["p"], "被「%s」的新版本取代" % peer_name):
                return False
            os.makedirs(os.path.dirname(target), exist_ok=True)
            os.replace(part, target)
            st = os.stat(target)
            self.index[e["p"]] = {"p": e["p"], "s": st.st_size, "m": st.st_mtime_ns // 1_000_000, "h": e["h"], "v": e["v"]}
            if self.tombs.pop(e["p"], None):
                self._save_tombs()
            self._save_index()
            return True
        except Exception as ex:
            print("download", e["p"], ex)
            return False

    def _notify(self, exclude, only_me=False):
        for p in self.online_peers():
            if p["id"] in exclude:
                continue

            def go(p=p):
                try:
                    with Conn(p["ip"], self._req("notify", nr=only_me), port=self._port(p), read_s=5):
                        pass
                except Exception as e:
                    print("notify", p["name"], e)
            threading.Thread(target=go, daemon=True).start()

    # ---------------- 伺服器 ----------------
    def _server_loop(self):
        while self.running:
            try:
                srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                if os.name != "nt":
                    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                srv.bind(("0.0.0.0", TCP_PORT))
                srv.listen(16)
                self.server = srv
                while self.running:
                    s, addr = srv.accept()
                    threading.Thread(target=self._serve, args=(s, addr[0]), daemon=True).start()
            except Exception as e:
                if self.running:
                    print("server:", e); time.sleep(3)
            finally:
                try:
                    self.server and self.server.close()
                except Exception:
                    pass

    def _serve(self, s, ip):
        try:
            s.settimeout(30)
            r = s.makefile("rb", buffering=1 << 16)
            w = s.makefile("wb", buffering=1 << 16)
            h = read_header(r)
            op, pid, ts = h.get("op", ""), h.get("id", ""), int(h.get("ts", 0))
            path, off = h.get("p", ""), int(h.get("off", 0))
            ok = pid and pid != self.dev_id and pid not in self.settings["blocked"] and \
                h.get("mac") == sign(self.key, op, pid, ts, path, off)
            if not ok:
                write_header(w, {"ok": False, "err": "not_paired"}); return
            self._see_peer(pid, h.get("name", "手機"), ip, h.get("port"))
            if op == "list":
                body = json.dumps({"name": self.name, "files": list(self.index.values()),
                                   "tombs": list(self.tombs.values())}, ensure_ascii=False).encode("utf-8")
                write_header(w, {"ok": True, "len": len(body)})
                w.write(body); w.flush()
            elif op == "get":
                self._serve_file(w, path, off, self.peers.get(pid, {}).get("name", "手機"), int(h.get("i", 1)), int(h.get("n", 1)))
            elif op == "join":
                nk = h.get("newkey", "")
                if len(nk) >= 16:
                    self.adopt_key(nk, now_ms())
                write_header(w, {"ok": True, "name": self.name})
                self.show("已配對：%s" % h.get("name", "手機"))
                self.beacon_now.set()
            elif op == "rekey":
                nk = h.get("newkey", "")
                if len(nk) >= 16:
                    self.adopt_key(nk, int(h.get("ks") or now_ms()))
                write_header(w, {"ok": True, "name": self.name})
                self.beacon_now.set()
            elif op == "notify":
                write_header(w, {"ok": True})
                if not self.paused:
                    if h.get("nr"):
                        self.no_relay.add(pid)
                    self.pull_queue.add(pid); self.wake.set()
            else:
                write_header(w, {"ok": True, "name": self.name})
        except Exception as e:
            print("serve:", e)
        finally:
            try:
                s.close()
            except Exception:
                pass

    def _serve_file(self, w, path, off, peer_name, idx, count):
        e = self.index.get(path)
        fp = os.path.join(self.sync_dir, *path.split("/")) if safe_path(path) else ""
        err = None
        if self.paused:
            err = "paused"
        elif not e:
            err = "gone"
        else:
            try:
                st = os.stat(fp)
                if st.st_size != e["s"] or st.st_mtime_ns // 1_000_000 != e["m"]:
                    err = "changed"
            except OSError:
                err = "changed"
            if not err and (off < 0 or off > e["s"]):
                err = "range"
        if err:
            write_header(w, {"ok": False, "err": err})
            if err == "changed":
                self.wake.set()
            return
        write_header(w, {"ok": True, "len": e["s"] - off, "hash": e["h"]})
        t = Transfer("send", peer_name, os.path.basename(fp), off, e["s"], idx, count)
        self.transfer = t
        try:
            with open(fp, "rb") as f:
                f.seek(off)
                done = off
                while True:
                    if self.paused or not self.running:
                        raise IOError("已暫停")
                    b = f.read(1 << 16)
                    if not b:
                        break
                    w.write(b)
                    done += len(b)
                    t.done = done
                w.flush()
        finally:
            if self.transfer is t:
                self.transfer = None

    # ---------------- 找手機：區網廣播 ----------------
    def _see_peer(self, pid, name, ip, port=None):
        old = self.peers.get(pid)
        was_online = bool(old) and now_ms() - old["seen"] < ONLINE_MS
        p = old or {"id": pid, "name": name, "ip": None, "seen": 0}
        is_new = old is None or old["name"] != name or old["ip"] != (ip or old["ip"])
        p["name"] = name
        p["ip"] = ip or p["ip"]
        p["seen"] = now_ms()
        if port:
            p["port"] = int(port)
        self.peers[pid] = p
        if is_new:
            self._save_peers()
        return was_online

    def _udp_loop(self):
        while self.running:
            try:
                s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                s.bind(("0.0.0.0", UDP_PORT))
                self.udp = s
                while self.running:
                    data, addr = s.recvfrom(4096)
                    try:
                        self._handle_beacon(json.loads(data.decode("utf-8")), addr[0])
                    except Exception:
                        pass
            except Exception:
                if self.running:
                    time.sleep(1.5)
            finally:
                try:
                    self.udp and self.udp.close()
                except Exception:
                    pass

    def adopt_key(self, nk, since):
        cur = self.settings["key"]
        if nk == cur:
            return
        olds = [k for k in [cur] + self.settings.get("oldKeys", []) if k != nk]
        self.settings["oldKeys"] = list(dict.fromkeys(olds))[:6]
        self.settings["key"] = nk
        self.settings["keySince"] = int(since)
        self._save_settings()

    def _handle_beacon(self, j, ip):
        pid = j.get("id", "")
        if j.get("t") != "b" or not pid or pid == self.dev_id or pid in self.settings["blocked"]:
            return
        ts = int(j.get("ts", 0))
        mac = j.get("mac")
        if mac != hmac32(self.key, "b|%s|%d" % (pid, ts)):
            # 對方還在用我以前的密碼：比較誰的比較新，舊的那邊改用新的
            old = next((k for k in self.settings.get("oldKeys", []) if mac == hmac32(k, "b|%s|%d" % (pid, ts))), None)
            if old:
                self._merge_groups(pid, j.get("name", "手機"), ip, old, int(j.get("ks") or 0), j.get("port"))
            return
        was_online = self._see_peer(pid, j.get("name", "手機"), ip, j.get("port"))
        if not was_online and int(j.get("r", 0)) == 0:
            self._send_beacon([ip], reply=True)

    def _merge_groups(self, pid, name, ip, their_key, their_since, port=None):
        if not hasattr(self, "_last_rekey"):
            self._last_rekey = {}
        t = now_ms()
        if t - self._last_rekey.get(pid, 0) < 30000:
            return
        self._last_rekey[pid] = t
        if their_since > self.settings.get("keySince", 0):
            self.adopt_key(their_key, their_since)      # 對方那組比較新：我改用對方的
            self.beacon_now.set()
            return

        def go():
            try:
                ts = now_ms()
                req = {"op": "rekey", "id": self.dev_id, "ts": ts, "p": "", "off": 0, "name": self.name,
                       "newkey": self.key, "ks": self.settings.get("keySince", 0),
                       "mac": sign(their_key, "rekey", self.dev_id, ts, "", 0)}
                if TCP_PORT != PEER_TCP_PORT:
                    req["port"] = TCP_PORT
                with Conn(ip, req, port=int(port) if port else PEER_TCP_PORT, connect_s=3, read_s=8):
                    pass
                self.beacon_now.set()
            except Exception as e:
                print("rekey", name, e)
        threading.Thread(target=go, daemon=True).start()

    def _beacon_loop(self):
        while self.running:
            try:
                self._send_beacon(self._beacon_targets(), reply=False)
            except Exception as e:
                print("beacon:", e)
            self.beacon_now.wait(5)
            self.beacon_now.clear()

    def _send_beacon(self, targets, reply):
        ts = now_ms()
        msg = {"t": "b", "id": self.dev_id, "ts": ts, "name": self.name, "r": 1 if reply else 0,
               "ks": self.settings.get("keySince", 0), "mac": hmac32(self.key, "b|%s|%d" % (self.dev_id, ts))}
        if TCP_PORT != PEER_TCP_PORT:
            msg["port"] = TCP_PORT
        data = json.dumps(msg, ensure_ascii=False).encode("utf-8")
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        try:
            for a in targets:
                try:
                    s.sendto(data, (a, UDP_PORT))
                except Exception:
                    pass
        finally:
            s.close()

    def _beacon_targets(self):
        out = []
        for ip in self.local_ips():
            parts = ip.split(".")
            out.append(".".join(parts[:3] + ["255"]))   # 一般家用網路是 /24
            out.append(".".join(parts[:3] + ["1"]))     # 熱點主機通常是 .1
        out.append("255.255.255.255")
        out += [p["ip"] for p in self.peers.values() if p["ip"]]
        seen, res = set(), []
        for a in out:
            if a not in seen:
                seen.add(a); res.append(a)
        return res

    # ---------------- 回收區 ----------------
    def _to_trash(self, fp, rel, reason):
        tid = "%d_%d" % (now_ms(), random.randint(1000, 9999))
        d = os.path.join(self.sync_dir, TRASH_DIR, tid)
        os.makedirs(d, exist_ok=True)
        try:
            size = os.path.getsize(fp)
            shutil.move(fp, os.path.join(d, os.path.basename(fp)))
        except Exception:
            return False
        self.trash.append({"id": tid, "p": rel, "d": now_ms(), "r": reason, "s": size})
        self._save_trash()
        return True

    def _purge_trash(self):
        t = now_ms()
        root = self.sync_dir
        keep = []
        for it in self.trash:
            d = os.path.join(root, TRASH_DIR, it["id"])
            if t - it["d"] > TRASH_DAYS * DAY:
                shutil.rmtree(d, ignore_errors=True); continue
            if not os.path.exists(os.path.join(d, it["p"].split("/")[-1])):
                continue
            keep.append(it)
        if len(keep) != len(self.trash):
            self.trash = keep; self._save_trash()
        tmp = os.path.join(root, TMP_DIR)
        if os.path.isdir(tmp):
            for fn in os.listdir(tmp):
                p = os.path.join(tmp, fn)
                try:
                    if t - os.path.getmtime(p) * 1000 > 7 * DAY:
                        os.remove(p)
                except OSError:
                    pass

    def days_left(self, it):
        return max(0, TRASH_DAYS - (now_ms() - it["d"]) // DAY)

    def restore(self, ids):
        def job():
            root = self.sync_dir
            keep, n = [], 0
            for it in self.trash:
                if it["id"] not in ids:
                    keep.append(it); continue
                fn = it["p"].split("/")[-1]
                src = os.path.join(root, TRASH_DIR, it["id"], fn)
                if not os.path.exists(src):
                    continue
                dest = os.path.join(root, *it["p"].split("/"))
                if os.path.exists(dest):
                    base, ext = os.path.splitext(dest)
                    i = 1
                    while True:
                        cand = "%s (還原%s)%s" % (base, i if i > 1 else "", ext)
                        if not os.path.exists(cand):
                            dest = cand; break
                        i += 1
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                try:
                    shutil.move(src, dest)
                    shutil.rmtree(os.path.dirname(src), ignore_errors=True)
                    n += 1
                except Exception:
                    keep.append(it)
            self.trash = keep
            self._save_trash()
            if n:
                self.show("已還原 %d 個檔案" % n)
        self.jobs.put(job)
        self.wake.set()
        if not self.running:
            job_runner = self.jobs.get_nowait()
            job_runner()

    def delete_forever(self, ids):
        root = self.sync_dir
        for it in self.trash:
            if it["id"] in ids:
                shutil.rmtree(os.path.join(root, TRASH_DIR, it["id"]), ignore_errors=True)
        self.trash = [it for it in self.trash if it["id"] not in ids]
        self._save_trash()

    # ---------------- 加入檔案（拖曳或選擇） ----------------
    @staticmethod
    def _unique(path):
        if not os.path.exists(path):
            return path
        base, ext = os.path.splitext(path)
        if os.path.isdir(path):
            base, ext = path, ""
        i = 2
        while os.path.exists("%s (%d)%s" % (base, i, ext)):
            i += 1
        return "%s (%d)%s" % (base, i, ext)

    def import_paths(self, paths):
        """把檔案或資料夾複製進同步區（同名自動改名，不覆蓋），完成後自動同步"""
        paths = [p for p in paths if p and os.path.exists(p)]
        if not paths:
            return
        root = os.path.abspath(self.sync_dir)
        self.show("正在加入 %d 個項目…" % len(paths))

        def go():
            n = 0
            os.makedirs(root, exist_ok=True)
            for src in paths:
                try:
                    src = os.path.abspath(src)
                    if os.path.normcase(src).startswith(os.path.normcase(root) + os.sep) or os.path.normcase(src) == os.path.normcase(root):
                        continue        # 已經在同步區裡面
                    dest = self._unique(os.path.join(root, os.path.basename(src.rstrip("\\/"))))
                    if os.path.isdir(src):
                        shutil.copytree(src, dest)
                    else:
                        shutil.copy2(src, dest)
                        os.utime(dest, None)       # 用現在的時間，才看得出是新加的
                    n += 1
                except Exception as e:
                    print("import", src, e)
            if not n:
                self.show("沒有加入任何檔案"); return
            self.show("已加入 %d 個項目，馬上同步" % n)
            time.sleep(SETTLE_MS / 1000 + 0.6)
            self.sync_now()
        threading.Thread(target=go, daemon=True).start()

    # ---------------- 給畫面用的狀態 ----------------
    def state(self):
        t = now_ms()
        msg = self.message[0] if self.message and t - self.message[1] < 8000 else None
        peers = sorted(self.peers.values(), key=lambda p: p["name"])
        tr = self.transfer
        if not self.running:
            phase = "off"
        elif self.paused:
            phase = "paused"
        elif tr:
            phase = "syncing"
        elif self.scanning:
            phase = "scanning"
        elif not any(t - p["seen"] < ONLINE_MS for p in peers):
            phase = "no_peer"
        else:
            phase = "idle"
        return {
            "phase": phase, "transfer": tr, "message": msg,
            "peers": [{"id": p["id"], "name": p["name"], "online": t - p["seen"] < ONLINE_MS} for p in peers],
            "lastSync": self.settings["lastSync"], "fileCount": len(self.index),
            "trash": sorted(self.trash, key=lambda x: -x["d"]), "on": self.running,
            "excluded": set(self.excluded), "picking": self.picking,
        }
