// Package peer is the PC side of DirDuo's device pairing: the same protocol the Android app speaks.
package peer

import (
	"bufio"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"unicode/utf16"
	"unicode/utf8"
)

const (
	opPair        = 1
	opList        = 2
	opStat        = 3
	opWrite       = 5
	opMkdir       = 6
	opDelete      = 7
	opRename      = 8
	opSetModified = 9
	opBlock       = 10
	opSpace       = 11

	chunk    = 128 * 1024
	MaxBlock = 1024 * 1024
)

// Refused is the device answering "no", with its reason. The connection is still good.
type Refused struct{ Reason string }

func (r *Refused) Error() string { return r.Reason }

type wire struct {
	r *bufio.Reader
	w *bufio.Writer
}

func (c *wire) u8(v byte)   { c.w.WriteByte(v) }
func (c *wire) i32(v int32) { binary.Write(c.w, binary.BigEndian, v) }
func (c *wire) i64(v int64) { binary.Write(c.w, binary.BigEndian, v) }
func (c *wire) boolean(v bool) {
	if v {
		c.u8(1)
	} else {
		c.u8(0)
	}
}

// str writes Java's "modified UTF-8": zero and everything past U+FFFF are spelled differently from normal UTF-8.
func (c *wire) str(s string) error {
	b := encodeJava(s)
	if len(b) > 65535 {
		return errors.New("name too long")
	}
	binary.Write(c.w, binary.BigEndian, uint16(len(b)))
	_, err := c.w.Write(b)
	return err
}

func encodeJava(s string) []byte {
	out := make([]byte, 0, len(s))
	for _, u := range utf16.Encode([]rune(s)) {
		switch {
		case u != 0 && u < 0x80:
			out = append(out, byte(u))
		case u < 0x800:
			out = append(out, 0xc0|byte(u>>6), 0x80|byte(u&0x3f))
		default:
			out = append(out, 0xe0|byte(u>>12), 0x80|byte(u>>6&0x3f), 0x80|byte(u&0x3f))
		}
	}
	return out
}

func decodeJava(b []byte) (string, error) {
	u := make([]uint16, 0, len(b))
	bad := errors.New("unreadable text from the device")
	for i := 0; i < len(b); {
		c := b[i]
		switch {
		case c < 0x80:
			u = append(u, uint16(c))
			i++
		case c>>5 == 6 && i+1 < len(b):
			u = append(u, uint16(c&0x1f)<<6|uint16(b[i+1]&0x3f))
			i += 2
		case c>>4 == 14 && i+2 < len(b):
			u = append(u, uint16(c&0x0f)<<12|uint16(b[i+1]&0x3f)<<6|uint16(b[i+2]&0x3f))
			i += 3
		default:
			return "", bad
		}
	}
	s := string(utf16.Decode(u))
	if !utf8.ValidString(s) {
		return "", bad
	}
	return s, nil
}

func (c *wire) readU8() (byte, error) { return c.r.ReadByte() }
func (c *wire) readBool() (bool, error) {
	b, err := c.r.ReadByte()
	return b != 0, err
}
func (c *wire) readI32() (v int32, err error) { err = binary.Read(c.r, binary.BigEndian, &v); return }
func (c *wire) readI64() (v int64, err error) { err = binary.Read(c.r, binary.BigEndian, &v); return }
func (c *wire) readStr() (string, error) {
	var n uint16
	if err := binary.Read(c.r, binary.BigEndian, &n); err != nil {
		return "", err
	}
	b := make([]byte, n)
	if _, err := io.ReadFull(c.r, b); err != nil {
		return "", err
	}
	return decodeJava(b)
}

// ok reads the one-byte verdict that starts every reply.
func (c *wire) ok() error {
	b, err := c.readU8()
	if err != nil {
		return fmt.Errorf("the device hung up: %w", err)
	}
	if b == 0 {
		return nil
	}
	why, err := c.readStr()
	if err != nil {
		return err
	}
	return &Refused{why}
}
