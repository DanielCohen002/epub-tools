"""
updater: the version number, the "check GitHub for a newer release" logic and the small start window (Select files / Update)
shared by epub-to-txt and epub2neg. Same approach as the other apps: download the new exe, swap it in, relaunch.
"""
import json
import os
import subprocess
import sys
import threading
import urllib.request

VERSION = "1.2.1"
REPO = "DanielCohen002/epub-tools"


def _version(tag):
    return tuple(int(x) for x in tag.lstrip("v").split(".") if x.isdigit())


def check_update(asset):
    """Return (tag, download_url) if a newer release with this exe exists, else None."""
    req = urllib.request.Request(f"https://api.github.com/repos/{REPO}/releases/latest", headers={"User-Agent": "epub-tools"})
    with urllib.request.urlopen(req, timeout=10) as r:
        data = json.load(r)
    if _version(data["tag_name"]) <= _version(VERSION):
        return None
    for a in data.get("assets", []):
        if a["name"] == asset:
            return data["tag_name"], a["browser_download_url"]
    return None


def install_update(url):
    """Download the new exe and swap it in (a running exe can be renamed but not overwritten)."""
    exe = sys.executable
    new, old = exe + ".new", exe + ".old"
    urllib.request.urlretrieve(url, new)
    if os.path.exists(old):
        os.remove(old)
    os.replace(exe, old)
    os.replace(new, exe)


def cleanup_old():
    """Remove the previous exe left behind by an update."""
    if getattr(sys, "frozen", False):
        try:
            os.remove(sys.executable + ".old")
        except OSError:
            pass


def update_now(asset, log=print):
    """Command-line update (--update). Returns True when a new version was installed."""
    log(f"Checking for updates (v{VERSION})...")
    try:
        found = check_update(asset)
        if not found:
            log(f"You're up to date (v{VERSION}).")
        elif not getattr(sys, "frozen", False):
            log(f"{found[0]} is available. Download it from https://github.com/{REPO}/releases/latest")
        else:
            log(f"Downloading {found[0]}...")
            install_update(found[1])
            log(f"Updated to {found[0]}. Run the program again to use it.")
            return True
    except Exception as e:  # noqa: BLE001
        log(f"Update failed: {e}")
    return False


def start_window(app, asset, prompt, filetypes):
    """Window shown when the exe is opened without files. Returns the picked file paths ([] if closed without picking)."""
    import tkinter as tk
    from tkinter import filedialog, ttk
    picked = []
    root = tk.Tk()
    root.title(app)
    root.resizable(False, False)
    outer = ttk.Frame(root, padding=16)
    outer.pack()
    ttk.Label(outer, text=app, font=("Segoe UI", 14, "bold")).pack(anchor="w")
    ttk.Label(outer, text="You can also drag files onto the exe.", foreground="#777").pack(anchor="w", pady=(0, 10))
    status = tk.StringVar()

    def pick():
        files = filedialog.askopenfilenames(parent=root, title=prompt, filetypes=filetypes)
        if files:
            picked.extend(files)
            root.destroy()

    def update():
        status.set(f"Checking for updates (v{VERSION})...")

        def work():
            try:
                found = check_update(asset)
                if not found:
                    msg = f"You're up to date (v{VERSION})."
                elif not getattr(sys, "frozen", False):
                    msg = f"{found[0]} is available. Download it from the GitHub releases page."
                else:
                    root.after(0, lambda: status.set(f"Downloading {found[0]}..."))
                    install_update(found[1])
                    subprocess.Popen([sys.executable], env={**os.environ, "PYINSTALLER_RESET_ENVIRONMENT": "1"})
                    root.after(0, root.destroy)
                    return
            except Exception as e:  # noqa: BLE001
                msg = f"Update failed: {e}"
            root.after(0, lambda: status.set(msg))

        threading.Thread(target=work, daemon=True).start()

    bar = ttk.Frame(outer)
    bar.pack(fill="x")
    ttk.Button(bar, text="Select files...", command=pick).pack(side="left", padx=(0, 8))
    ttk.Button(bar, text="Update", command=update).pack(side="left")
    ttk.Label(outer, textvariable=status, wraplength=320).pack(anchor="w", pady=(10, 0))
    ttk.Label(outer, text=f"Version {VERSION}", foreground="#777").pack(anchor="w", pady=(6, 0))
    root.mainloop()
    return picked
