"""Simple window for Playback Maker: make playbacks from YouTube links, browse and transpose them."""

import io
import logging
import os
import queue
import subprocess
import sys
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, scrolledtext, ttk

import playback


class QueueWriter(io.TextIOBase):
    """File-like object that forwards text to the GUI log queue.

    A windowed app has no console (sys.stdout/stderr are None), and libraries such
    as tqdm write progress bars there, so both are redirected here.
    """

    def __init__(self, q):
        self.q = q

    def write(self, text):
        # tqdm redraws its bar with "\r"; keep only the latest state of the line.
        text = text.replace("\r", "\n")
        for line in text.splitlines():
            if line.strip():
                self.q.put(("log", line.rstrip()))
        return len(text)

    def flush(self):
        pass

    def isatty(self):
        return False


class QueueHandler(logging.Handler):
    def __init__(self, q):
        super().__init__()
        self.q = q

    def emit(self, record):
        self.q.put(("log", "      " + record.getMessage()))


def default_output_dir():
    music = Path.home() / "Music"
    return (music if music.is_dir() else Path.home()) / "Playback Maker"


def open_folder(path):
    if os.name == "nt":
        os.startfile(path)
    elif sys.platform == "darwin":
        subprocess.Popen(["open", path])
    else:
        subprocess.Popen(["xdg-open", path])


AUDIO_EXTENSIONS = {".mp3", ".flac", ".wav", ".m4a", ".ogg", ".opus", ".aac"}


def key_text(semitones):
    return "original" if semitones == 0 else f"{semitones:+d}"


