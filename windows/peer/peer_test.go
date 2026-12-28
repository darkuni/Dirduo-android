package peer

import (
	"bytes"
	"encoding/binary"
	"math/rand"
	"strings"
	"testing"
)

func TestJavaText(t *testing.T) {
	for _, s := range []string{"", "plain", "é日本", "a\x00b", "📷 x"} {
		b := encodeJava(s)
		if got, err := decodeJava(b); err != nil || got != s {
			t.Errorf("%q became %q %v", s, got, err)
		}
		if bytes.IndexByte(b, 0) >= 0 {
			t.Error("raw zero")
		}
	}
	if len(encodeJava("📷")) != 6 {
		t.Error("Java writes this one as two halves")
	}
}

func answer(fp string) []byte {
	m := []byte{0, 0, 0x84, 0, 0, 0, 0, 3, 0, 0, 0, 0}
	name := func(s string) (b []byte) {
		for _, l := range strings.Split(s, ".") {
			b = append(append(b, byte(len(l))), l...)
		}
		return append(b, 0)
	}
	rec := func(n []byte, kind uint16, data []byte) {
		m = append(m, n...)
		m = binary.BigEndian.AppendUint16(m, kind)
		m = append(m, 0x80, 1, 0, 0, 0, 60)
		m = append(binary.BigEndian.AppendUint16(m, uint16(len(data))), data...)
	}
	at := len(m)
	inst := append([]byte("\x0bDirDuo-1234"), 0xc0, byte(at)) // points back at the service name
	rec(name(service), 12, inst)
	rec(inst, 33, append([]byte{0, 0, 0, 0, 0x21, 0xef}, name("Android.local")...))
	rec(inst, 16, append(append([]byte{byte(3 + len(fp))}, "fp="+fp...), "\x05n=Tab"...))
	return m
}

func TestReadsAnAnnouncement(t *testing.T) {
	fp := strings.Repeat("ab", 32)
	out := map[string]*instance{}
	if err := parseDNS(answer(fp), out); err != nil {
		t.Fatal(err)
	}
	i := out["dirduo-1234."+service]
	if len(out) != 1 || i == nil || i.port != 8687 || i.txt["fp"] != fp || i.txt["n"] != "Tab" {
		t.Fatalf("%+v %+v", out, i)
	}
}

func TestGarbageIsHarmless(t *testing.T) {
	r := rand.New(rand.NewSource(1))
	good := answer(strings.Repeat("cd", 32))
	for range 20000 {
		b := append([]byte{}, good[:r.Intn(len(good)+1)]...)
		for range r.Intn(6) {
			if len(b) > 0 {
				b[r.Intn(len(b))] = byte(r.Intn(256))
			}
		}
		parseDNS(b, map[string]*instance{})
	}
}
