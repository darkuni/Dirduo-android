package drive

import (
	"bufio"
	"bytes"
	"crypto/tls"
	"errors"
	"fmt"
	"math/rand"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"dirduo.com/drive/peer"
)

// These run against DirDuo's real pairing server over a folder: see testpeer. DIRDUO_PEER is its start script.
var (
	work   string
	client *peer.Client
	id     tls.Certificate
	fp     string
	addr   = "127.0.0.1:8699"
)

func TestMain(m *testing.M) {
	start := os.Getenv("DIRDUO_PEER")
	if start == "" {
		fmt.Println("DIRDUO_PEER isn't set, skipping")
		os.Exit(0)
	}
	work, _ = os.MkdirTemp("", "dd")
	cmd := exec.Command("bash", start, filepath.ToSlash(work), "8699")
	out, _ := cmd.StdoutPipe()
	cmd.Stderr = os.Stderr
	if err := cmd.Start(); err != nil {
		panic(err)
	}
	lines := make(chan string, 100)
	go func() {
		s := bufio.NewScanner(out)
		for s.Scan() {
			lines <- s.Text()
		}
	}()
	wait := func(what string) string {
		for {
			select {
			case l := <-lines:
				if strings.HasPrefix(l, what) {
					return l
				}
			case <-time.After(3 * time.Minute):
				panic("the test peer never said " + what)
			}
		}
	}
	wait("READY")
	c, k, _ := peer.NewIdentity()
	id, _ = peer.LoadIdentity(c, k)
	stranger := peer.NewClient(id, "", func(bool) (string, error) { return addr, nil })
	if _, err := stranger.List("/"); err == nil {
		panic("an unpaired PC got in")
	}
	var code string
	p, err := peer.Pair(id, addr, "Test PC \U0001F4BB", func(p peer.Peer, c string) bool { code = c; return true })
	if err != nil || p == nil {
		panic(fmt.Sprint("pairing: ", p, err))
	}
	if l := wait("CODE"); l != "CODE "+code+" Test PC \U0001F4BB" || p.Name != "Test phone \U0001F4F1" {
		panic("codes or names differ: " + l + " / " + code + " / " + p.Name)
	}
	wait("PAIRED")
	fp = p.Fingerprint
	client = peer.NewClient(id, fp, func(bool) (string, error) { return addr, nil })
	r := m.Run()
	cmd.Process.Kill()
	if runtime.GOOS == "windows" {
		exec.Command("taskkill", "/F", "/IM", "java.exe").Run()
	} else {
		exec.Command("pkill", "-f", "TestPeerKt").Run()
	}
	os.Exit(r)
}

const top = "/Internal storage"

func disk(p string) string { return filepath.Join(work, "phone", filepath.FromSlash(p)) }
func fresh(t *testing.T) *Drive {
	os.RemoveAll(disk(""))
	os.MkdirAll(disk(""), 0o755)
	os.WriteFile(filepath.Join(work, "control"), []byte("FULL"), 0o644)
	d := New(client, t.TempDir(), t.TempDir())
	d.Lost = func(p, k string, err error) { t.Errorf("lost %s (%s): %v", p, k, err) }
	return d
}
func ok(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}
func same(t *testing.T, p string, want []byte) {
	t.Helper()
	got, err := os.ReadFile(disk(p))
	ok(t, err)
	if !bytes.Equal(got, want) {
		t.Fatalf("%s: %d bytes on the device, wanted %d", p, len(got), len(want))
	}
}
func noise(n int) []byte { b := make([]byte, n); rand.New(rand.NewSource(int64(n))).Read(b); return b }

func TestWrongDeviceIsRefused(t *testing.T) {
	c := peer.NewClient(id, strings.Repeat("0", 64), func(bool) (string, error) { return addr, nil })
	if _, err := c.List("/"); err == nil {
		t.Fatal("talked to a device with the wrong key")
	}
}

