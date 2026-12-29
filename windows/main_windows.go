// DirDuo Drive: a paired Android device as a drive letter.
package main

import (
	_ "embed"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"sync/atomic"

	"fyne.io/systray"
	webview "github.com/jchv/go-webview2"
	"golang.org/x/sys/windows"
)

// A variable, so that test builds can be older than they are.
var version = "0.1.0-beta.3"

//go:embed licenses.txt
var licenses string

//go:embed ui.html
var page string

//go:embed winres/icon.ico
var icon []byte

var (
	user32        = windows.NewLazySystemDLL("user32.dll")
	getSystemDpi  = user32.NewProc("GetDpiForSystem")
	setForeground = user32.NewProc("SetForegroundWindow")
	showWindow    = user32.NewProc("ShowWindow")
	window        atomic.Uintptr
	opening       atomic.Bool
	telling       atomic.Bool
)

func fatal(text string) {
	t, _ := windows.UTF16PtrFromString(text)
	c, _ := windows.UTF16PtrFromString("DirDuo Drive")
	windows.MessageBox(0, t, c, windows.MB_ICONERROR)
	os.Exit(1)
}

// notify is a message box on its own thread: losing track of a file matters too much for a toast that fades.
func notify(title, text string) {
	if !telling.CompareAndSwap(false, true) {
		return // one box at a time; the window keeps the count
	}
	go func() {
		t, _ := windows.UTF16PtrFromString(text)
		defer telling.Store(false)
		c, _ := windows.UTF16PtrFromString("DirDuo Drive: " + title)
		windows.MessageBox(0, t, c, windows.MB_ICONWARNING|windows.MB_SETFOREGROUND)
	}()
}

func openWindow(m *Manager) {
	if h := window.Load(); h != 0 {
		showWindow.Call(h, 9) // restore
		setForeground.Call(h)
		return
	}
	if !opening.CompareAndSwap(false, true) {
		return
	}
	go func() {
		runtime.LockOSThread() // a window belongs to the thread that made it
		defer opening.Store(false)
		dpi, _, _ := getSystemDpi.Call()
		scale := uint(max(dpi, 96))
		w := webview.NewWithOptions(webview.WebViewOptions{AutoFocus: true, DataPath: filepath.Join(dataDir(), "window"),
			WindowOptions: webview.WindowOptions{Title: "DirDuo Drive", Width: 480 * scale / 96, Height: 680 * scale / 96, IconId: 1, Center: true}})
		if w == nil {
			fatal("Windows' WebView2 component is missing. Install it from Microsoft, then start DirDuo Drive again.")
		}
		w.Bind("state", m.State)
		w.Bind("pair", m.Pair)
		w.Bind("answer", m.Answer)
		w.Bind("connect", m.Connect)
		w.Bind("disconnect", m.Disconnect)
		w.Bind("setLetter", m.SetLetter)
		w.Bind("setAuto", m.SetAuto)
		w.Bind("forget", m.Forget)
		w.Bind("openDrive", m.OpenDrive)
		w.Bind("openUnsent", m.OpenUnsent)
		w.Bind("installWinFsp", m.InstallWinFsp)
		w.Bind("setStartup", m.SetStartup)
		w.Bind("openPage", m.OpenPage)
		w.Bind("checkNow", m.CheckNow)
		w.Bind("setChecks", m.SetChecks)
		w.Bind("setBetas", m.SetBetas)
		w.Bind("installUpdate", m.InstallUpdate)
		w.Bind("notNow", m.NotNow)
		w.SetHtml(page)
		window.Store(uintptr(w.Window()))
		w.Run()
		window.Store(0)
	}()
}

func main() {
	waitForOld()
	// A second start only brings the first one's window up.
	name, _ := windows.UTF16PtrFromString(`Local\DirDuoDriveShow`)
	show, err := windows.CreateEvent(nil, 0, 0, name)
	if err == windows.ERROR_ALREADY_EXISTS {
		windows.SetEvent(show)
		return
	}
	m, err := newManager()
	if err != nil {
		fatal(err.Error())
	}
	go m.run()
	go m.watchForUpdates()
	go tidy()
	go func() {
		for {
			if e, _ := windows.WaitForSingleObject(show, windows.INFINITE); e != windows.WAIT_OBJECT_0 {
				return
			}
			openWindow(m)
		}
	}()
	systray.Run(func() {
		systray.SetIcon(icon)
		systray.SetTooltip("DirDuo Drive")
		systray.SetOnTapped(func() { openWindow(m) })
		open := systray.AddMenuItem("Open DirDuo Drive", "")
		upd := systray.AddMenuItem("Update DirDuo Drive", "")
		upd.Hide()
		m.mu.Lock()
		m.onUpdate = func(v string) {
			if v == "" {
				upd.Hide()
				systray.SetTooltip("DirDuo Drive")
			} else {
				upd.SetTitle("Update to " + v + "...")
				upd.Show()
				systray.SetTooltip("DirDuo Drive: " + v + " is ready")
			}
		}
		m.mu.Unlock()
		systray.AddSeparator()
		quit := systray.AddMenuItem("Disconnect everything and quit", "")
		if !slices.Contains(os.Args, "--tray") {
			openWindow(m)
		}
		for {
			select {
			case <-open.ClickedCh:
				openWindow(m)
			case <-upd.ClickedCh:
				openWindow(m)
			case <-quit.ClickedCh:
				systray.Quit()
				return
			}
		}
	}, m.stopAll)
}
