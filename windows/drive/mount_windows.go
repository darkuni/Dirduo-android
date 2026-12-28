package drive

import (
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"

	"dirduo.com/drive/peer"
	"github.com/winfsp/cgofuse/fuse"
	"golang.org/x/sys/windows/registry"
)

// HaveWinFsp says whether the driver that makes drive letters possible is installed.
func HaveWinFsp() bool {
	k, err := registry.OpenKey(registry.LOCAL_MACHINE, `SOFTWARE\WinFsp`, registry.QUERY_VALUE|registry.WOW64_32KEY)
	if err != nil {
		return false
	}
	defer k.Close()
	dir, _, err := k.GetStringValue("InstallDir")
	return err == nil && dir != ""
}

type Mount struct {
	Letter string
	D      *Drive
	host   *fuse.FileSystemHost
	done   chan struct{}
}

func shareName(s string) string {
	s = strings.TrimSpace(strings.Map(func(r rune) rune {
		if r < 32 || strings.ContainsRune(`\/:*?"<>|,;=+[]`, r) {
			return -1
		}
		return r
	}, s))
	if s == "" {
		return "Device"
	}
	return s
}

// Attach mounts d at letter ("Z:") as a network drive, so Explorer skips the recycle bin and heavy thumbnailing.
func Attach(d *Drive, letter, name string) (*Mount, error) {
	fs := &files{d: d, open: map[uint64]*File{}, ready: make(chan struct{})}
	h := fuse.NewFileSystemHost(fs)
	h.SetCapCaseInsensitive(true)
	h.SetCapReaddirPlus(true)
	m := &Mount{Letter: letter, D: d, host: h, done: make(chan struct{})}
	var failed error
	go func() {
		defer close(m.done)
		defer func() {
			if r := recover(); r != nil {
				failed = fmt.Errorf("WinFsp: %v", r)
			}
		}()
		if !h.Mount(letter, []string{"-o", "uid=-1", "-o", "gid=-1", "-o", "umask=000", "--FileSystemName=DirDuo", `--VolumePrefix=\DirDuo\` + shareName(name)}) {
			failed = fmt.Errorf("Windows wouldn't mount %s", letter)
		}
	}()
	select {
	case <-fs.ready:
		return m, nil
	case <-m.done:
		if failed == nil {
			failed = errors.New("the drive stopped right away")
		}
		return nil, failed
	case <-time.After(20 * time.Second):
		h.Unmount()
		return nil, errors.New("Windows didn't answer")
	}
}

func (m *Mount) Detach() {
	m.host.Unmount()
	select {
	case <-m.done:
	case <-time.After(30 * time.Second):
	}
}

type files struct {
	fuse.FileSystemBase
	d     *Drive
	mu    sync.Mutex
	open  map[uint64]*File
	last  uint64
	ready chan struct{}
	once  sync.Once
}

func code(err error) int {
	switch {
	case err == nil:
		return 0
	case errors.Is(err, ErrNotExist):
		return -fuse.ENOENT
	case errors.Is(err, ErrExist):
		return -fuse.EEXIST
	case errors.Is(err, ErrDenied):
		return -fuse.EACCES
	case errors.Is(err, ErrNotEmpty):
		return -fuse.ENOTEMPTY
	case errors.Is(err, ErrIsDir):
		return -fuse.EISDIR
	}
	return -fuse.EIO
}

func (f *files) Init() { f.once.Do(func() { close(f.ready) }) }

func (f *files) add(x *File) uint64 {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.last++
	f.open[f.last] = x
	return f.last
}
func (f *files) get(fh uint64) *File { f.mu.Lock(); defer f.mu.Unlock(); return f.open[fh] }

func fill(s *fuse.Stat_t, e peer.Entry) {
	*s = fuse.Stat_t{Mode: fuse.S_IFREG | 0o777, Nlink: 1, Size: e.Size, Blksize: 4096, Blocks: (e.Size + 511) / 512}
	if e.Dir {
		s.Mode, s.Nlink, s.Size = fuse.S_IFDIR|0o777, 2, 0
	}
	t := fuse.NewTimespec(e.Modified)
	if e.Modified.IsZero() || e.Modified.Unix() < 0 {
		t = fuse.NewTimespec(time.Unix(1_000_000_000, 0))
	}
	s.Atim, s.Mtim, s.Ctim, s.Birthtim = t, t, t, t
}

func (f *files) Getattr(p string, s *fuse.Stat_t, fh uint64) int {
	if x := f.get(fh); x != nil && fh != ^uint64(0) {
		fill(s, x.Entry())
		return 0
	}
	e, err := f.d.Stat(p)
	if err == nil {
		fill(s, e)
	}
	return code(err)
}

// Getpath tells Windows the true spelling, which it shows in window titles and address bars.
func (f *files) Getpath(p string, _ uint64) (int, string) {
	s, err := f.d.Spelling(p)
	return code(err), s
}

func (f *files) Readdir(p string, put func(string, *fuse.Stat_t, int64) bool, _ int64, _ uint64) int {
	l, err := f.d.ReadDir(p)
	if err != nil {
		return code(err)
	}
	put(".", nil, 0)
	put("..", nil, 0)
	for _, e := range l {
		var s fuse.Stat_t
		fill(&s, e)
		if !put(e.Name, &s, 0) {
			break
		}
	}
	return 0
}

func (f *files) Opendir(p string) (int, uint64) {
	e, err := f.d.Stat(p)
	if err == nil && !e.Dir {
		return -fuse.ENOTDIR, 0
	}
	return code(err), 0
}
func (f *files) Releasedir(string, uint64) int { return 0 }

func (f *files) Create(p string, _ int, _ uint32) (int, uint64) {
	x, err := f.d.Create(p)
	if err != nil {
		return code(err), ^uint64(0)
	}
	return 0, f.add(x)
}
func (f *files) Open(p string, _ int) (int, uint64) {
	x, err := f.d.Open(p)
	if err != nil {
		return code(err), ^uint64(0)
	}
	return 0, f.add(x)
}
func (f *files) Read(_ string, b []byte, off int64, fh uint64) int {
	x := f.get(fh)
	if x == nil {
		return -fuse.EBADF
	}
	n, err := x.ReadAt(b, off)
	if err != nil {
		return code(err)
	}
	return n
}
func (f *files) Write(_ string, b []byte, off int64, fh uint64) int {
	x := f.get(fh)
	if x == nil {
		return -fuse.EBADF
	}
	n, err := x.WriteAt(b, off)
	if err != nil {
		return code(err)
	}
	return n
}
func (f *files) Truncate(p string, size int64, fh uint64) int {
	if x := f.get(fh); x != nil {
		return code(x.Truncate(size))
	}
	x, err := f.d.Open(p)
	if err != nil {
		return code(err)
	}
	return code(errors.Join(x.Truncate(size), x.Close()))
}
func (f *files) Fsync(_ string, _ bool, fh uint64) int {
	if x := f.get(fh); x != nil {
		return code(x.Sync())
	}
	return 0
}
func (f *files) Flush(string, uint64) int { return 0 } // Release delivers the file
func (f *files) Release(_ string, fh uint64) int {
	f.mu.Lock()
	x := f.open[fh]
	delete(f.open, fh)
	f.mu.Unlock()
	if x == nil {
		return -fuse.EBADF
	}
	return code(x.Close())
}
func (f *files) Mkdir(p string, _ uint32) int     { return code(f.d.Mkdir(p)) }
func (f *files) Unlink(p string) int              { return code(f.d.Remove(p)) }
func (f *files) Rmdir(p string) int               { return code(f.d.Rmdir(p)) }
func (f *files) Rename(a, b string) int           { return code(f.d.Rename(a, b)) }
func (f *files) Chmod(string, uint32) int         { return 0 }
func (f *files) Chown(string, uint32, uint32) int { return 0 }
func (f *files) Chflags(string, uint32) int       { return 0 }
func (f *files) Access(string, uint32) int        { return 0 }
func (f *files) Utimens(p string, t []fuse.Timespec) int {
	if len(t) < 2 || t[1].Sec <= 0 {
		return 0
	}
	return code(f.d.SetModified(p, t[1].Time()))
}
func (f *files) Statfs(_ string, s *fuse.Statfs_t) int {
	total, free := f.d.Space()
	const b = 4096
	*s = fuse.Statfs_t{Bsize: b, Frsize: b, Blocks: uint64(total) / b, Bfree: uint64(free) / b, Bavail: uint64(free) / b, Namemax: 255}
	return 0
}