func TestCopyInOrder(t *testing.T) {
	d := fresh(t)
	data := noise(40_000_123)
	f, err := d.Create(top + "/Ünï 📷.bin")
	ok(t, err)
	ok(t, f.Truncate(int64(len(data)))) // Explorer sets the full size first
	for o := 0; o < len(data); o += 1 << 20 {
		_, err := f.WriteAt(data[o:min(o+1<<20, len(data))], int64(o))
		ok(t, err)
	}
	when := time.UnixMilli(1_600_000_000_000)
	ok(t, d.SetModified(top+"/Ünï 📷.bin", when))
	if l, _ := d.ReadDir(top); len(l) != 1 || l[0].Size != int64(len(data)) {
		t.Fatal("not visible while copying", l)
	}
	ok(t, f.Close())
	same(t, "Ünï 📷.bin", data)
	if i, _ := os.Stat(disk("Ünï 📷.bin")); !i.ModTime().Equal(when) {
		t.Fatal("date lost", i.ModTime())
	}
	g, err := d.Open(strings.ToUpper(top) + "/Ünï 📷.bin")
	ok(t, err)
	var got []byte
	for b := make([]byte, 100_000); ; {
		n, err := g.ReadAt(b, int64(len(got)))
		ok(t, err)
		if n == 0 {
			break
		}
		got = append(got, b[:n]...)
	}
	if !bytes.Equal(got, data) {
		t.Fatal("read back differs", len(got))
	}
	ok(t, g.Close())
}

func TestAnyOrderAndOverwrites(t *testing.T) {
	d := fresh(t)
	r := rand.New(rand.NewSource(9))
	for round := range 6 {
		want := noise(3_000_000)
		f, err := d.Create(fmt.Sprintf("%s/r%d", top, round))
		ok(t, err)
		var parts []int
		for o := 0; o < len(want); o += 64 * 1024 {
			parts = append(parts, o)
		}
		r.Shuffle(len(parts), func(i, j int) { parts[i], parts[j] = parts[j], parts[i] })
		var w sync.WaitGroup
		for _, o := range parts {
			w.Add(1)
			go func() {
				defer w.Done()
				if _, err := f.WriteAt(want[o:min(o+64*1024, len(want))], int64(o)); err != nil {
					t.Error(err)
				}
			}()
		}
		w.Wait()
		time.Sleep(20 * time.Millisecond) // let some of it be sent
		copy(want[5:], "changed after it was sent")
		_, err = f.WriteAt([]byte("changed after it was sent"), 5)
		ok(t, err)
		if round%2 == 0 {
			ok(t, f.Truncate(1_234_567))
			want = want[:1_234_567]
		}
		b := make([]byte, 40)
		f.ReadAt(b, 0)
		if !bytes.Equal(b, want[:40]) {
			t.Fatal("can't read own writes")
		}
		ok(t, f.Close())
		same(t, fmt.Sprintf("r%d", round), want)
	}
}

func TestEditExisting(t *testing.T) {
	d := fresh(t)
	data := noise(2_500_000)
	os.WriteFile(disk("e"), data, 0o644)
	f, err := d.Open(top + "/e")
	ok(t, err)
	_, err = f.WriteAt([]byte("middle"), 2_000_000)
	ok(t, err)
	ok(t, f.Sync())
	copy(data[2_000_000:], "middle")
	same(t, "e", data)
	_, err = f.WriteAt([]byte("tail"), int64(len(data)))
	ok(t, err)
	ok(t, f.Close())
	same(t, "e", append(data, "tail"...))
	g, err := d.Create(top + "/e")
	ok(t, err)
	ok(t, g.Close())
	same(t, "e", nil)
	h, _ := d.Create(top + "/holes")
	ok(t, h.Truncate(300_000))
	h.WriteAt([]byte("x"), 200_000)
	ok(t, h.Close())
	want := make([]byte, 300_000)
	want[200_000] = 'x'
	same(t, "holes", want)
}

func TestSaveOverOldFile(t *testing.T) {
	d := fresh(t)
	os.WriteFile(disk("doc.txt"), []byte("old"), 0o644)
	f, _ := d.Create(top + "/~tmp")
	f.WriteAt([]byte("new words"), 0)
	ok(t, d.Rename(top+"/~tmp", top+"/doc.txt")) // still open
	ok(t, f.Close())
	same(t, "doc.txt", []byte("new words"))
	if l, _ := os.ReadDir(disk("")); len(l) != 1 {
		t.Fatal("left something behind", l)
	}
	ok(t, d.Mkdir(top+"/dir"))
	if err := d.Rename(top+"/doc.txt", top+"/dir"); !errors.Is(err, ErrExist) {
		t.Fatal("replaced a folder", err)
	}
	g, _ := d.Create(top + "/dir/in")
	g.WriteAt([]byte("1"), 0)
	ok(t, d.Rename(top+"/dir", top+"/moved"))
	g.WriteAt([]byte("2"), 1)
	ok(t, g.Close())
	same(t, "moved/in", []byte("12"))
}

