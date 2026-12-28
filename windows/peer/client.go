package peer

import (
	"bufio"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"strings"
	"sync"
	"time"
	"unicode"
)

// NewIdentity makes this PC's permanent key and self-signed certificate.
func NewIdentity() (cert, key []byte, err error) {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, nil, err
	}
	t := &x509.Certificate{SerialNumber: big.NewInt(time.Now().UnixNano()), Subject: pkix.Name{CommonName: "DirDuo"},
		NotBefore: time.Unix(0, 0), NotAfter: time.Date(2100, 1, 1, 0, 0, 0, 0, time.UTC)}
	if cert, err = x509.CreateCertificate(rand.Reader, t, t, &k.PublicKey, k); err != nil {
		return nil, nil, err
	}
	key, err = x509.MarshalPKCS8PrivateKey(k)
	return cert, key, err
}

func LoadIdentity(cert, key []byte) (tls.Certificate, error) {
	k, err := x509.ParsePKCS8PrivateKey(key)
	if err != nil {
		return tls.Certificate{}, err
	}
	return tls.Certificate{Certificate: [][]byte{cert}, PrivateKey: k}, nil
}

func Fingerprint(cert []byte) string { h := sha256.Sum256(cert); return hex.EncodeToString(h[:]) }

type conn struct {
	wire
	c    *tls.Conn
	fp   string
	idle time.Time
}

var errWrongDevice = errors.New("a different device answered at that address")

// dial finishes the TLS handshake. There's no certificate authority between a PC and a phone, so instead of a
// chain check the certificate itself has to be the one seen at pairing. want is empty only while pairing.
func dial(id tls.Certificate, addr, want string) (*conn, error) {
	n, err := net.DialTimeout("tcp", addr, 5*time.Second)
	if err != nil {
		return nil, err
	}
	var fp string
	t := tls.Client(n, &tls.Config{
		MinVersion:         tls.VersionTLS12,
		InsecureSkipVerify: true, // replaced by the check below
		VerifyConnection: func(s tls.ConnectionState) error {
			if len(s.PeerCertificates) == 0 {
				return errors.New("the device showed no certificate")
			}
			fp = Fingerprint(s.PeerCertificates[0].Raw)
			if want != "" && fp != want {
				return errWrongDevice
			}
			return nil
		},
		GetClientCertificate: func(*tls.CertificateRequestInfo) (*tls.Certificate, error) { return &id, nil },
	})
	t.SetDeadline(time.Now().Add(15 * time.Second))
	if err := t.Handshake(); err != nil {
		n.Close()
		return nil, err
	}
	t.SetDeadline(time.Time{})
	return &conn{wire: wire{bufio.NewReaderSize(t, chunk), bufio.NewWriterSize(t, chunk)}, c: t, fp: fp}, nil
}

type Peer struct{ Fingerprint, Name string }

func commitment(nonce []byte) []byte {
	h := sha256.New()
	h.Write([]byte("dirduo-commit"))
	h.Write(nonce)
	return h.Sum(nil)
}

func pairingCode(clientFp, serverFp string, clientNonce, serverNonce []byte) string {
	h := sha256.New()
	h.Write([]byte("dirduo-pair-v1" + clientFp + serverFp))
	h.Write(clientNonce)
	h.Write(serverNonce)
	var b [8]byte
	copy(b[1:], h.Sum(nil)[:7])
	return fmt.Sprintf("%06d", binary.BigEndian.Uint64(b[:])%1_000_000)
}

func cleanName(s string) string {
	r := []rune(strings.TrimSpace(strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return -1
		}
		return r
	}, s)))
	if len(r) > 48 {
		r = r[:48]
	}
	if len(r) == 0 {
		return "Unnamed device"
	}
	return string(r)
}

