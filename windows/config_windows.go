package main

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"time"
	"unsafe"

	"dirduo.com/drive/peer"
	"golang.org/x/sys/windows"
)

type Device struct {
	Fingerprint string `json:"fingerprint"`
	Name        string `json:"name"`
	Letter      string `json:"letter"`
	Auto        bool   `json:"auto"`
	Addr        string `json:"addr"`
}

type Config struct {
	Cert    []byte   `json:"cert"`
	Key     []byte   `json:"key"` // sealed to this Windows account
	Devices []Device `json:"devices"`

	NoUpdateChecks bool      `json:"noUpdateChecks,omitempty"`
	Betas          *bool     `json:"betas,omitempty"` // unset: only if this is one
	LastCheck      time.Time `json:"lastCheck"`
	NotNow         string    `json:"notNow,omitempty"` // the version the person waved away
}

func dataDir() string {
	if d := os.Getenv("DIRDUO_DATA"); d != "" {
		return d
	}
	d, _ := os.UserConfigDir()
	return filepath.Join(d, "DirDuo Drive")
}

func protect(b []byte, open bool) ([]byte, error) {
	if len(b) == 0 {
		return nil, errors.New("empty")
	}
	in := windows.DataBlob{Size: uint32(len(b)), Data: &b[0]}
	var out windows.DataBlob
	var err error
	if open {
		err = windows.CryptUnprotectData(&in, nil, nil, 0, nil, windows.CRYPTPROTECT_UI_FORBIDDEN, &out)
	} else {
		err = windows.CryptProtectData(&in, nil, nil, 0, nil, windows.CRYPTPROTECT_UI_FORBIDDEN, &out)
	}
	if err != nil {
		return nil, err
	}
	defer windows.LocalFree(windows.Handle(unsafe.Pointer(out.Data)))
	return append([]byte{}, unsafe.Slice(out.Data, out.Size)...), nil
}

func loadConfig() (*Config, error) {
	c := &Config{}
	b, err := os.ReadFile(filepath.Join(dataDir(), "config.json"))
	if err == nil {
		if err = json.Unmarshal(b, c); err != nil {
			return nil, errors.New("config.json is damaged: " + err.Error())
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	if len(c.Key) == 0 {
		cert, key, err := peer.NewIdentity()
		if err != nil {
			return nil, err
		}
		c.Cert = cert
		if c.Key, err = protect(key, false); err != nil {
			return nil, err
		}
		return c, c.save()
	}
	return c, nil
}

func (c *Config) save() error {
	os.MkdirAll(dataDir(), 0o700)
	b, _ := json.MarshalIndent(c, "", "  ")
	p := filepath.Join(dataDir(), "config.json")
	if err := os.WriteFile(p+".new", b, 0o600); err != nil {
		return err
	}
	return os.Rename(p+".new", p)
}
