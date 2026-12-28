// Package drive turns a paired device into something that behaves like a disk. It knows nothing about Windows,
// so all of it can be tested anywhere; mount_windows.go connects it to WinFsp.
package drive

import (
	"errors"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"dirduo.com/drive/peer"
)

var (
	ErrNotExist = errors.New("not found")
	ErrExist    = errors.New("already there")
	ErrDenied   = errors.New("not allowed")
	ErrNotEmpty = errors.New("folder isn't empty")
	ErrIsDir    = errors.New("is a folder")
)

const (
	blockSize = 256 * 1024
	cached    = 96               // blocks kept per open file
	ahead     = 8                // blocks fetched early while reading straight through
	listTTL   = 2 * time.Second  // how long a folder listing is trusted
	behind    = 32 * 1024 * 1024 // how far a copy may run ahead of the network
)

type Drive struct {
	c      *peer.Client
	temp   string
	unsent string
	// Lost is told when a finished file couldn't be delivered, and where its contents were kept.
	Lost func(path, kept string, err error)

	mu    sync.Mutex
	nodes map[string]*node
	lists map[string]*listing
	space struct {
		at          time.Time
		total, free int64
	}
}

type listing struct {
	ready chan struct{}
	at    time.Time
	items map[string]peer.Entry
	err   error
}

func New(c *peer.Client, temp, unsent string) *Drive {
	return &Drive{c: c, temp: temp, unsent: unsent, nodes: map[string]*node{}, lists: map[string]*listing{}, Lost: func(string, string, error) {}}
}

// Android's shared storage ignores case, like Windows does.
func key(p string) string { return strings.ToLower(p) }
func parent(p string) string {
	if i := strings.LastIndexByte(p, '/'); i > 0 {
		return p[:i]
	}
	return "/"
}
func base(p string) string { return p[strings.LastIndexByte(p, '/')+1:] }
func join(dir, name string) string {
	if dir == "/" {
		return "/" + name
	}
	return dir + "/" + name
}

func explain(err error) error {
	var no *peer.Refused
	if errors.As(err, &no) && (strings.Contains(no.Reason, "reading only") || strings.Contains(no.Reason, "isn't paired") || strings.Contains(no.Reason, "Can't change this folder")) {
		return errors.Join(ErrDenied, err)
	}
	return err
}

func (d *Drive) list(dir string) (map[string]peer.Entry, error) {
	k := key(dir)
	d.mu.Lock()
	l := d.lists[k]
	if l != nil {
		select {
		case <-l.ready:
			if time.Since(l.at) > listTTL || l.err != nil {
				l = nil
			}
		default:
		}
	}
	if l == nil {
		l = &listing{ready: make(chan struct{})}
		d.lists[k] = l
		if len(d.lists) > 500 {
			for x, v := range d.lists {
				if v != l && !v.at.IsZero() && time.Since(v.at) > listTTL {
					delete(d.lists, x)
				}
			}
		}
		d.mu.Unlock()
		items, err := d.c.List(dir)
		m := make(map[string]peer.Entry, len(items))
		for _, e := range items {
			m[key(e.Name)] = e
		}
		d.mu.Lock()
		l.items, l.err, l.at = m, err, time.Now()
		close(l.ready)
	}
	d.mu.Unlock()
	<-l.ready
	return l.items, l.err
}

func (d *Drive) forget(dirs ...string) {
	d.mu.Lock()
	for _, p := range dirs {
		delete(d.lists, key(p))
	}
	d.mu.Unlock()
}

// real fixes the case of the storage name, the one part of a path the device matches exactly.
func (d *Drive) real(p string) string {
	p = strings.TrimRight(p, "/")
	if p == "" {
		return "/"
	}
	top, rest, more := strings.Cut(p[1:], "/")
	if l, err := d.list("/"); err == nil {
		if e, ok := l[key(top)]; ok {
			top = e.Name
		}
	}
	if more {
		return "/" + top + "/" + rest
	}
	return "/" + top
}

func (d *Drive) node(p string) *node {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.nodes[key(p)]
}

func (d *Drive) Stat(p string) (peer.Entry, error) {
	p = d.real(p)
	if p == "/" {
		return peer.Entry{Name: "", Dir: true}, nil
	}
	if n := d.node(p); n != nil {
		return n.entry(), nil
	}
	l, err := d.list(parent(p))
	if err != nil {
		// A missing parent makes the listing fail; the device being away does too. Ask which it is.
		if e, e2 := d.c.Stat(p); e2 == nil && e == nil {
			return peer.Entry{}, ErrNotExist
		} else if e2 == nil {
			return *e, nil
		}
		return peer.Entry{}, explain(err)
	}
	if e, ok := l[key(base(p))]; ok {
		return e, nil
	}
	return peer.Entry{}, ErrNotExist
}

