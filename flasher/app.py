"""微联小车 Windows 烧录工具。Tk 只在主线程访问，设备操作使用单独线程。"""
import ctypes
import os
import queue
import sys
import threading
import tkinter as tk
from tkinter import filedialog, messagebox, ttk

# The windowed executable has no attached console. Libraries may probe its streams.
if sys.stdout is None:
    sys.stdout = open(os.devnull, "w", encoding="utf-8")
if sys.stderr is None:
    sys.stderr = open(os.devnull, "w", encoding="utf-8")

import device
from payload import ASSETS, REVISIONS, VERSION, load_images
from provision import make_partition, parse_header, read_partition, validate_config

PAPER, WHITE, INK, MUTED = "#f2f6f5", "#ffffff", "#112f2a", "#516b67"
GREEN, DARK, MINT, LINE = "#007c61", "#005c49", "#e0f5ed", "#d6e3df"
RED = "#bc4234"
MODES = {
    "full": ("完整烧录", "首次使用或从旧版迁移。写入固件和新配置，覆盖原程序。"),
    "config": ("仅改配置", "适用于已烧录本版通用固件的小车。只替换服务器 IP 和设备密钥。"),
    "upgrade": ("保留配置升级", "先校验板上已有配置，校验通过后更新固件，保留服务器 IP 和设备密钥。"),
}
BOARDS = {"自动识别板型": "auto", "慧勤智远 CB V3.2": "v3.2", "慧勤智远 CB V1.2": "v1.2"}