func TestSpelling(t *testing.T) {
	d := fresh(t)
	os.MkdirAll(disk("Camera Roll"), 0o755)
	os.WriteFile(disk("Camera Roll/Été.JPG"), nil, 0o644)
	if s, err := d.Spelling("/INTERNAL STORAGE/camera roll/ÉTÉ.jpg"); err != nil || s != top+"/Camera Roll/Été.JPG" {
		t.Fatal(s, err)
	}
	if s, _ := d.Spelling("/"); s != "/" {
		t.Fatal(s)
	}
}

func TestDeletes(t *testing.T) {
	d := fresh(t)
	ok(t, d.Mkdir(top+"/a"))
	if err := d.Mkdir(top + "/a"); !errors.Is(err, ErrExist) {
		t.Fatal(err)
	}
	f, _ := d.Create(top + "/a/x")
	f.WriteAt([]byte("x"), 0)
	if err := d.Rmdir(top + "/a"); !errors.Is(err, ErrNotEmpty) {
		t.Fatal(err)
	}
	ok(t, d.Remove(top+"/a/x")) // while open and never delivered
	ok(t, f.Close())
	time.Sleep(100 * time.Millisecond)
	ok(t, d.Rmdir(top+"/a"))
	if _, err := d.Stat(top + "/a"); !errors.Is(err, ErrNotExist) {
		t.Fatal(err)
	}
	if _, err := d.Stat(top + "/no/such/place"); !errors.Is(err, ErrNotExist) {
		t.Fatal(err)
	}
	if err := d.Mkdir("/Nowhere"); err == nil {
		t.Fatal("made a folder beside the storages")
	}
}

func TestReadOnlyDevice(t *testing.T) {
	d := fresh(t)
	os.WriteFile(disk("a"), []byte("keep"), 0o644)
	os.WriteFile(filepath.Join(work, "control"), []byte("READ"), 0o644)
	for what, err := range map[string]error{
		"create": func() error { _, err := d.Create(top + "/b"); return err }(), "mkdir": d.Mkdir(top + "/c"), "delete": d.Remove(top + "/a"), "rename": d.Rename(top+"/a", top+"/z"),
		"edit": func() error {
			f, _ := d.Open(top + "/a")
			defer f.Close()
			_, err := f.WriteAt([]byte("no"), 0)
			return err
		}(),
	} {
		if !errors.Is(err, ErrDenied) {
			t.Errorf("%s: %v", what, err)
		}
	}
	same(t, "a", []byte("keep"))
	if n, _ := os.ReadDir(disk("")); len(n) != 1 {
		t.Fatal(n)
	}
}

func TestLostDeviceKeepsTheFile(t *testing.T) {
	d := fresh(t)
	kept := ""
	d.Lost = func(p, k string, err error) { kept = k }
	f, err := d.Create(top + "/report.txt")
	ok(t, err)
	f.WriteAt([]byte("hours of work"), 0)
	os.WriteFile(filepath.Join(work, "control"), []byte("NONE"), 0o644)
	if f.Close() == nil {
		t.Fatal("claimed it was delivered")
	}
	if b, _ := os.ReadFile(kept); string(b) != "hours of work" {
		t.Fatal("contents lost", kept)
	}
}

func TestSpaceAndJumpingAround(t *testing.T) {
	d := fresh(t)
	if total, free := d.Space(); total <= 0 || free <= 0 || free > total {
		t.Fatal(total, free)
	}
	data := noise(20_000_000)
	os.WriteFile(disk("v"), data, 0o644)
	f, err := d.Open(top + "/v")
	ok(t, err)
	defer f.Close()
	r := rand.New(rand.NewSource(4))
	for range 200 {
		o, n := r.Intn(len(data)), 1+r.Intn(700_000)
		b := make([]byte, n)
		k, err := f.ReadAt(b, int64(o))
		ok(t, err)
		if want := data[o:min(o+n, len(data))]; !bytes.Equal(b[:k], want) {
			t.Fatal("wrong bytes at", o, n, k)
		}
	}
}

func TestPatchABigFile(t *testing.T) {
	d := fresh(t)
	data := noise(80 << 20)
	os.WriteFile(disk("big"), data, 0o644)
	for i, off := range []int{50 << 20, 100, 79 << 20} {
		f, err := d.Open(top + "/big")
		ok(t, err)
		_, err = f.WriteAt([]byte{1, 2, 3, byte(i)}, int64(off))
		ok(t, err)
		ok(t, f.Close())
		copy(data[off:], []byte{1, 2, 3, byte(i)})
		same(t, "big", data)
	}
}