// Pair shows the same six digits on both sides. It returns nil without an error when either person said no.
func Pair(id tls.Certificate, addr, myName string, confirm func(p Peer, code string) bool) (*Peer, error) {
	c, err := dial(id, addr, "")
	if err != nil {
		return nil, err
	}
	defer c.c.Close()
	c.c.SetDeadline(time.Now().Add(30 * time.Second))
	mine := make([]byte, 32)
	rand.Read(mine)
	c.u8(opPair)
	c.str(myName)
	c.w.Write(commitment(mine))
	if err := c.w.Flush(); err != nil {
		return nil, err
	}
	if err := c.ok(); err != nil {
		return nil, err
	}
	theirs := make([]byte, 32)
	if _, err := io.ReadFull(c.r, theirs); err != nil {
		return nil, err
	}
	name, err := c.readStr()
	if err != nil {
		return nil, err
	}
	c.w.Write(mine)
	if err := c.w.Flush(); err != nil {
		return nil, err
	}
	p := &Peer{c.fp, cleanName(name)}
	c.c.SetDeadline(time.Now().Add(2 * time.Minute))
	yes := confirm(*p, pairingCode(Fingerprint(id.Certificate[0]), c.fp, mine, theirs))
	c.boolean(yes)
	if err := c.w.Flush(); err != nil {
		return nil, err
	}
	other, err := c.readBool()
	if err != nil {
		return nil, errors.New("the other device didn't answer")
	}
	if !yes || !other {
		return nil, nil
	}
	return p, nil
}

type Entry struct {
	Name     string
	Dir      bool
	Size     int64
	Modified time.Time
}

// Client talks to one paired device. Safe for use from many goroutines.
type Client struct {
	id     tls.Certificate
	fp     string
	find   func(again bool) (string, error)
	mu     sync.Mutex
	free   []*conn
	slots  chan struct{}
	closed bool
}

// NewClient takes find, which returns the device's address; again is true when the last one didn't work.
func NewClient(id tls.Certificate, fingerprint string, find func(again bool) (string, error)) *Client {
	return &Client{id: id, fp: fingerprint, find: find, slots: make(chan struct{}, 12)}
}

func (c *Client) take() (*conn, bool, error) {
	c.slots <- struct{}{}
	c.mu.Lock()
	for len(c.free) > 0 {
		x := c.free[len(c.free)-1]
		c.free = c.free[:len(c.free)-1]
		if time.Since(x.idle) < 20*time.Second {
			c.mu.Unlock()
			return x, true, nil
		}
		x.c.Close()
	}
	closed := c.closed
	c.mu.Unlock()
	if closed {
		<-c.slots
		return nil, false, net.ErrClosed
	}
	var last error
	for _, again := range []bool{false, true} {
		addr, err := c.find(again)
		if err == nil {
			var x *conn
			if x, err = dial(c.id, addr, c.fp); err == nil {
				return x, false, nil
			}
		}
		last = err
	}
	<-c.slots
	return nil, false, last
}

func (c *Client) give(x *conn) {
	x.c.SetDeadline(time.Time{})
	x.idle = time.Now()
	c.mu.Lock()
	if c.closed {
		x.c.Close()
	} else {
		c.free = append(c.free, x)
	}
	c.mu.Unlock()
	<-c.slots
}

func (c *Client) drop(x *conn) { x.c.Close(); <-c.slots }

func (c *Client) Close() {
	c.mu.Lock()
	c.closed = true
	for _, x := range c.free {
		x.c.Close()
	}
	c.free = nil
	c.mu.Unlock()
}

// call sends one request. A connection from the pool may have died quietly, so repeatable requests get a fresh one.
func (c *Client) call(op byte, path string, repeatable bool, args func(*conn) error, reply func(*conn) error) error {
	for {
		x, reused, err := c.take()
		if err != nil {
			return err
		}
		x.c.SetDeadline(time.Now().Add(30 * time.Second))
		x.u8(op)
		err = x.str(path)
		if err == nil && args != nil {
			err = args(x)
		}
		if err == nil {
			err = x.w.Flush()
		}
		if err == nil {
			err = x.ok()
		}
		if err == nil && reply != nil {
			err = reply(x)
		}
		var no *Refused
		if err == nil || (errors.As(err, &no) && op < opBlock) {
			c.give(x)
			return err
		}
		c.drop(x)
		if errors.As(err, &no) || !reused || !repeatable {
			return err
		}
	}
}

func (x *conn) entry(name string) (e Entry, err error) {
	e.Name = name
	if e.Dir, err = x.readBool(); err != nil {
		return
	}
	if e.Size, err = x.readI64(); err != nil {
		return
	}
	var ms int64
	ms, err = x.readI64()
	e.Modified = time.UnixMilli(ms)
	return
}

