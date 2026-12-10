#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
澄眸 (ChengMou) · macOS & Windows 轻量级跨平台桌面护眼守护程序
功能特性：
1. 自动识别键鼠闲置时间（macOS IOHIDSystem / Windows GetLastInputInfo），人离开电脑时不虚增用眼时长
2. 与 Android 手机、平板、iOS 共用同一个 GitHub / Gitee Gist 时间片账本 (chengmou_eyecare_sync_v1.json)
3. 去重合并计算（如手机 15 分钟 + 电脑 15 分钟 = 30 分钟），到点自动弹出全屏置顶纯黑护眼窗口
4. 支持自定义连续用眼时长、强制黑屏秒数、延后 5 分钟、长按/双击紧急跳过、配对码一键导入
"""

import base64
import ctypes
import json
import os
import platform
import random
import re
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
import tkinter as tk
from tkinter import messagebox

GIST_FILENAME = "chengmou_eyecare_sync_v1.json"
SLICE_SECONDS = 30
CONFIG_PATH = os.path.expanduser("~/.chengmou_eyecare.json")


def detect_desktop_name():
    sys_name = platform.system()
    if sys_name == "Darwin":
        return "Mac 电脑"
    elif sys_name == "Windows":
        return "Windows 电脑"
    return "桌面电脑"


def get_system_idle_seconds():
    """获取系统鼠标/键盘无操作闲置秒数（超过 120 秒视为暂时离开屏幕）"""
    sys_name = platform.system()
    try:
        if sys_name == "Darwin":
            out = subprocess.check_output(
                ["ioreg", "-c", "IOHIDSystem"], stderr=subprocess.DEVNULL
            ).decode("utf-8", errors="ignore")
            m = re.search(r'"HIDIdleTime"\s*=\s*(\d+)', out)
            if m:
                return int(m.group(1)) / 1_000_000_000.0
        elif sys_name == "Windows":
            class LASTINPUTINFO(ctypes.Structure):
                _fields_ = [("cbSize", ctypes.c_uint), ("dwTime", ctypes.c_uint)]

            lii = LASTINPUTINFO()
            lii.cbSize = ctypes.sizeof(LASTINPUTINFO)
            if ctypes.windll.user32.GetLastInputInfo(ctypes.byref(lii)):
                millis = ctypes.windll.kernel32.GetTickCount() - lii.dwTime
                return max(0.0, millis / 1000.0)
    except Exception:
        pass
    return 0.0


class ChengMouDesktopApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title("澄眸 · 跨端护眼与远眺提醒")
        self.root.geometry("430x540")
        self.root.configure(bg="#EAF6F2")
        self.root.resizable(False, False)

        self.state = self.load_state()
        self.is_break_active = False
        self.break_remaining = 0
        self.blackout_windows = []
        self.last_sync_ts = 0.0

        self.build_ui()
        self.record_local_slice()
        self.refresh_ui()
        self.schedule_tick()
        if self.state.get("token") and self.state.get("gistId"):
            threading.Thread(target=self.sync_cloud, args=(False,), daemon=True).start()

    def load_state(self):
        default_st = {
            "deviceId": "desk_" + "".join(random.choices("0123456789abcdef", k=6)),
            "deviceName": detect_desktop_name(),
            "provider": "github",
            "token": "",
            "gistId": "",
            "config": {
                "workLimitMinutes": 30,
                "breakDurationSeconds": 60,
                "naturalRestMinutes": 5,
                "snoozeMinutes": 5,
                "updatedAt": int(time.time() * 1000),
            },
            "lastResetAt": int(time.time() * 1000),
            "snoozeUntil": 0,
            "devices": {},
        }
        if os.path.exists(CONFIG_PATH):
            try:
                with open(CONFIG_PATH, "r", encoding="utf-8") as f:
                    saved = json.load(f)
                default_st.update(saved)
            except Exception:
                pass
        return default_st

    def save_state(self):
        try:
            with open(CONFIG_PATH, "w", encoding="utf-8") as f:
                json.dump(self.state, f, ensure_ascii=False, indent=2)
        except Exception:
            pass

    def record_local_slice(self):
        idle_sec = get_system_idle_seconds()
        if idle_sec > 120.0:
            return  # 键鼠闲置超过 2 分钟，不计入用眼时间
        now_ms = int(time.time() * 1000)
        slot = int(now_ms // 1000 // SLICE_SECONDS)
        cutoff = slot - 360

        dev_id = self.state["deviceId"]
        devs = self.state.setdefault("devices", {})
        entry = devs.get(dev_id, {"name": self.state["deviceName"], "lastSeen": now_ms, "slices": []})
        entry["name"] = self.state["deviceName"]
        entry["lastSeen"] = now_ms
        slices = set(s for s in entry.get("slices", []) if isinstance(s, int) and s >= cutoff)
        slices.add(slot)
        entry["slices"] = sorted(slices)
        devs[dev_id] = entry
        self.save_state()

    def compute_deduplicated_usage(self):
        now_ms = int(time.time() * 1000)
        reset_slot = int(self.state.get("lastResetAt", 0) // 1000 // SLICE_SECONDS)
        natural_min = int(self.state["config"].get("naturalRestMinutes", 5))
        natural_gap = max(2, int((natural_min * 60) // SLICE_SECONDS))
        cur_slot = int(now_ms // 1000 // SLICE_SECONDS)

        union_map = {}
        dev_names = {}
        for did, dobj in self.state.get("devices", {}).items():
            if not isinstance(dobj, dict):
                continue
            dev_names[did] = dobj.get("name", "设备")
            for s in dobj.get("slices", []):
                if isinstance(s, int) and s >= reset_slot:
                    union_map.setdefault(s, []).append(did)

        sorted_slots = sorted(union_map.keys())
        if not sorted_slots:
            return 0, []

        if cur_slot - sorted_slots[-1] >= natural_gap:
            self.state["lastResetAt"] = now_ms
            self.save_state()
            return 0, []

        start_idx = 0
        for i in range(len(sorted_slots) - 1, 0, -1):
            if sorted_slots[i] - sorted_slots[i - 1] >= natural_gap:
                start_idx = i
                break

        active_slots = sorted_slots[start_idx:]
        counts = {}
        for s in active_slots:
            for did in union_map.get(s, []):
                counts[did] = counts.get(did, 0) + 1

        breakdown = [
            f"{dev_names.get(did, '设备')} {(cnt * SLICE_SECONDS) // 60}分"
            for did, cnt in counts.items()
        ]
        return len(active_slots) * SLICE_SECONDS, breakdown

    def build_ui(self):
        # 标题区
        header = tk.Frame(self.root, bg="#EAF6F2", pady=14)
        header.pack(fill="x", padx=20)
        tk.Label(
            header, text="澄眸 · 跨端护眼守护", font=("PingFang SC", 18, "bold"), bg="#EAF6F2", fg="#1B332E"
        ).pack(anchor="w")
        self.status_lbl = tk.Label(
            header, text="正在监测本机亮屏与键鼠活跃状态", font=("PingFang SC", 11), bg="#EAF6F2", fg="#54726B"
        )
        self.status_lbl.pack(anchor="w", pady=(2, 0))

        # 计时大卡片
        card1 = tk.Frame(self.root, bg="#FFFFFF", bd=0, highlightthickness=1, highlightbackground="#D5EBE4", padx=18, pady=16)
        card1.pack(fill="x", padx=18, pady=(0, 12))

        self.remain_lbl = tk.Label(
            card1, text="30:00", font=("Helvetica", 38, "bold"), bg="#FFFFFF", fg="#2F9E84"
        )
        self.remain_lbl.pack()

        self.summary_lbl = tk.Label(
            card1, text="已累计 00:00 / 阈值 30 分钟", font=("PingFang SC", 12), bg="#FFFFFF", fg="#54726B"
        )
        self.summary_lbl.pack(pady=(2, 8))

        self.breakdown_lbl = tk.Label(
            card1, text="各端明细：本机 0分", font=("PingFang SC", 11), bg="#F2F9F6", fg="#2F9E84", padx=10, pady=4
        )
        self.breakdown_lbl.pack(pady=(0, 12))

        btn_row = tk.Frame(card1, bg="#FFFFFF")
        btn_row.pack(fill="x")
        tk.Button(
            btn_row, text="立即黑屏远眺", command=self.start_force_break,
            bg="#2F9E84", fg="#FFFFFF", relief="flat", padx=12, pady=6
        ).pack(side="left", expand=True, fill="x", padx=(0, 6))
        tk.Button(
            btn_row, text="清零本轮计时", command=self.reset_cycle,
            bg="#E8F4F0", fg="#1B332E", relief="flat", padx=12, pady=6
        ).pack(side="left", expand=True, fill="x", padx=(6, 0))

        # 参数与同步设置卡片
        card2 = tk.Frame(self.root, bg="#FFFFFF", bd=0, highlightthickness=1, highlightbackground="#D5EBE4", padx=18, pady=14)
        card2.pack(fill="x", padx=18, pady=(0, 12))

        row1 = tk.Frame(card2, bg="#FFFFFF")
        row1.pack(fill="x", pady=4)
        tk.Label(row1, text="用眼阈值(分钟):", bg="#FFFFFF", fg="#1B332E", font=("PingFang SC", 12)).pack(side="left")
        self.work_var = tk.StringVar(value=str(self.state["config"].get("workLimitMinutes", 30)))
        tk.Entry(row1, textvariable=self.work_var, width=6, justify="center").pack(side="right")

        row2 = tk.Frame(card2, bg="#FFFFFF")
        row2.pack(fill="x", pady=4)
        tk.Label(row2, text="强制黑屏(秒数):", bg="#FFFFFF", fg="#1B332E", font=("PingFang SC", 12)).pack(side="left")
        self.break_var = tk.StringVar(value=str(self.state["config"].get("breakDurationSeconds", 60)))
        tk.Entry(row2, textvariable=self.break_var, width=6, justify="center").pack(side="right")

        row3 = tk.Frame(card2, bg="#FFFFFF")
        row3.pack(fill="x", pady=4)
        tk.Label(row3, text="配对码 / Token:", bg="#FFFFFF", fg="#1B332E", font=("PingFang SC", 12)).pack(side="left")
        self.pair_var = tk.StringVar(value="")
        tk.Entry(row3, textvariable=self.pair_var, width=22).pack(side="right")

        btn_row2 = tk.Frame(card2, bg="#FFFFFF", pady=8)
        btn_row2.pack(fill="x")
        tk.Button(
            btn_row2, text="保存参数并同步云端", command=self.save_and_sync_clicked,
            bg="#3B8CC4", fg="#FFFFFF", relief="flat", pady=6
        ).pack(fill="x")

    def save_and_sync_clicked(self):
        try:
            w_min = max(1, min(240, int(self.work_var.get().strip())))
            b_sec = max(5, min(600, int(self.break_var.get().strip())))
            self.state["config"]["workLimitMinutes"] = w_min
            self.state["config"]["breakDurationSeconds"] = b_sec
            self.state["config"]["updatedAt"] = int(time.time() * 1000)
        except Exception:
            pass

        pair_raw = self.pair_var.get().strip()
        if pair_raw.startswith(("CM1-", "TT1-", "SL1-")):
            try:
                decoded = base64.b64decode(pair_raw[4:]).decode("utf-8")
                obj = json.loads(urllib.parse.unquote(decoded))
                self.state["provider"] = obj.get("p") or ("gitee" if obj.get("m") == "gitee" else "gitee")
                self.state["token"] = obj.get("t", "")
                self.state["gistId"] = obj.get("g", "")
            except Exception:
                pass

        self.save_state()
        self.refresh_ui()
        threading.Thread(target=self.sync_cloud, args=(True,), daemon=True).start()

    def refresh_ui(self):
        used_sec, breakdown = self.compute_deduplicated_usage()
        limit_min = int(self.state["config"].get("workLimitMinutes", 30))
        limit_sec = max(60, limit_min * 60)
        remain_sec = max(0, limit_sec - used_sec)

        rm, rs = divmod(remain_sec, 60)
        um, us = divmod(used_sec, 60)
        self.remain_lbl.config(text=f"{rm:02d}:{rs:02d}")
        self.summary_lbl.config(text=f"已累计 {um:02d}:{us:02d} / 阈值 {limit_min} 分钟")
        self.breakdown_lbl.config(text="各端明细：" + (" + ".join(breakdown) if breakdown else "刚刚开始新周期"))

        now_ms = int(time.time() * 1000)
        if self.is_break_active and (used_sec < limit_sec or now_ms < self.state.get("snoozeUntil", 0)):
            self.close_blackout_windows()
        elif not self.is_break_active and used_sec >= limit_sec and now_ms >= self.state.get("snoozeUntil", 0):
            self.start_force_break()

    def start_force_break(self):
        if self.is_break_active:
            return
        self.is_break_active = True
        self.break_remaining = max(5, int(self.state["config"].get("breakDurationSeconds", 60)))
        self.skip_confirm_armed = False

        win = tk.Toplevel(self.root)
        win.configure(bg="#050807")
        sw = max(1920, win.winfo_screenwidth())
        sh = max(1080, win.winfo_screenheight())
        win.geometry(f"{sw}x{sh}+0+0")
        win.overrideredirect(True)
        win.attributes("-topmost", True)
        win.lift()
        win.focus_force()

        center = tk.Frame(win, bg="#050807")
        center.place(relx=0.5, rely=0.5, anchor="center")

        self.overlay_timer_lbl = tk.Label(
            center, text=f"{self.break_remaining}s", font=("Helvetica", 54, "bold"), bg="#050807", fg="#7CE0C6"
        )
        self.overlay_timer_lbl.pack(pady=(0, 16))

        tk.Label(
            center, text="澄眸 · 请看向 6 米外远处", font=("PingFang SC", 24, "bold"), bg="#050807", fg="#E8F5F1"
        ).pack(pady=(0, 10))

        tk.Label(
            center,
            text="多端已累计观看屏幕达标，请移开视线放松睫状肌，倒计时结束后自动恢复。",
            font=("PingFang SC", 14), bg="#050807", fg="#84A59D"
        ).pack(pady=(0, 32))

        btn_box = tk.Frame(center, bg="#050807")
        btn_box.pack()
        tk.Button(
            btn_box, text="延后 5 分钟", command=self.snooze_break,
            bg="#1A2E29", fg="#B8D4CD", relief="flat", padx=20, pady=10
        ).pack(side="left", padx=10)

        def on_skip_click():
            if not self.skip_confirm_armed:
                self.skip_confirm_armed = True
                skip_btn.config(text="再点一次确认跳过")
            else:
                self.reset_cycle()

        skip_btn = tk.Button(
            btn_box, text="跳过本次", command=on_skip_click, bg="#261C1C", fg="#E0A0A0", relief="flat", padx=20, pady=10
        )
        skip_btn.pack(side="left", padx=10)

        self.blackout_windows.append(win)
        self.tick_break_countdown()

    def tick_break_countdown(self):
        if not self.is_break_active:
            return
        if self.break_remaining <= 0:
            self.reset_cycle()
            return
        if hasattr(self, "overlay_timer_lbl") and self.overlay_timer_lbl.winfo_exists():
            self.overlay_timer_lbl.config(text=f"{self.break_remaining}s")
        self.break_remaining -= 1
        self.root.after(1000, self.tick_break_countdown)

    def close_blackout_windows(self):
        self.is_break_active = False
        for w in self.blackout_windows:
            try:
                w.destroy()
            except Exception:
                pass
        self.blackout_windows.clear()

    def snooze_break(self):
        self.close_blackout_windows()
        s_min = int(self.state["config"].get("snoozeMinutes", 5))
        self.state["snoozeUntil"] = int(time.time() * 1000) + s_min * 60 * 1000
        self.save_state()
        self.refresh_ui()
        threading.Thread(target=self.sync_cloud, args=(False,), daemon=True).start()

    def reset_cycle(self):
        self.close_blackout_windows()
        self.state["lastResetAt"] = int(time.time() * 1000)
        self.state["snoozeUntil"] = 0
        self.save_state()
        self.refresh_ui()
        threading.Thread(target=self.sync_cloud, args=(False,), daemon=True).start()

    def sync_cloud(self, notify=False):
        token = (self.state.get("token") or "").strip()
        gist_id = (self.state.get("gistId") or "").strip()
        if not token or not gist_id:
            return
        is_gitee = self.state.get("provider") == "gitee"
        try:
            get_url = (
                f"https://gitee.com/api/v5/gists/{gist_id}?access_token={urllib.parse.quote(token)}"
                if is_gitee
                else f"https://api.github.com/gists/{gist_id}"
            )
            req = urllib.request.Request(get_url, headers={"Accept": "application/json"})
            if not is_gitee:
                req.add_header("Authorization", f"Bearer {token}")
            with urllib.request.urlopen(req, timeout=8) as resp:
                gist_obj = json.loads(resp.read().decode("utf-8"))
                files = gist_obj.get("files") or {}
                if GIST_FILENAME in files and files[GIST_FILENAME].get("content"):
                    remote = json.loads(files[GIST_FILENAME]["content"])
                    self.merge_remote(remote)

            payload = {
                "schemaVersion": 1,
                "updatedAt": int(time.time() * 1000),
                "config": self.state["config"],
                "lastResetAt": self.state["lastResetAt"],
                "snoozeUntil": self.state["snoozeUntil"],
                "devices": self.state["devices"],
            }
            patch_url = (
                f"https://gitee.com/api/v5/gists/{gist_id}"
                if is_gitee
                else f"https://api.github.com/gists/{gist_id}"
            )
            body = {"files": {GIST_FILENAME: {"content": json.dumps(payload, ensure_ascii=False)}}}
            if is_gitee:
                body["access_token"] = token
            p_req = urllib.request.Request(
                patch_url,
                data=json.dumps(body).encode("utf-8"),
                method="PATCH",
                headers={"Content-Type": "application/json;charset=UTF-8"},
            )
            if not is_gitee:
                p_req.add_header("Authorization", f"Bearer {token}")
            with urllib.request.urlopen(p_req, timeout=8):
                pass
            self.last_sync_ts = time.time()
            self.save_state()
            self.root.after(0, self.refresh_ui)
            if notify:
                self.root.after(0, lambda: self.status_lbl.config(text="已成功与云端 Gist 同步多端用眼账本"))
        except Exception as e:
            if notify:
                self.root.after(0, lambda: self.status_lbl.config(text=f"同步异常: {e}"))

    def merge_remote(self, remote: dict):
        if not isinstance(remote, dict):
            return
        if int(remote.get("lastResetAt", 0)) > int(self.state.get("lastResetAt", 0)):
            self.state["lastResetAt"] = int(remote["lastResetAt"])
        if int(remote.get("snoozeUntil", 0)) > int(self.state.get("snoozeUntil", 0)):
            self.state["snoozeUntil"] = int(remote["snoozeUntil"])
        rcfg = remote.get("config") or {}
        if int(rcfg.get("updatedAt", 0)) > int(self.state["config"].get("updatedAt", 0)):
            self.state["config"].update(rcfg)

        cutoff = int(time.time() // SLICE_SECONDS) - 360
        for did, rd in (remote.get("devices") or {}).items():
            if not isinstance(rd, dict):
                continue
            ld = self.state["devices"].get(did, {"name": rd.get("name", "设备"), "lastSeen": 0, "slices": []})
            merged_slices = set(
                s for s in (ld.get("slices", []) + rd.get("slices", [])) if isinstance(s, int) and s >= cutoff
            )
            self.state["devices"][did] = {
                "name": rd.get("name") or ld.get("name", "设备"),
                "lastSeen": max(int(ld.get("lastSeen", 0)), int(rd.get("lastSeen", 0))),
                "slices": sorted(merged_slices),
            }

    def schedule_tick(self):
        if not self.is_break_active:
            self.record_local_slice()
        self.refresh_ui()
        sync_gap = 20 if self.is_break_active else 45
        if self.state.get("token") and self.state.get("gistId") and (time.time() - self.last_sync_ts >= sync_gap):
            threading.Thread(target=self.sync_cloud, args=(False,), daemon=True).start()
        self.root.after(15000, self.schedule_tick)


if __name__ == "__main__":
    root = tk.Tk()
    app = ChengMouDesktopApp(root)
    root.mainloop()
