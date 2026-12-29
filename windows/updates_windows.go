package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strconv"
	"time"

	"dirduo.com/drive/update"
	"fyne.io/systray"
	"golang.org/x/sys/windows"
)

// upState is what the window shows about updates.
type upState struct {
	Show     bool   // the card at the top
	Version  string // the one that's waiting, or ""
	Stage    string // ready, downloading, restarting
	Percent  int
	Note     string // what went wrong with it
	Checking bool
	Said     string // the last check's result
}

func (m *Manager) betas() bool {
	if m.cfg.Betas != nil {
		return *m.cfg.Betas
	}
	return update.IsBeta(version)
}

// watchForUpdates asks GitHub once a day, unless told not to. Nothing gets installed without a click.
func (m *Manager) watchForUpdates() {
	time.Sleep(15 * time.Second) // let the drives connect first
	for {
		m.mu.Lock()
		since := time.Since(m.cfg.LastCheck)
		due := !m.cfg.NoUpdateChecks && (since > 24*time.Hour || since < 0)
		m.mu.Unlock()
		if due {
			m.lookForUpdate(false)
		}
		time.Sleep(20 * time.Minute)
	}
}

func (m *Manager) lookForUpdate(asked bool) {
	m.mu.Lock()
	if m.up.Checking || m.up.Stage == "downloading" || m.up.Stage == "restarting" {
		m.mu.Unlock()
		return
	}
	m.up.Checking = true
	betas := m.betas()
	m.mu.Unlock()
	v, err := update.Check(version, betas)
	m.mu.Lock()
	defer m.mu.Unlock()
	m.up.Checking = false
	if err != nil {
		if asked { // a laptop without internet doesn't need to hear about it every day
			m.up.Said = "Didn't work: " + err.Error() + "."
		}
		return
	}
	m.cfg.LastCheck = time.Now()
	if asked {
		m.cfg.NotNow = ""
	}
	m.cfg.save()
	m.offer(v)
}

// offer expects the lock.
func (m *Manager) offer(v string) {
	m.up.Version, m.up.Note, m.up.Stage = v, "", ""
	m.up.Said = "You have the newest version."
	if v != "" {
		m.up.Stage, m.up.Said = "ready", v+" is ready."
	}
	m.up.Show = v != "" && v != m.cfg.NotNow
	if f := m.onUpdate; f != nil {
		say := ""
		if m.up.Show {
			say = v
		}
		go f(say)
	}
}

func (m *Manager) CheckNow() { go m.lookForUpdate(true) }

func (m *Manager) SetChecks(on bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.cfg.NoUpdateChecks = !on
	m.cfg.save()
}

func (m *Manager) SetBetas(on bool) {
	m.mu.Lock()
	m.cfg.Betas = &on
	m.cfg.save()
	m.mu.Unlock()
	go m.lookForUpdate(true)
}

func (m *Manager) NotNow() {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.up.Stage == "ready" {
		m.cfg.NotNow = m.up.Version
		m.cfg.save()
		m.offer(m.up.Version)
	}
}

// inUse names a device that a program still has a file open on. Expects the lock.
func (m *Manager) inUse() string {
	for _, d := range m.cfg.Devices {
		if l := m.live[d.Fingerprint]; l != nil && l.mount != nil && l.mount.D.Busy() {
			return d.Name
		}
	}
	return ""
}

func (m *Manager) InstallUpdate() {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.up.Stage != "ready" {
		return
	}
	v := m.up.Version
	m.up.Stage, m.up.Percent, m.up.Note = "downloading", 0, ""
	go func() {
		if note := m.install(v); note != "" {
			m.mu.Lock()
			defer m.mu.Unlock()
			m.up.Stage, m.up.Note = "ready", note
		}
	}()
}

func (m *Manager) install(v string) (note string) {
	exe, err := os.Executable()
	if err != nil {
		return err.Error()
	}
	fresh := filepath.Join(dataDir(), "update.exe")
	defer os.Remove(fresh)
	err = update.Download(v, fresh, func(p int) {
		m.mu.Lock()
		m.up.Percent = p
		m.mu.Unlock()
	})
	if err != nil {
		return "Didn't work: " + err.Error() + "."
	}
	m.mu.Lock()
	busy := m.inUse()
	if busy == "" {
		m.up.Stage = "restarting"
	}
	m.mu.Unlock()
	if busy != "" {
		return "A program still has a file open on " + busy + ". Close it, then try again."
	}
	undo, err := update.Swap(exe, fresh)
	if err != nil {
		return "Didn't work: " + err.Error() + "."
	}
	args := []string{"--updated", strconv.Itoa(os.Getpid())}
	if window.Load() == 0 {
		args = append(args, "--tray")
	}
	if err := exec.Command(exe, args...).Start(); err != nil {
		undo()
		return "The new version didn't start, so the old one is back: " + err.Error()
	}
	os.Remove(fresh)
	systray.Quit() // lets go of the drives; the new version waits for that
	return ""
}

// waitForOld is the new version's first act after an update: the old one is still letting go of its drives.
func waitForOld() {
	i := slices.Index(os.Args, "--updated")
	if i < 0 || i+1 >= len(os.Args) {
		return
	}
	pid, err := strconv.ParseUint(os.Args[i+1], 10, 32)
	if err != nil {
		return
	}
	if h, err := windows.OpenProcess(windows.SYNCHRONIZE, false, uint32(pid)); err == nil {
		windows.WaitForSingleObject(h, 90_000)
		windows.CloseHandle(h)
	}
}

// tidy removes what an update left next to the program, once this version has shown that it runs.
func tidy() {
	exe, err := os.Executable()
	if err != nil {
		return
	}
	// More than once, because virus scanners like to hold on to a program that just ended.
	for _, wait := range []time.Duration{10, 20, 60} {
		time.Sleep(wait * time.Second)
		update.CleanUp(exe)
	}
}