func safeName(n string) bool {
	return n != "" && n != "." && n != ".." && !strings.ContainsAny(n, "/\\\x00")
}

func (c *Client) List(path string) (out []Entry, err error) {
	err = c.call(opList, path, true, nil, func(x *conn) error {
		n, err := x.readI32()
		if err != nil || n < 0 || n > 2_000_000 {
			return errors.Join(err, errors.New("bad list from the device"))
		}
		out = nil
		for ; n > 0; n-- {
			name, err := x.readStr()
			if err != nil {
				return err
			}
			e, err := x.entry(name)
			if err != nil {
				return err
			}
			if safeName(name) {
				out = append(out, e)
			}
		}
		return nil
	})
	return
}

// Stat returns nil when there's nothing at path.
func (c *Client) Stat(path string) (out *Entry, err error) {
	err = c.call(opStat, path, true, nil, func(x *conn) error {
		there, err := x.readBool()
		if err != nil || !there {
			return err
		}
		if _, err = x.readStr(); err != nil {
			return err
		}
		e, err := x.entry(path[strings.LastIndexByte(path, '/')+1:])
		out = &e
		return err
	})
	return
}

func (c *Client) Block(path string, off int64, n int) (out []byte, err error) {
	err = c.call(opBlock, path, true, func(x *conn) error { x.i64(off); x.i32(int32(n)); return nil }, func(x *conn) error {
		got, err := x.readI32()
		if err != nil || got < 0 || int(got) > n {
			return errors.Join(err, errors.New("bad block from the device"))
		}
		out = make([]byte, got)
		_, err = io.ReadFull(x.r, out)
		return err
	})
	return
}

func (c *Client) Space(path string) (total, free int64, err error) {
	err = c.call(opSpace, path, true, nil, func(x *conn) (err error) {
		if total, err = x.readI64(); err == nil {
			free, err = x.readI64()
		}
		return
	})
	return
}

func (c *Client) Mkdir(path string) error  { return c.call(opMkdir, path, true, nil, nil) }
func (c *Client) Delete(path string) error { return c.call(opDelete, path, false, nil, nil) }
func (c *Client) Rename(from, to string) error {
	return c.call(opRename, from, false, func(x *conn) error { return x.str(to) }, nil)
}
func (c *Client) SetModified(path string, t time.Time) error {
	return c.call(opSetModified, path, true, func(x *conn) error { x.i64(t.UnixMilli()); return nil }, nil)
}

// Upload is one file on its way. Nothing appears under its real name until Commit succeeds.
type Upload struct {
	c    *Client
	x    *conn
	done bool
}

func (c *Client) Upload(path string) (*Upload, error) {
	for {
		x, reused, err := c.take()
		if err != nil {
			return nil, err
		}
		x.c.SetDeadline(time.Now().Add(30 * time.Second))
		x.u8(opWrite)
		if err = x.str(path); err == nil {
			err = x.w.Flush()
		}
		if err == nil {
			err = x.ok()
		}
		var no *Refused
		if err == nil {
			return &Upload{c: c, x: x}, nil
		} else if errors.As(err, &no) {
			c.give(x)
			return nil, err
		}
		c.drop(x)
		if !reused {
			return nil, err
		}
	}
}

func (u *Upload) Write(b []byte) (int, error) {
	total := len(b)
	for len(b) > 0 {
		n := min(len(b), chunk)
		u.x.c.SetDeadline(time.Now().Add(60 * time.Second))
		u.x.i32(int32(n))
		if _, err := u.x.w.Write(b[:n]); err != nil {
			return 0, err
		}
		b = b[n:]
	}
	return total, nil
}

func (u *Upload) Commit() error {
	if u.done {
		return errors.New("already finished")
	}
	u.done = true
	u.x.c.SetDeadline(time.Now().Add(60 * time.Second))
	u.x.i32(0)
	err := u.x.w.Flush()
	if err == nil {
		err = u.x.ok()
	}
	var no *Refused
	if err == nil || errors.As(err, &no) {
		u.c.give(u.x)
	} else {
		u.c.drop(u.x)
	}
	return err
}

func (u *Upload) Abort() {
	if !u.done {
		u.done = true
		u.c.drop(u.x)
	}
}
