"""Installs the old build, taps Update in it, answers Android if it asks, and waits for the new version."""
import re, subprocess, sys, time

P, want = "com.monroeworld.dirduo", sys.argv[1]
def adb(*a):
    return subprocess.run(["adb", *a], capture_output=True, text=True, errors="replace", timeout=180).stdout
def shot(name):
    with open(f"out/shots/{name}.png", "wb") as f:
        subprocess.run(["adb", "exec-out", "screencap", "-p"], stdout=f, timeout=60)
def version():
    m = re.search(r"versionName=(\S+)", adb("shell", "dumpsys", "package", P))
    return m and m[1]
def screen():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    return re.findall(r"<node [^>]*>", adb("shell", "cat", "/sdcard/ui.xml"))
def find(pattern, seconds, unless=lambda: False):
    end = time.time() + seconds
    while time.time() < end and not unless():
        for node in screen():
            if re.search(pattern, node):
                x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
                return (x1 + x2) // 2, (y1 + y2) // 2
        time.sleep(1)
def need(what, ok):
    print(("ok    " if ok else "::error::update: ") + what, flush=True)
    if not ok:
        shot("update-failed")
        print("on screen:", [t for n in screen() for t in re.findall(r' (?:text|content-desc)="([^"]+)"', n)])
        print("\n".join(l for l in adb("logcat", "-d").splitlines() if re.search(r"AndroidRuntime|PackageInstaller|INSTALL_", l))[-3000:])
        sys.exit(1)
    return ok

adb("uninstall", P)
print(adb("install", "-g", "app/build/outputs/apk/release/app-release.apk"))
adb("shell", "appops", "set", P, "MANAGE_EXTERNAL_STORAGE", "allow")
adb("shell", "appops", "set", P, "REQUEST_INSTALL_PACKAGES", "allow")
need("the old version is in", version() == "0.0.1-test")
adb("shell", "am", "start", "-n", P + "/.MainActivity")
need("it finds the new one by itself", find(f'text="DirDuo {re.escape(want)} is ready"', 60))
shot("8-update-ready")
at = need("there's a button", find('text="Update"', 10))
adb("shell", "input", "tap", *map(str, at))
# Android 12 and later let an app update itself without asking a second time. Older ones ask.
asks = int(adb("shell", "getprop", "ro.build.version.sdk")) < 31
at = find('resource-id="android:id/button1"', 60, lambda: version() == want)
need("Android asks" if asks else "Android doesn't ask twice", bool(at) == asks)
if at:
    shot("9-update-asks")
    adb("shell", "input", "tap", *map(str, at))
end = time.time() + 90
while version() != want and time.time() < end:
    time.sleep(2)
need("the new version is in", version() == want)
time.sleep(5)
need("it says so", f"DirDuo is now {want}" in adb("shell", "dumpsys", "notification", "--noredact"))
adb("shell", "am", "start", "-n", P + "/.MainActivity")
need("it opens", find(r'(?=.*package="com\.monroeworld\.dirduo")(?=.* text="[^"]+")', 40))
need("and has nothing more to offer", not find('text="DirDuo .* is ready"', 6))