class App:
    def __init__(self, root, offline=False):
        self.root = root
        self.busy = False
        self.mode = "full"
        self.mail = queue.Queue()
        self.found = {}
        self.widgets = []
        self.host = tk.StringVar(root)
        self.key = tk.StringVar(root)
        self.port = tk.StringVar(root)
        self.board = tk.StringVar(root, next(iter(BOARDS)))
        self.window()
        self.draw()
        self.set_mode("full")
        self.root.protocol("WM_DELETE_WINDOW", self.close)
        if not offline:
            self.refresh()
            self.root.after(1600, self.poll_ports)
            self.root.after(70, self.poll_worker)

    def x(self, value):
        return round(self.scale * value)

    def font(self, px=15, bold=False, mono=False):
        return ("Consolas" if mono else "Microsoft YaHei UI", -self.x(px), "bold" if bold else "normal")

    def window(self):
        root = self.root
        root.title("微联小车  ·  ESP32-P4 固件烧录工具")
        root.iconbitmap(str(ASSETS / "app.ico"))
        root.configure(bg=PAPER)
        root.resizable(False, False)
        sw, sh = root.winfo_screenwidth(), root.winfo_screenheight()
        self.scale = min(max(1, root.winfo_fpixels("1i") / 96), (sh - 100) / 670, (sw - 36) / 700)
        width, height = self.x(700), self.x(670)
        root.geometry(f"{width}x{height}+{max(0, (sw-width)//2)}+{max(0, (sh-height-42)//2)}")
        self.c = tk.Canvas(root, bg=PAPER, borderwidth=0, highlightthickness=0)
        self.c.pack(fill="both", expand=True)
        style = ttk.Style(root)
        style.theme_use("clam")
        style.configure("Box.TCombobox", foreground=INK, arrowcolor=GREEN, arrowsize=self.x(16),
                        padding=self.x(7), bordercolor=LINE, lightcolor=LINE, darkcolor=LINE)
        style.map("Box.TCombobox", fieldbackground=[("disabled", PAPER), ("readonly", WHITE)],
                  background=[("disabled", PAPER), ("readonly", WHITE)],
                  foreground=[("disabled", MUTED), ("readonly", INK)],
                  selectbackground=[("readonly", WHITE)], selectforeground=[("readonly", INK)],
                  bordercolor=[("focus", GREEN)])
        root.option_add("*TCombobox*Listbox.font", self.font())

    def rectangle(self, x, y, w, h, color, radius=12, border=""):
        r = min(radius, h / 2, w / 2)
        points = [x+r,y, x+w-r,y, x+w,y, x+w,y+r, x+w,y+h-r, x+w,y+h,
                  x+w-r,y+h, x+r,y+h, x,y+h, x,y+h-r, x,y+r, x,y]
        return self.c.create_polygon(*map(self.x, points), fill=color, outline=border, smooth=True, splinesteps=24)

    def text(self, x, y, label, size=15, color=INK, bold=False, anchor="w", **kw):
        return self.c.create_text(self.x(x), self.x(y), text=label, font=self.font(size, bold),
                                  fill=color, anchor=anchor, **kw)

    def place(self, widget, x, y, w, h):
        widget.place(x=self.x(x), y=self.x(y), width=self.x(w), height=self.x(h))
        self.widgets.append(widget)
        return widget

    def button(self, x, y, w, h, label, action, bg=MINT, fg=DARK, size=14):
        btn = tk.Button(self.c, text=label, command=action, bg=bg, fg=fg,
                        activebackground=DARK if fg == WHITE else "#c7e9de",
                        activeforeground=fg, font=self.font(size, True), cursor="hand2",
                        bd=0, relief="flat", highlightthickness=0, disabledforeground="#849a96",
                        padx=0, pady=0, takefocus=True)
        btn.bind("<Return>", lambda _: btn.invoke())
        return self.place(btn, x, y, w, h)

    def entry(self, y, var, secret=False):
        field = tk.Entry(self.c, textvariable=var, show="●" if secret else "", fg=INK,
                         relief="flat", bd=0, font=self.font(16, mono=True), bg=WHITE,
                         selectbackground=GREEN, insertbackground=GREEN, disabledbackground=PAPER,
                         disabledforeground=MUTED, exportselection=False)
        field.bind("<Button-3>", lambda event: self.edit_menu(event, field))
        return self.place(field, 170, y, 393 if secret else 456, 30)

    def edit_menu(self, event, field):
        if field["state"] != "normal":
            return
        field.focus_set()
        menu = tk.Menu(self.root, tearoff=False)
        menu.add_command(label="粘贴", command=lambda: field.event_generate("<<Paste>>"))
        menu.add_command(label="全选", command=lambda: field.select_range(0, "end"))
        menu.add_command(label="清空", command=lambda: field.delete(0, "end"))
        menu.tk_popup(event.x_root, event.y_root)

    def draw(self):
        from PIL import Image, ImageTk
        with Image.open(ASSETS / "car.png") as icon:
            self.icon = ImageTk.PhotoImage(icon.resize((self.x(66), self.x(66)), Image.Resampling.LANCZOS))
        self.c.create_image(self.x(64), self.x(49), image=self.icon)
        self.text(114, 35, "微联小车", 25, INK, True)
        self.text(115, 66, "ESP32-P4 固件烧录工具", 15, MUTED)
        self.text(664, 49, "v" + VERSION, 14, MUTED, anchor="e")
        self.rectangle(24, 98, 652, 210, WHITE, 17)
        self.text(48, 127, "连接开发板", 18, INK, True)
        self.text(650, 127, "使用数据线连接板上的 COM 接口", 13, MUTED, anchor="e")
        self.port_box = self.place(ttk.Combobox(self.c, textvariable=self.port, state="readonly",
                                               style="Box.TCombobox", font=self.font(14)), 48, 152, 307, 41)
        self.port_box.bind("<<ComboboxSelected>>", self.port_selected)
        self.refresh_button = self.button(363, 152, 65, 41, "刷新", self.refresh)
        self.board_box = self.place(ttk.Combobox(self.c, textvariable=self.board, values=list(BOARDS),
                                                state="readonly", style="Box.TCombobox", font=self.font(14)),
                                    444, 152, 207, 41)
        self.mode_buttons = {}
        self.rectangle(48, 210, 603, 44, PAPER, 9)
        for i, (name, (title, _)) in enumerate(MODES.items()):
            self.mode_buttons[name] = self.button(51 + 199*i, 213, 198, 38, title,
                                                  lambda selected=name: self.set_mode(selected), PAPER, MUTED)
        self.mode_tip = self.text(49, 278, "", 14, MUTED)
        self.rectangle(24, 322, 652, 204, WHITE, 17)
        self.text(48, 354, "服务器配置", 18, INK, True)
        self.import_button = self.button(501, 337, 150, 34, "导入配置文件", self.import_file)
        self.text(49, 400, "服务器 IP", 15, INK, True)
        self.text(49, 453, "设备密钥", 15, INK, True)
        self.field_boxes = [self.rectangle(156, y, 495, 42, WHITE, 7, LINE) for y in (379, 432)]
        self.ip_field = self.entry(385, self.host)
        self.key_field = self.entry(438, self.key, True)
        self.toggle_button = self.button(574, 437, 69, 32, "显示", self.toggle_key, WHITE, GREEN)
        self.config_tip = self.text(49, 499, "", 13, MUTED)
        self.key_count = self.text(650, 499, "0 / 64", 13, MUTED, anchor="e")
        self.key.trace_add("write", self.count_key)
        self.state_label = self.text(30, 562, "", 15, INK, True, width=self.x(574))
        self.percent = self.text(669, 562, "0%", 15, GREEN, True, anchor="e")
        self.rectangle(29, 587, 640, 7, "#d8e5e1", 4)
        self.bar = None
        self.text(30, 629, "烧录会重启开发板，请先停车并保持供电。", 14, MUTED)
        self.start_button = self.button(448, 607, 221, 45, "一键烧录", self.start, GREEN, WHITE, 17)

    def count_key(self, *_):
        length = len(self.key.get().strip())
        color = RED if length > 64 else GREEN if length == 64 else MUTED
        self.c.itemconfigure(self.key_count, text="" if self.mode == "upgrade" else f"{length} / 64", fill=color)

    def status(self, percent, message, color=INK):
        self.c.itemconfigure(self.state_label, text=message, fill=color)
        self.c.itemconfigure(self.percent, text=f"{percent}%" if percent >= 0 else "", fill=RED if percent < 0 else GREEN)
        if self.bar:
            self.c.delete(self.bar)
        if percent > 0:
            self.bar = self.rectangle(29, 587, 640 * percent / 100, 7, GREEN, 4)

    def idle(self):
        if self.port.get() in self.found:
            self.status(0, "串口已选择，点击烧录后将检查芯片和板型。")
        else:
            self.status(0, "请连接开发板并选择 COM 串口。", MUTED)

    def port_selected(self, event):
        self.port_box.selection_clear()
        self.idle()

    def refresh(self):
        if self.busy:
            return
        try:
            items = {f"{port}  ·  {desc.split(' (COM')[0][:26]}": port for port, desc in device.ports()}
        except Exception:
            items = {}
        if items != self.found or not self.port.get():
            only_on_start = not self.found
            self.found = items
            self.port_box["values"] = list(items)
            if self.port.get() not in items:
                self.port.set(next(iter(items)) if only_on_start and len(items) == 1 else
                              ("请选择 COM 串口" if items else "未检测到串口"))
            if self.c.itemcget(self.percent, "text") != "100%":
                self.idle()

    def poll_ports(self):
        self.refresh()
        self.root.after(1600, self.poll_ports)

    def set_mode(self, mode):
        if self.busy:
            return
        self.mode = mode
        for name, btn in self.mode_buttons.items():
            selected = name == mode
            btn.configure(bg=GREEN if selected else PAPER, fg=WHITE if selected else MUTED,
                          activebackground=DARK if selected else MINT, activeforeground=WHITE if selected else DARK)
        self.c.itemconfigure(self.mode_tip, text=MODES[mode][1])
        keep = mode == "upgrade"
        for item in self.field_boxes:
            self.c.itemconfigure(item, fill=PAPER if keep else WHITE)
        self.c.itemconfigure(self.config_tip, text=(
            "保留板上原配置，本次不会写入以上两个字段。" if keep else
            "填写公网 IPv4 和设备密钥，或导入服务器生成的 config.local.h。"))
        self.count_key()
        for widget in (self.ip_field, self.key_field, self.import_button, self.toggle_button):
            widget.configure(state="disabled" if keep else "normal")
        self.key_field.configure(show="●")
        self.toggle_button.configure(text="显示", bg=PAPER if keep else WHITE)
        self.start_button.configure(text={"config": "写入配置", "upgrade": "升级固件"}.get(mode, "一键烧录"))
        self.idle()

    def toggle_key(self):
        hidden = bool(self.key_field["show"])
        self.key_field.configure(show="" if hidden else "●")
        self.toggle_button.configure(text="隐藏" if hidden else "显示")

    def import_file(self):
        path = filedialog.askopenfilename(parent=self.root, title="选择服务器生成的 config.local.h",
                                          filetypes=[("小车配置", "*.h"), ("所有文件", "*.*")])
        if not path:
            return
        try:
            with open(path, "rb") as file:
                data = file.read(16385)
            if len(data) > 16384:
                raise ValueError("配置文件过大，请选择服务器生成的 config.local.h。")
            host, key = parse_header(data.decode("utf-8"))
        except (UnicodeError, OSError):
            self.status(-1, "无法读取配置，请选择服务器生成的 config.local.h。", RED)
            return
        except ValueError as error:
            self.status(-1, str(error), RED)
            return
        self.host.set(host)
        self.key_field.configure(show="●")
        self.toggle_button.configure(text="显示")
        self.key.set(key)
        self.status(0, "配置已导入，请核对服务器 IP 和串口。", GREEN)

    def start(self):
        if self.busy:
            return
        port = self.found.get(self.port.get())
        if not port:
            self.status(-1, "请先连接开发板，再选择正确的 COM 串口。", RED)
            return
        try:
            config = None if self.mode == "upgrade" else validate_config(self.host.get().strip(), self.key.get().strip())
        except ValueError as error:
            self.status(-1, str(error), RED)
            return
        board = BOARDS[self.board.get()]
        self.key_field.configure(show="●")
        self.toggle_button.configure(text="显示")
        self.busy = True
        for widget in self.widgets:
            widget.configure(state="disabled")
        self.start_button.configure(text="烧录中…", disabledforeground=WHITE)
        self.status(1, "正在准备烧录")
        threading.Thread(target=self.worker, args=(port, board, self.mode, config), daemon=False).start()

    def worker(self, port, board, mode, config):
        def emit(percent, message):
            self.mail.put((percent, message))
        try:
            device.flash(port, board, mode, config, emit)
        except device.FlashError as error:
            emit(-1, str(error))
        except Exception:
            emit(-1, "烧录工具遇到异常，请重新打开后重试。")

    def poll_worker(self):
        while not self.mail.empty():
            percent, message = self.mail.get_nowait()
            if percent in (-1, 100):
                self.busy = False
                for widget in self.widgets:
                    widget.configure(state="readonly" if isinstance(widget, ttk.Combobox) else "normal")
                self.set_mode(self.mode)
            self.status(percent, message, RED if percent < 0 else GREEN if percent == 100 else INK)
        self.root.after(70, self.poll_worker)

    def close(self):
        if self.busy:
            messagebox.showinfo("正在烧录", "请保持供电，等待烧录和校验完成后再退出。", parent=self.root)
            return
        self.key.set("")
        self.root.destroy()


