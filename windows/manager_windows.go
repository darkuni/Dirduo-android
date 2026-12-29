package main

import (
	"crypto/tls"
	"errors"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"syscall"
	"time"

	"dirduo.com/drive/drive"
	"dirduo.com/drive/peer"
	"dirduo.com/drive/update"
	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

const defaultPort = "8687"

type live struct {
	mount  *drive.Mount
	busy   bool   // connecting or disconnecting
	wanted bool   // should be mounted whenever the device is around
	note   string // what went wrong last
	misses int
}

type prompt struct {
	name, code string
	answer     chan bool
}

type Manager struct {
	mu      sync.Mutex
	cfg     *Config
	id      tls.Certificate
	live    map[string]*live
	found   map[string]peer.Found
	seen    map[string]time.Time
	looked  time.Time
	looking chan struct{}
	pairing bool
	prompt  *prompt
	note    string
	lost    int

	up       upState
	onUpdate func(version string) // tells the tray; "" when there's nothing to say
}

func newManager() (*Manager, error) {
	cfg, err := loadConfig()
	if err != nil {
		return nil, err
	}
	key, err := protect(cfg.Key, true)
	if err != nil {
		return nil, errors.New("this PC's pairing key can't be opened by this Windows account")
	}
	id, err := peer.LoadIdentity(cfg.Cert, key)
	if err != nil {
		return nil, err
	}
	m := &Manager{cfg: cfg, id: id, live: map[string]*live{}, found: map[string]peer.Found{}, seen: map[string]time.Time{}}
	for _, d := range cfg.Devices {
		m.live[d.Fingerprint] = &live{wanted: d.Auto}
	}
	os.RemoveAll(filepath.Join(dataDir(), "sending")) // leftovers from a crash
	if l, err := os.ReadDir(m.unsent()); err == nil {
		m.lost = len(l)
	}
	return m, nil
}

func (m *Manager) unsent() string { return filepath.Join(dataDir(), "Unsent files") }

func (m *Manager) device(fp string) *Device {
	if i := slices.IndexFunc(m.cfg.Devices, func(d Device) bool { return d.Fingerprint == fp }); i >= 0 {
		return &m.cfg.Devices[i]
	}
	return nil
}

// look runs one search of the network. Callers that arrive during a search share its result.
func (m *Manager) look() {
	m.mu.Lock()
	if m.looking != nil {
		w := m.looking
		m.mu.Unlock()
		<-w
		return
	}
	if time.Since(m.looked) < 3*time.Second {
		m.mu.Unlock()
		return
	}
	w := make(chan struct{})
	m.looking = w
	m.mu.Unlock()
	l := peer.Discover(1500 * time.Millisecond)
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, f := range l {
		m.found[f.Fingerprint], m.seen[f.Fingerprint] = f, time.Now()
	}
	for fp, t := range m.seen {
		if time.Since(t) > 40*time.Second {
			delete(m.found, fp)
			delete(m.seen, fp)
		}
	}
	m.looking, m.looked = nil, time.Now()
	close(w)
}

func (m *Manager) address(fp string, again bool) (string, error) {
	if again {
		m.look()
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if f, ok := m.found[fp]; ok {
		return f.Addr, nil
	}
	if d := m.device(fp); d != nil && d.Addr != "" {
		return d.Addr, nil
	}
	return "", errors.New("not on this network right now")
}

// run keeps wanted devices mounted, and lets go of ones that left before Explorer starts hanging on them.
func (m *Manager) run() {
	for {
		m.look()
		m.mu.Lock()
		for fp, l := range m.live {
			if l.mount == nil && l.wanted && !l.busy {
				if _, ok := m.found[fp]; ok || m.device(fp).Addr != "" {
					l.busy = true
					go m.connect(fp)
				}
			} else if l.mount != nil && !l.busy {
				go m.check(fp, l)
			}
		}
		m.mu.Unlock()
		time.Sleep(8 * time.Second)
	}
}

func (m *Manager) check(fp string, l *live) {
	mount := l.mount
	err := mount.D.Ping()
	m.mu.Lock()
	defer m.mu.Unlock()
	if err == nil {
		l.misses = 0
		return
	}
	l.misses++
	if l.misses >= 3 && !l.busy && l.mount == mount && !mount.D.Busy() {
		l.busy = true
		go m.disconnect(fp, true)
	}
}

// letters lists the ones nothing uses, last first, because low ones fill up with real disks.
func letters() (out []string) {
	used, _ := windows.GetLogicalDrives()
	for c := 25; c >= 3; c-- {
		if used&(1<<c) == 0 {
			out = append(out, string(rune('A'+c))+":")
		}
	}
	return
}

// connect expects live.busy to be set already.
func (m *Manager) connect(fp string) {
	m.mu.Lock()
	d, l := m.device(fp), m.live[fp]
	if d == nil || l == nil {
		m.mu.Unlock()
		return
	}
	name, letter := d.Name, d.Letter
	m.mu.Unlock()

	done := func(mt *drive.Mount, note string) {
		m.mu.Lock()
		defer m.mu.Unlock()
		l.mount, l.busy, l.note, l.misses = mt, false, note, 0
	}
	c := peer.NewClient(m.id, fp, func(again bool) (string, error) { return m.address(fp, again) })
	dr := drive.New(c, filepath.Join(dataDir(), "sending"), m.unsent())
	if err := dr.Ping(); err != nil {
		c.Close()
		var no *peer.Refused
		note := "Away. Turn on sharing in DirDuo on it."
		if errors.As(err, &no) {
			note = no.Reason
			if strings.Contains(note, "isn't paired") {
				note = "It no longer knows this PC. Forget it here, then pair again."
			} else if strings.Contains(note, "Update DirDuo") {
				note = "Its DirDuo app is too old for this. Update it first."
			}
		}
		done(nil, note)
		return
	}
	if !drive.HaveWinFsp() {
		c.Close()
		done(nil, "WinFsp has to be installed first.")
		return
	}
	free := letters()
	if letter == "" && len(free) > 0 {
		letter = free[0]
	}
	if !slices.Contains(free, letter) {
		c.Close()
		done(nil, letter+" is taken. Pick another letter.")
		return
	}
	dr.Lost = func(path, kept string, err error) {
		m.mu.Lock()
		m.lost++
		m.mu.Unlock()
		text := filepath.Base(path) + " couldn't be sent to " + name + "."
		if kept != "" {
			text += " It's safe on this PC, in Unsent files."
		}
		notify("Not sent", text)
	}
	mt, err := drive.Attach(dr, letter, name)
	if err != nil {
		c.Close()
		done(nil, err.Error())
		return
	}
	if addr, err := m.address(fp, false); err == nil {
		m.mu.Lock()
		if d := m.device(fp); d != nil && (d.Addr != addr || d.Letter != letter) {
			d.Addr, d.Letter = addr, letter
			m.cfg.save()
		}
		m.mu.Unlock()
	}
	done(mt, "")
}

func (m *Manager) disconnect(fp string, away bool) {
	m.mu.Lock()
	l := m.live[fp]
	mt := l.mount
	m.mu.Unlock()
	if mt != nil {
		mt.Detach()
		mt.D.Close()
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	l.mount, l.busy, l.note = nil, false, ""
	if away {
		l.note = "Away. It reconnects by itself."
		l.wanted = true
	}
}

// ---- what the window can ask for. None of these wait for the network: the window polls State.

type viewDevice struct {
	Fp, Name, Letter, Note      string
	Mounted, Busy, Auto, Around bool
}
type view struct {
	Version                  string
	WinFsp, Startup, Pairing bool
	Paired                   []viewDevice
	Nearby                   []peer.Found
	Letters                  []string
	Code, CodeName, Note     string
	Unsent                   int
	Update                   upState
	Checks, Betas            bool
}

func (m *Manager) State() view {
	m.mu.Lock()
	defer m.mu.Unlock()
	v := view{Version: version, WinFsp: drive.HaveWinFsp(), Startup: startsWithWindows(), Pairing: m.pairing, Letters: letters(), Note: m.note, Unsent: m.lost, Update: m.up, Checks: !m.cfg.NoUpdateChecks, Betas: m.betas(), Paired: []viewDevice{}, Nearby: []peer.Found{}}
	for _, d := range m.cfg.Devices {
		l := m.live[d.Fingerprint]
		_, around := m.found[d.Fingerprint]
		x := viewDevice{Fp: d.Fingerprint, Name: d.Name, Letter: d.Letter, Note: l.note, Mounted: l.mount != nil, Busy: l.busy, Auto: d.Auto, Around: around}
		if l.mount != nil {
			x.Letter = l.mount.Letter
		}
		v.Paired = append(v.Paired, x)
	}
	for fp, f := range m.found {
		if m.device(fp) == nil {
			v.Nearby = append(v.Nearby, f)
		}
	}
	slices.SortFunc(v.Nearby, func(a, b peer.Found) int { return strings.Compare(a.Name, b.Name) })
	if m.prompt != nil {
		v.Code, v.CodeName = m.prompt.code, m.prompt.name
	}
	return v
}

func pcName() string {
	n, _ := os.Hostname()
	if n == "" {
		n = "Windows PC"
	}
	return n
}

func (m *Manager) Pair(addr string) {
	addr = strings.TrimSpace(addr)
	if _, _, err := net.SplitHostPort(addr); err != nil {
		addr = net.JoinHostPort(addr, defaultPort)
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.pairing {
		return
	}
	m.pairing, m.note = true, ""
	go func() {
		p, err := peer.Pair(m.id, addr, pcName(), func(p peer.Peer, code string) bool {
			q := &prompt{p.Name, code, make(chan bool, 1)}
			m.mu.Lock()
			m.prompt = q
			m.mu.Unlock()
			defer func() { m.mu.Lock(); m.prompt = nil; m.mu.Unlock() }()
			select {
			case yes := <-q.answer:
				return yes
			case <-time.After(110 * time.Second):
				return false
			}
		})
		m.mu.Lock()
		defer m.mu.Unlock()
		m.pairing = false
		switch {
		case err != nil:
			m.note = "Couldn't pair: " + plain(err)
		case p == nil:
			m.note = "Not paired. One side said no."
		default:
			if d := m.device(p.Fingerprint); d != nil {
				d.Name, d.Addr = p.Name, addr
			} else {
				m.cfg.Devices = append(m.cfg.Devices, Device{Fingerprint: p.Fingerprint, Name: p.Name, Auto: true, Addr: addr})
				m.live[p.Fingerprint] = &live{}
			}
			m.cfg.save()
			l := m.live[p.Fingerprint]
			l.wanted = true
			if l.mount == nil && !l.busy {
				l.busy = true
				go m.connect(p.Fingerprint)
			}
		}
	}()
}

func plain(err error) string {
	var no *peer.Refused
	if errors.As(err, &no) {
		return no.Reason
	}
	var ne net.Error
	if errors.As(err, &ne) || errors.Is(err, syscall.ECONNREFUSED) {
		return "nothing answered there. Open DirDuo's Devices screen on it first."
	}
	return err.Error()
}

func (m *Manager) Answer(yes bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.prompt != nil {
		select {
		case m.prompt.answer <- yes:
		default:
		}
	}
}

func (m *Manager) Connect(fp string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if l := m.live[fp]; l != nil && !l.busy && l.mount == nil {
		l.busy, l.wanted, l.note = true, true, ""
		go m.connect(fp)
	}
}

func (m *Manager) Disconnect(fp string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if l := m.live[fp]; l != nil && !l.busy {
		if l.mount != nil && l.mount.D.Busy() {
			l.note = "A program still has a file open there."
			return
		}
		l.busy, l.wanted = true, false
		go m.disconnect(fp, false)
	}
}

func (m *Manager) SetLetter(fp, letter string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if d := m.device(fp); d != nil && len(letter) == 2 && letter[1] == ':' && m.live[fp].mount == nil {
		d.Letter = letter
		m.live[fp].note = ""
		m.cfg.save()
	}
}

func (m *Manager) SetAuto(fp string, on bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if d := m.device(fp); d != nil {
		d.Auto = on
		m.live[fp].wanted = on
		m.cfg.save()
	}
}

func (m *Manager) Forget(fp string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	l := m.live[fp]
	if l == nil || l.busy || l.mount != nil {
		return
	}
	m.cfg.Devices = slices.DeleteFunc(m.cfg.Devices, func(d Device) bool { return d.Fingerprint == fp })
	delete(m.live, fp)
	m.cfg.save()
}

func (m *Manager) OpenDrive(fp string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if l := m.live[fp]; l != nil && l.mount != nil {
		exec.Command("explorer.exe", l.mount.Letter+`\`).Start()
	}
}

func (m *Manager) OpenUnsent() {
	exec.Command("explorer.exe", m.unsent()).Start()
	m.mu.Lock()
	m.lost = 0
	m.mu.Unlock()
}

// InstallWinFsp hands over to Microsoft's installer in its own window; Windows asks for permission there.
func (m *Manager) InstallWinFsp() {
	c := exec.Command("cmd.exe", "/c", "start", "Install WinFsp", "cmd.exe", "/k", "winget install --id WinFsp.WinFsp -e")
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	if c.Start() != nil {
		exec.Command("explorer.exe", "https://winfsp.dev/rel/").Start()
	}
}

// OpenPage opens one of a few fixed places, never an address that came from somewhere else.
func (m *Manager) OpenPage(which string) {
	switch which {
	case "dirduo":
		exec.Command("explorer.exe", "https://github.com/darkuni/dirduo-android").Start()
	case "news":
		m.mu.Lock()
		v := m.up.Version
		m.mu.Unlock()
		if update.Valid(v) {
			exec.Command("explorer.exe", "https://github.com/darkuni/dirduo-android/releases/tag/v"+v).Start()
		}
	case "winfsp":
		exec.Command("explorer.exe", "https://github.com/winfsp/winfsp").Start()
	case "licenses":
		p := filepath.Join(dataDir(), "licenses.txt")
		if os.WriteFile(p, []byte(strings.ReplaceAll(licenses, "\n", "\r\n")), 0o600) == nil {
			exec.Command("notepad.exe", p).Start()
		}
	}
}

func (m *Manager) stopAll() {
	m.mu.Lock()
	var w sync.WaitGroup
	for _, l := range m.live {
		if l.mount != nil {
			w.Add(1)
			go func(x *drive.Mount) { defer w.Done(); x.Detach() }(l.mount)
		}
	}
	m.mu.Unlock()
	w.Wait()
}

const runKey = `Software\Microsoft\Windows\CurrentVersion\Run`

func startsWithWindows() bool {
	k, err := registry.OpenKey(registry.CURRENT_USER, runKey, registry.QUERY_VALUE)
	if err != nil {
		return false
	}
	defer k.Close()
	_, _, err = k.GetStringValue("DirDuo Drive")
	return err == nil
}

func (m *Manager) SetStartup(on bool) {
	k, _, err := registry.CreateKey(registry.CURRENT_USER, runKey, registry.SET_VALUE)
	if err != nil {
		return
	}
	defer k.Close()
	if exe, err := os.Executable(); on && err == nil {
		k.SetStringValue("DirDuo Drive", `"`+exe+`" --tray`)
	} else {
		k.DeleteValue("DirDuo Drive")
	}
}
