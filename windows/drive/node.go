package drive

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"sync"
	"time"

	"dirduo.com/drive/peer"
)

func randomName() string { b := make([]byte, 8); rand.Read(b); return hex.EncodeToString(b) }

// node is one open file.
//
// Reading fetches blocks and keeps the recent ones. Writing goes to a temporary file on the PC, because programs
// write in any order they like and the device takes a file only from start to finish. While the writes do arrive in
// order, as in a copy, they're also sent on straight away, so the copy's progress is real and closing it is quick.
type node struct {
	d        *Drive
	refs     int // guarded by d.mu
	mu       sync.Mutex
	wake     *sync.Cond
	path     string // empty once deleted
	size     int64
	modified time.Time
	setTime  bool // modified was chosen by a program and has to survive the upload
	fresh    bool // doesn't exist on the device yet

	blocks map[int64]*block
	order  []int64
	next   int64 // the offset a straight-through reader would ask for

	spool *os.File
	dirty bool
	gaps  []span // written ranges past front
	front int64  // everything before this is written

	up      *peer.Upload
	sent    int64
	sending bool // the sender goroutine is running
	finish  bool // no more writes are coming; send through to the end
	upErr   error
	retried bool
}

type span struct{ a, b int64 }
type block struct {
	ready chan struct{}
	data  []byte
	err   error
}

func (n *node) where() string { n.mu.Lock(); defer n.mu.Unlock(); return n.path }
func (n *node) entry() peer.Entry {
	n.mu.Lock()
	defer n.mu.Unlock()
	return peer.Entry{Name: base(n.path), Size: n.size, Modified: n.modified}
}

func (n *node) touch(t time.Time) bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	if !n.dirty {
		return false
	}
	n.modified, n.setTime = t, true
	return true
}

// ---- reading

func (n *node) readAt(b []byte, off int64) (int, error) {
	n.mu.Lock()
	if off >= n.size {
		n.mu.Unlock()
		return 0, nil
	}
	if int64(len(b)) > n.size-off {
		b = b[:n.size-off]
	}
	if n.spool != nil {
		defer n.mu.Unlock()
		// The temporary file can be shorter than the size a program asked for; the rest reads as zeros.
		k, err := n.spool.ReadAt(b, off)
		if err == io.EOF {
			clear(b[k:])
			err = nil
		}
		return len(b), err
	}
	straight := off == n.next || off == 0
	n.next = off + int64(len(b))
	first, last := off/blockSize, (off+int64(len(b))-1)/blockSize
	want := make([]*block, 0, last-first+1)
	for i := first; i <= last; i++ {
		want = append(want, n.fetch(i))
	}
	if straight {
		for i := last + 1; i <= last+ahead && i*blockSize < n.size; i++ {
			n.fetch(i)
		}
	}
	n.mu.Unlock()
	done := 0
	for i, k := range want {
		<-k.ready
		if k.err != nil {
			return done, k.err
		}
		at := 0
		if i == 0 {
			at = int(off % blockSize)
		}
		if at >= len(k.data) {
			break // the file got shorter on the device
		}
		done += copy(b[done:], k.data[at:])
		if len(k.data) < blockSize {
			break
		}
	}
	return done, nil
}

// fetch needs n.mu held.
func (n *node) fetch(i int64) *block {
	if b := n.blocks[i]; b != nil {
		return b
	}
	if n.blocks == nil {
		n.blocks = map[int64]*block{}
	}
	b := &block{ready: make(chan struct{})}
	n.blocks[i] = b
	n.order = append(n.order, i)
	if len(n.order) > cached {
		delete(n.blocks, n.order[0])
		n.order = n.order[1:]
	}
	path := n.path
	go func() {
		b.data, b.err = n.d.c.Block(path, i*blockSize, blockSize)
		if b.err != nil { // the next read should try again, not repeat an old failure
			n.mu.Lock()
			if n.blocks[i] == b {
				delete(n.blocks, i)
			}
			n.mu.Unlock()
		}
		close(b.ready)
	}()
	return b
}

// ---- writing

// begin moves the file to its temporary copy. With empty set, what's on the device doesn't matter. Needs n.mu.
func (n *node) begin(empty bool) error {
	if n.spool == nil {
		os.MkdirAll(n.d.temp, 0o700)
		f, err := os.CreateTemp(n.d.temp, "send-*")
		if err != nil {
			return err
		}
		if !empty {
			for off := int64(0); off < n.size; {
				b, err := n.d.c.Block(n.path, off, peer.MaxBlock)
				if err == nil && len(b) == 0 {
					err = io.ErrUnexpectedEOF
				}
				if err == nil {
					_, err = f.WriteAt(b, off)
				}
				if err != nil {
					f.Close()
					os.Remove(f.Name())
					return err
				}
				off += int64(len(b))
			}
			n.front = n.size
		}
		n.spool = f
		n.blocks, n.order = nil, nil
	}
	if !n.dirty {
		n.dirty = true
		n.setTime = false
		n.retried = false
		n.upErr = nil
		// Starting the upload now is also how a read-only device gets to say no before anything is written.
		return n.startSending()
	}
	return nil
}

// startSending needs n.mu.
func (n *node) startSending() error {
	u, err := n.d.c.Upload(n.path)
	if err != nil {
		n.dirty = !n.fresh && n.dirty && !isRefusal(err)
		return err
	}
	n.up, n.sent, n.finish, n.upErr, n.sending = u, 0, false, nil, true
	go n.send(u)
	return nil
}

