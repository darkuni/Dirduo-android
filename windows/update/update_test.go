package update

import (
	"bytes"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"math/big"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestOrder(t *testing.T) {
	order := []string{"0.0.9", "0.1.0-alpha", "0.1.0-beta", "0.1.0-beta.2", "0.1.0-beta.10", "0.1.0-rc.1", "0.1.0", "0.1.1", "0.2.0-beta.1", "0.10.0", "1.0.0"}
	for i, a := range order {
		for j, b := range order {
			if Newer(a, b) != (i > j) {
				t.Errorf("Newer(%s, %s)", a, b)
			}
		}
	}
	for _, bad := range []string{"", "1", "1.2", "v1.2.3", "1.2.3-", "1.2.3/../x", "1.2.3-a..b", "1.2.3\n", "99999999999.1.1"} {
		if Valid(bad) || Newer(bad, "0.0.1") || Newer("9.9.9", bad) {
			t.Errorf("took %q for a version", bad)
		}
	}
}

func TestPick(t *testing.T) {
	var l []release
	add := func(tag string, pre, draft bool, assets ...string) {
		r := map[string]any{"tag_name": tag, "prerelease": pre, "draft": draft}
		var as []map[string]string
		for _, a := range assets {
			as = append(as, map[string]string{"name": a, "state": "uploaded"})
		}
		r["assets"] = as
		b, _ := json.Marshal(r)
		var x release
		json.Unmarshal(b, &x)
		l = append(l, x)
	}
	full := func(v string) []string { return []string{fileName(v), fileName(v) + ".sig", "DirDuo-" + v + ".apk"} }
	add("test-build", true, false, "DirDuoDrive.exe")
	add("v0.3.0", false, true, full("0.3.0")...)
	add("v0.2.1", false, false, fileName("0.2.1")) // still uploading
	add("v0.2.0-beta.2", true, false, full("0.2.0-beta.2")...)
	add("v0.1.0", false, false, full("0.1.0")...)
	add("v0.1.0-beta.3", true, false, full("0.1.0-beta.3")...)
	for _, c := range []struct {
		now   string
		betas bool
		want  string
	}{{"0.1.0-beta.3", true, "0.2.0-beta.2"}, {"0.1.0-beta.3", false, "0.1.0"}, {"0.1.0", false, ""}, {"0.2.0-beta.2", true, ""}, {"0.2.0", true, ""}} {
		if got := pick(l, c.now, c.betas); got != c.want {
			t.Errorf("from %s betas %v: got %q, want %q", c.now, c.betas, got, c.want)
		}
	}
}

// The certificate built in has to be the one the README promises.
func TestSigner(t *testing.T) {
	h := sha256.Sum256(signerCert)
	readme, err := os.ReadFile("../../README.md")
	if err != nil || !strings.Contains(string(readme), hex.EncodeToString(h[:])) {
		t.Fatal("not the published fingerprint", err)
	}
	c, err := x509.ParseCertificate(signerCert)
	if err != nil || c.PublicKey.(*rsa.PublicKey).N.BitLen() != 4096 {
		t.Fatal(err)
	}
}

func TestDownloadAndSwap(t *testing.T) {
	key, _ := rsa.GenerateKey(rand.Reader, 2048)
	tpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "t"}, NotAfter: time.Now().Add(time.Hour)}
	der, _ := x509.CreateCertificate(rand.Reader, tpl, tpl, &key.PublicKey, key)
	sign := func(v string, body []byte) []byte {
		s := sha256.Sum256(body)
		h := sha256.Sum256(Message(v, s[:]))
		b, _ := rsa.SignPKCS1v15(nil, key, crypto.SHA256, h[:])
		return b
	}
	body := bytes.Repeat([]byte("new program "), 60000)
	files := map[string][]byte{}
	put := func(v string, b, sig []byte) {
		files["/v"+v+"/"+fileName(v)], files["/v"+v+"/"+fileName(v)+".sig"] = b, sig
	}
	put("1.0.0", body, sign("1.0.0", body))
	put("1.0.1", append([]byte("x"), body...), sign("1.0.1", body)) // changed after signing
	put("1.0.2", body, sign("1.0.0", body))                         // an old one under a new name
	put("1.0.3", body, []byte("junk"))
	files["/v1.0.4/"+fileName("1.0.4")] = body // no signature at all
	files["/feed"] = []byte(`[{"tag_name":"v1.0.0","assets":[{"name":"DirDuoDrive-1.0.0.exe","state":"uploaded"},{"name":"DirDuoDrive-1.0.0.exe.sig","state":"uploaded"}]}]`)
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if b, ok := files[r.URL.Path]; ok {
			w.Header().Set("Content-Length", strconv.Itoa(len(b)))
			w.Write(b)
		} else {
			http.NotFound(w, r)
		}
	}))
	defer s.Close()
	f0, f1, f2 := Feed, Files, testSigner
	defer func() { Feed, Files, testSigner = f0, f1, f2 }()
	Feed, Files, testSigner = s.URL+"/feed", s.URL+"/", base64.StdEncoding.EncodeToString(der)

	if v, err := Check("0.9.0", false); v != "1.0.0" || err != nil {
		t.Fatal(v, err)
	}
	dir := t.TempDir()
	fresh := filepath.Join(dir, "fresh")
	for _, v := range []string{"1.0.1", "1.0.2", "1.0.3", "1.0.4", "../1.0.0"} {
		if err := Download(v, fresh, func(int) {}); err == nil {
			t.Errorf("accepted %s", v)
		}
		if _, err := os.Stat(fresh); err == nil {
			t.Errorf("left a bad download behind: %s", v)
		}
	}
	last := 0
	if err := Download("1.0.0", fresh, func(p int) { last = p }); err != nil {
		t.Fatal(err)
	}
	if last != 100 {
		t.Error("progress stopped at", last)
	}
	testSigner = "" // the real key never signed this
	if Download("1.0.0", filepath.Join(dir, "other"), func(int) {}) == nil {
		t.Error("the built-in key accepted a stranger's file")
	}

	exe := filepath.Join(dir, "DirDuo.exe")
	os.WriteFile(exe, []byte("old program"), 0o755)
	is := func(want []byte) {
		t.Helper()
		if b, _ := os.ReadFile(exe); !bytes.Equal(b, want) {
			t.Errorf("wrong program in place: %.20q", b)
		}
	}
	undo, err := Swap(exe, fresh)
	if err != nil {
		t.Fatal(err)
	}
	is(body)
	undo()
	is([]byte("old program"))
	if _, err = Swap(exe, fresh); err != nil {
		t.Fatal(err)
	}
	CleanUp(exe)
	is(body)
	if l, _ := filepath.Glob(exe + ".*"); len(l) != 0 {
		t.Error("leftovers", l)
	}
	if _, err := Swap(exe, filepath.Join(dir, "missing")); err == nil {
		t.Error("swapped in nothing")
	}
	is(body)
}