class App:
    def __init__(self, root):
        self.root = root
        self.q = queue.Queue()
        self.running = False
        self.library_files = []

        root.title("Playback Maker")
        root.minsize(600, 520)
        outer = ttk.Frame(root, padding=12)
        outer.pack(fill="both", expand=True)
        outer.columnconfigure(0, weight=1)
        outer.rowconfigure(2, weight=1)

        self.tabs = ttk.Notebook(outer)
        self.tabs.grid(row=0, column=0, sticky="nsew")
        make = ttk.Frame(self.tabs, padding=8)
        library = ttk.Frame(self.tabs, padding=8)
        self.tabs.add(make, text="Make")
        self.tabs.add(library, text="Library")
        self.tabs.bind("<<NotebookTabChanged>>", lambda _e: self.refresh_library())
        self.build_make_tab(make)
        self.build_library_tab(library)

        self.progress = ttk.Progressbar(outer, mode="indeterminate")
        self.progress.grid(row=1, column=0, sticky="ew", pady=(8, 4))
        self.log = scrolledtext.ScrolledText(outer, height=10, state="disabled", wrap="word")
        self.log.grid(row=2, column=0, sticky="nsew")

        self.write_log("Paste a YouTube link and click \"Make playback\".")
        self.write_log("The first run downloads the separation model (one time only, ~600 MB).")
        root.after(100, self.poll)

    def build_make_tab(self, frm):
        frm.columnconfigure(1, weight=1)
        ttk.Label(frm, text="YouTube link:").grid(row=0, column=0, sticky="w")
        self.url = tk.StringVar()
        url_entry = ttk.Entry(frm, textvariable=self.url)
        url_entry.grid(row=0, column=1, columnspan=2, sticky="ew", pady=4)
        url_entry.focus()
        url_entry.bind("<Return>", lambda _e: self.start())

        ttk.Label(frm, text="Quality:").grid(row=1, column=0, sticky="w")
        self.quality = tk.StringVar(value="balanced")
        ttk.Combobox(frm, textvariable=self.quality, values=list(playback.PRESETS),
                     state="readonly", width=12).grid(row=1, column=1, sticky="w", pady=4)

        ttk.Label(frm, text="Format:").grid(row=2, column=0, sticky="w")
        self.fmt = tk.StringVar(value="mp3")
        ttk.Combobox(frm, textvariable=self.fmt, values=["mp3", "flac", "wav"],
                     state="readonly", width=12).grid(row=2, column=1, sticky="w", pady=4)

        self.keep_vocals = tk.BooleanVar()
        ttk.Checkbutton(frm, text="Also save the vocals track", variable=self.keep_vocals).grid(
            row=3, column=1, sticky="w", pady=4)

        ttk.Label(frm, text="Key:").grid(row=4, column=0, sticky="w")
        key_row = ttk.Frame(frm)
        key_row.grid(row=4, column=1, sticky="w", pady=4)
        self.transpose = tk.IntVar(value=0)
        self.key_spinbox(key_row, self.transpose).pack(side="left")
        ttk.Label(key_row, text="semitones (0 = original key)").pack(side="left", padx=6)
        self.keep_original = tk.BooleanVar(value=True)
        ttk.Checkbutton(frm, text="Also save the original key (when transposing)",
                        variable=self.keep_original).grid(row=5, column=1, sticky="w", pady=4)

        ttk.Label(frm, text="Save to:").grid(row=6, column=0, sticky="w")
        self.out_dir = tk.StringVar(value=str(default_output_dir()))
        ttk.Entry(frm, textvariable=self.out_dir).grid(row=6, column=1, sticky="ew", pady=4)
        ttk.Button(frm, text="Browse...", command=self.browse).grid(row=6, column=2, padx=(6, 0))

        buttons = ttk.Frame(frm)
        buttons.grid(row=7, column=0, columnspan=3, sticky="w", pady=(8, 0))
        self.go = ttk.Button(buttons, text="Make playback", command=self.start)
        self.go.pack(side="left")
        ttk.Button(buttons, text="Open folder", command=self.open_output).pack(side="left", padx=6)

    def build_library_tab(self, frm):
        frm.columnconfigure(0, weight=1)
        frm.rowconfigure(0, weight=1)
        self.listbox = tk.Listbox(frm, height=10, activestyle="dotbox", exportselection=False)
        self.listbox.grid(row=0, column=0, sticky="nsew")
        scroll = ttk.Scrollbar(frm, orient="vertical", command=self.listbox.yview)
        scroll.grid(row=0, column=1, sticky="ns")
        self.listbox.configure(yscrollcommand=scroll.set)
        self.listbox.bind("<<ListboxSelect>>", lambda _e: self.on_library_select())
        self.listbox.bind("<Double-Button-1>", lambda _e: self.play_selected())

        buttons = ttk.Frame(frm)
        buttons.grid(row=1, column=0, columnspan=2, sticky="w", pady=(8, 4))
        ttk.Button(buttons, text="Play", command=self.play_selected).pack(side="left")
        ttk.Button(buttons, text="Refresh", command=self.refresh_library).pack(side="left", padx=6)
        ttk.Button(buttons, text="Open folder", command=self.open_output).pack(side="left")

        key_row = ttk.Frame(frm)
        key_row.grid(row=2, column=0, columnspan=2, sticky="w")
        ttk.Label(key_row, text="Key:").pack(side="left")
        self.library_key = tk.IntVar(value=0)
        self.key_spinbox(key_row, self.library_key).pack(side="left", padx=6)
        ttk.Label(key_row, text="semitones from the original").pack(side="left")
        self.transpose_button = ttk.Button(key_row, text="Save in this key", command=self.start_transpose)
        self.transpose_button.pack(side="left", padx=(12, 0))
        ttk.Label(frm, text="Shows the files in the \"Save to\" folder of the Make tab.",
                  foreground="gray").grid(row=3, column=0, columnspan=2, sticky="w", pady=(6, 0))

    def key_spinbox(self, parent, var):
        lo, hi = playback.TRANSPOSE_RANGE.start, playback.TRANSPOSE_RANGE.stop - 1
        return ttk.Spinbox(parent, from_=lo, to=hi, increment=1, textvariable=var, width=4, state="readonly")

    def browse(self):
        path = filedialog.askdirectory(initialdir=self.out_dir.get() or str(Path.home()))
        if path:
            self.out_dir.set(path)

    def open_output(self):
        path = Path(self.out_dir.get())
        path.mkdir(parents=True, exist_ok=True)
        open_folder(str(path))

    def refresh_library(self):
        folder = Path(self.out_dir.get())
        files = [f for f in folder.iterdir() if f.suffix.lower() in AUDIO_EXTENSIONS] if folder.is_dir() else []
        files.sort(key=lambda f: f.stat().st_mtime, reverse=True)
        self.library_files = files
        self.listbox.delete(0, "end")
        for f in files:
            self.listbox.insert("end", f.name)
        if not files:
            self.listbox.insert("end", "(no playbacks yet)")

    def selected_file(self):
        sel = self.listbox.curselection()
        return self.library_files[sel[0]] if sel and sel[0] < len(self.library_files) else None

    def on_library_select(self):
        f = self.selected_file()
        if f:
            self.library_key.set(playback.split_key_suffix(f.stem)[1])

    def play_selected(self):
        f = self.selected_file()
        if f:
            open_folder(str(f))  # opens the file in the default player

    def write_log(self, line):
        self.log.configure(state="normal")
        self.log.insert("end", line + "\n")
        self.log.see("end")
        self.log.configure(state="disabled")

    def start(self):
        url = self.url.get().strip()
        if not url:
            messagebox.showwarning("Playback Maker", "Please paste a YouTube link first.")
            return
        args = (url, self.out_dir.get(), self.fmt.get(), self.quality.get(), None, self.keep_vocals.get(),
                self.transpose.get(), self.keep_original.get())
        self.run_job(playback.make_playback, args, "Playback saved to")

    def start_transpose(self):
        f = self.selected_file()
        if not f:
            messagebox.showwarning("Playback Maker", "Pick a file in the list first.")
            return
        current = playback.split_key_suffix(f.stem)[1]
        shift = self.library_key.get() - current
        if not shift:
            messagebox.showinfo("Playback Maker", f"This file is already in that key ({key_text(current)}).")
            return
        self.run_job(playback.transpose_file, (f, shift), "Saved")

    def run_job(self, func, args, done_text):
        if self.running:
            return
        self.running = True
        self.done_text = done_text
        self.go.configure(state="disabled")
        self.transpose_button.configure(state="disabled")
        self.progress.start(12)
        threading.Thread(target=self.work, args=(func, *args), daemon=True).start()

    def work(self, func, *args):
        try:
            dest = func(*args, log=lambda m: self.q.put(("log", m)))
            self.q.put(("done", dest))
        except BaseException as e:  # SystemExit from sys.exit() in the pipeline included
            self.q.put(("error", str(e) or e.__class__.__name__))

    def poll(self):
        try:
            while True:
                kind, value = self.q.get_nowait()
                if kind == "log":
                    self.write_log(value)
                else:
                    self.running = False
                    self.go.configure(state="normal")
                    self.transpose_button.configure(state="normal")
                    self.progress.stop()
                    self.refresh_library()
                    if kind == "done":
                        self.write_log("Done!\n")
                        messagebox.showinfo("Playback Maker", f"{self.done_text}:\n{value}")
                    else:
                        self.write_log(f"Error: {value}\n")
                        messagebox.showerror("Playback Maker", f"Something went wrong:\n{value}")
        except queue.Empty:
            pass
        self.root.after(100, self.poll)


def main():
    root = tk.Tk()
    app = App(root)

    writer = QueueWriter(app.q)
    sys.stdout = writer
    sys.stderr = writer
    handler = QueueHandler(app.q)
    for name in ("audio_separator", "yt_dlp"):
        logger = logging.getLogger(name)
        logger.addHandler(handler)
        logger.setLevel(logging.INFO)
        logger.propagate = False

    root.mainloop()


if __name__ == "__main__":
    main()