func isRefusal(err error) bool { var no *peer.Refused; return errors.As(err, &no) }

func (n *node) send(u *peer.Upload) {
	buf := make([]byte, 256*1024)
	n.mu.Lock()
	defer n.mu.Unlock()
	for {
		for n.up == u && !n.finish && n.front-n.sent < int64(len(buf)) {
			n.wake.Wait()
		}
		if n.up != u {
			return // rewound or thrown away; whoever did that owns the state now
		}
		end := n.front
		if n.finish {
			end = n.size
		}
		if n.sent == end {
			n.sending = false
			n.wake.Broadcast()
			return
		}
		b := buf[:min(int64(len(buf)), end-n.sent)]
		k, err := n.spool.ReadAt(b, n.sent)
		if err == io.EOF {
			clear(b[k:])
			err = nil
		}
		n.sent += int64(len(b))
		n.mu.Unlock()
		if err == nil {
			_, err = u.Write(b)
		}
		n.mu.Lock()
		if err != nil && n.up == u {
			u.Abort()
			n.up, n.sending, n.upErr = nil, false, err
			n.wake.Broadcast()
			return
		}
		n.wake.Broadcast()
	}
}

// rewind gives up on what was sent so far, because an already sent part changed. Needs n.mu.
func (n *node) rewind() {
	if n.up != nil {
		u := n.up
		n.up, n.sending = nil, false
		n.wake.Broadcast()
		go u.Abort()
	}
}

func (n *node) writeAt(b []byte, off int64) (int, error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.path == "" {
		return 0, ErrNotExist
	}
	if err := n.begin(false); err != nil {
		return 0, err
	}
	if n.up != nil && off < n.sent {
		n.rewind()
	}
	if _, err := n.spool.WriteAt(b, off); err != nil {
		return 0, err
	}
	end := off + int64(len(b))
	n.size = max(n.size, end)
	if !n.setTime {
		n.modified = time.Now()
	}
	n.wrote(off, end)
	n.wake.Broadcast()
	for n.up != nil && n.sending && n.front-n.sent > behind {
		n.wake.Wait()
	}
	if n.upErr != nil {
		// One dropped connection is Wi-Fi being Wi-Fi. A second in the same file is worth telling the program about.
		if n.retried {
			return 0, n.upErr
		}
		n.retried = true
		if err := n.startSending(); err != nil {
			n.upErr = err
			return 0, err
		}
	}
	return len(b), nil
}

// wrote moves front past everything written without a gap. Needs n.mu.
func (n *node) wrote(a, b int64) {
	if a > n.front {
		n.gaps = append(n.gaps, span{a, b})
		return
	}
	n.front = max(n.front, b)
	for again := true; again; {
		again = false
		for i, s := range n.gaps {
			if s.a <= n.front {
				n.front = max(n.front, s.b)
				n.gaps = append(n.gaps[:i], n.gaps[i+1:]...)
				again = true
				break
			}
		}
	}
}

func (n *node) truncate(size int64) error {
	n.mu.Lock()
	defer n.mu.Unlock()
	if size == n.size && (n.spool != nil || size > 0) {
		return nil
	}
	if n.path == "" {
		return ErrNotExist
	}
	if err := n.begin(size == 0); err != nil {
		return err
	}
	if n.up != nil && size < n.sent {
		n.rewind()
	}
	if size < n.size {
		if err := n.spool.Truncate(size); err != nil {
			return err
		}
		n.front = min(n.front, size)
		kept := n.gaps[:0]
		for _, s := range n.gaps {
			if s.b = min(s.b, size); s.a < s.b {
				kept = append(kept, s)
			}
		}
		n.gaps = kept
	}
	n.size = size
	return nil
}

// commit puts the finished file on the device.
func (n *node) commit() error {
	n.mu.Lock()
	defer n.mu.Unlock()
	if !n.dirty || n.path == "" {
		return nil
	}
	var err error
	for try := 0; try < 3; try++ {
		if try > 0 {
			n.mu.Unlock()
			time.Sleep(time.Duration(try) * 1500 * time.Millisecond)
			n.mu.Lock()
			if n.path == "" {
				return nil
			}
		}
		if n.up == nil {
			if err = n.startSending(); err != nil {
				n.dirty = true
				if isRefusal(err) {
					return err
				}
				continue
			}
		}
		n.finish = true
		n.wake.Broadcast()
		for n.sending {
			n.wake.Wait()
		}
		if n.up == nil {
			err = n.upErr
			if err == nil {
				err = io.ErrUnexpectedEOF
			}
			continue
		}
		u := n.up
		n.up = nil
		if err = u.Commit(); err == nil {
			break
		}
		if errors.Is(explain(err), ErrDenied) {
			return err
		} // any other "no" can pass, such as another app holding the old file for a moment
	}
	if err != nil {
		return err
	}
	n.dirty, n.fresh, n.upErr = false, false, nil
	if n.setTime {
		n.d.c.SetModified(n.path, n.modified) // the file is safe already; a wrong date isn't worth failing for
	}
	n.d.forget(parent(n.path))
	return nil
}

// discard is for a deleted file: nothing more gets sent. It reports whether the device has a copy to delete.
func (n *node) discard() bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.rewind()
	was := !n.fresh && n.path != ""
	n.path, n.dirty = "", false
	return was
}

func (n *node) drop() {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.rewind()
	if n.spool != nil {
		n.spool.Close()
		os.Remove(n.spool.Name())
		n.spool = nil
	}
}