func (d *Drive) ReadDir(p string) ([]peer.Entry, error) {
	p = d.real(p)
	l, err := d.list(p)
	if err != nil {
		return nil, explain(err)
	}
	all := make(map[string]peer.Entry, len(l))
	for k, e := range l {
		all[k] = e
	}
	d.mu.Lock()
	var open []*node
	for _, n := range d.nodes {
		open = append(open, n)
	}
	d.mu.Unlock()
	// Files being written show up at once, with the size they have so far.
	for _, n := range open {
		if at := n.where(); at != "" && key(parent(at)) == key(p) {
			e := n.entry()
			all[key(e.Name)] = e
		}
	}
	out := make([]peer.Entry, 0, len(all))
	for _, e := range all {
		out = append(out, e)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out, nil
}

func (d *Drive) Space() (total, free int64) {
	d.mu.Lock()
	if time.Since(d.space.at) < 10*time.Second {
		defer d.mu.Unlock()
		return d.space.total, d.space.free
	}
	d.mu.Unlock()
	total, free, err := d.c.Space("/")
	d.mu.Lock()
	defer d.mu.Unlock()
	if err == nil {
		d.space.total, d.space.free = total, free
	}
	d.space.at = time.Now()
	return d.space.total, d.space.free
}

func (d *Drive) Mkdir(p string) error {
	p = d.real(p)
	if _, err := d.Stat(p); err == nil {
		return ErrExist
	}
	err := d.c.Mkdir(p)
	d.forget(parent(p), p)
	return explain(err)
}

func (d *Drive) Rmdir(p string) error {
	p = d.real(p)
	d.forget(p)
	l, err := d.ReadDir(p)
	if err != nil {
		return err
	}
	if len(l) > 0 {
		return ErrNotEmpty
	}
	err = d.c.Delete(p)
	d.forget(parent(p), p)
	return explain(err)
}

func (d *Drive) Remove(p string) error {
	p = d.real(p)
	remote := true
	if n := d.node(p); n != nil {
		remote = n.discard()
	}
	var err error
	if remote {
		err = d.c.Delete(p)
	}
	d.forget(parent(p))
	return explain(err)
}

func under(p, dir string) bool { return key(p) == key(dir) || strings.HasPrefix(key(p), key(dir)+"/") }

// Rename replaces a file at to, the way Windows programs save: write a new file, then move it over the old one.
func (d *Drive) Rename(from, to string) error {
	from, to = d.real(from), d.real(to)
	d.mu.Lock()
	var moving []*node
	for _, n := range d.nodes {
		moving = append(moving, n)
	}
	d.mu.Unlock()
	for _, n := range moving {
		if at := n.where(); at != "" && under(at, from) {
			if err := n.commit(); err != nil {
				return explain(err)
			}
		}
	}
	d.forget(parent(from), parent(to))
	aside := ""
	if key(from) != key(to) {
		if e, err := d.Stat(to); err == nil {
			if e.Dir {
				return ErrExist
			}
			remote := true
			if n := d.node(to); n != nil {
				remote = n.discard()
			}
			if remote {
				aside = join(parent(to), "."+randomName()+".ddold")
				if err := d.c.Rename(to, aside); err != nil {
					return explain(err)
				}
			}
		} else if !errors.Is(err, ErrNotExist) {
			return err
		}
	}
	if err := d.c.Rename(from, to); err != nil {
		if aside != "" {
			d.c.Rename(aside, to)
		}
		d.forget(parent(from), parent(to))
		return explain(err)
	}
	if aside != "" {
		d.c.Delete(aside)
	}
	d.mu.Lock()
	for k, n := range d.nodes {
		n.mu.Lock()
		if n.path != "" && under(n.path, from) {
			delete(d.nodes, k)
			n.path = to + n.path[len(from):]
			defer func() { d.nodes[key(n.path)] = n }()
		}
		n.mu.Unlock()
	}
	for k := range d.lists {
		if under(k, from) || under(k, to) {
			delete(d.lists, k)
		}
	}
	delete(d.lists, key(parent(from)))
	delete(d.lists, key(parent(to)))
	defer d.mu.Unlock()
	return nil
}

func (d *Drive) SetModified(p string, t time.Time) error {
	p = d.real(p)
	if n := d.node(p); n != nil && n.touch(t) {
		return nil
	}
	err := d.c.SetModified(p, t)
	d.forget(parent(p))
	return explain(err)
}

// File is one open handle. Handles on the same path share a node, so they see each other's changes.
type File struct{ n *node }

func (d *Drive) Create(p string) (*File, error) {
	p = d.real(p)
	if _, err := d.Stat(p); err == nil {
		f, err := d.Open(p)
		if err == nil {
			if err = f.Truncate(0); err != nil {
				f.Close()
				return nil, err
			}
		}
		return f, err
	}
	n := &node{d: d, path: p, refs: 1, fresh: true, modified: time.Now()}
	n.wake = sync.NewCond(&n.mu)
	n.mu.Lock()
	err := n.begin(true)
	n.mu.Unlock()
	if err != nil {
		n.drop()
		return nil, explain(err)
	}
	d.mu.Lock()
	if other := d.nodes[key(p)]; other != nil {
		d.mu.Unlock()
		n.drop()
		return d.Open(p)
	}
	d.nodes[key(p)] = n
	d.mu.Unlock()
	return &File{n}, nil
}

func (d *Drive) Open(p string) (*File, error) {
	p = d.real(p)
	d.mu.Lock()
	if n := d.nodes[key(p)]; n != nil {
		n.refs++
		d.mu.Unlock()
		return &File{n}, nil
	}
	d.mu.Unlock()
	e, err := d.Stat(p)
	if err != nil {
		return nil, err
	}
	if e.Dir {
		return nil, ErrIsDir
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	n := d.nodes[key(p)]
	if n == nil {
		n = &node{d: d, path: p, size: e.Size, modified: e.Modified}
		n.wake = sync.NewCond(&n.mu)
		d.nodes[key(p)] = n
	}
	n.refs++
	return &File{n}, nil
}

func (f *File) ReadAt(b []byte, off int64) (int, error) { return f.n.readAt(b, off) }
func (f *File) WriteAt(b []byte, off int64) (int, error) {
	n, err := f.n.writeAt(b, off)
	return n, explain(err)
}
func (f *File) Truncate(size int64) error { return explain(f.n.truncate(size)) }
func (f *File) Sync() error               { return explain(f.n.commit()) }
func (f *File) Entry() peer.Entry         { return f.n.entry() }

// Close delivers the file if this was the last handle on it. When that fails for good, the contents are kept on the PC.
func (f *File) Close() error {
	n := f.n
	n.d.mu.Lock()
	last := n.refs == 1
	if !last {
		n.refs--
		n.d.mu.Unlock()
		return nil
	}
	n.d.mu.Unlock()
	err := n.commit()
	n.d.mu.Lock()
	n.refs--
	if n.refs > 0 { // reopened while it was being sent
		n.d.mu.Unlock()
		return nil
	}
	for k, x := range n.d.nodes {
		if x == n {
			delete(n.d.nodes, k)
		}
	}
	n.d.mu.Unlock()
	if err != nil {
		n.keep(err)
	}
	n.drop()
	return explain(err)
}

func (n *node) keep(why error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.spool == nil || n.path == "" {
		return
	}
	os.MkdirAll(n.d.unsent, 0o700)
	kept := filepath.Join(n.d.unsent, time.Now().Format("20060102-150405 ")+filepath.Base(filepath.FromSlash(n.path)))
	out, err := os.OpenFile(kept, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err == nil {
		_, err = io.Copy(out, io.NewSectionReader(n.spool, 0, n.size))
		err = errors.Join(err, out.Close())
	}
	if err != nil {
		kept = ""
	}
	n.d.Lost(n.path, kept, why)
}

// Spelling returns p with the upper and lower case the device uses, whatever way a program typed it.
func (d *Drive) Spelling(p string) (string, error) {
	out := "/"
	for _, part := range strings.Split(strings.Trim(p, "/"), "/") {
		if part == "" {
			continue
		}
		e, err := d.Stat(join(out, part))
		if err != nil {
			return "", err
		}
		out = join(out, e.Name)
	}
	return out, nil
}

// Busy says whether any program has a file open here.
func (d *Drive) Busy() bool { d.mu.Lock(); defer d.mu.Unlock(); return len(d.nodes) > 0 }

// Ping asks the device a small question.
func (d *Drive) Ping() error { _, _, err := d.c.Space("/"); return err }

// Close hangs up. Only for a drive that's no longer mounted.
func (d *Drive) Close() { d.c.Close() }