def self_test(root):
    # Exercise the exact frozen imports and hardware resources without opening a serial port.
    from esptool.loader import StubFlasher
    from esptool.targets.esp32p4 import ESP32P4ROM
    from types import SimpleNamespace
    for board, (minimum, _) in REVISIONS.items():
        load_images(board)
        target = SimpleNamespace(STUB_CLASS=ESP32P4ROM.STUB_CLASS, CHIP_NAME="ESP32-P4",
                                 get_chip_revision=lambda: minimum)
        if not StubFlasher(target).text:
            raise ValueError("烧录桩加载失败")
    app = App(root, offline=True)
    app.host.set("1.1.1.1")
    app.key.set("a" * 64)
    for mode in MODES:
        app.set_mode(mode)
    if app.key_field["state"] != "disabled":
        raise ValueError("升级状态异常")
    config = (app.host.get(), app.key.get())
    if read_partition(make_partition(*config)) != config:
        raise ValueError("配置校验失败")
    root.update_idletasks()
    app.close()


if __name__ == "__main__":
    testing = sys.argv[1:] == ["--self-test"]
    try:
        if os.name == "nt":
            ctypes.windll.user32.SetProcessDPIAware()
        root = tk.Tk()
        root.withdraw()
        if testing:
            self_test(root)
        else:
            app = App(root)
            root.deiconify()
            root.mainloop()
    except Exception:
        if not getattr(sys, "frozen", False):
            raise
        if not testing:
            ctypes.windll.user32.MessageBoxW(0, "烧录工具初始化失败，请重新下载完整的 EXE。", "微联小车", 16)
        sys.exit(1)
