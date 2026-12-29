// Package update finds newer versions of DirDuo Drive on its GitHub releases page, and checks that what it
// downloads was signed by whoever signs DirDuo for Android. GitHub is trusted to deliver, never to decide:
// a file that isn't signed for exactly the version it claims to be doesn't get run.
package update

import (
	"context"
	"crypto"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	_ "embed"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// The public half of the signing key: the certificate inside every published APK.
//
//go:embed signer.der
var signerCert []byte

// Only test builds set these, with -ldflags -X.
var (
	Feed       = "https://api.github.com/repos/darkuni/dirduo-android/releases?per_page=30"
	Files      = "https://github.com/darkuni/dirduo-android/releases/download/"
	testSigner = "" // base64 of a certificate
)

const maxSize = 200 << 20

var versionShape = regexp.MustCompile(`^(\d{1,6})\.(\d{1,6})\.(\d{1,6})(?:-([0-9A-Za-z]+(?:\.[0-9A-Za-z]+)*))?$`)

func Valid(v string) bool  { return versionShape.MatchString(v) }
func IsBeta(v string) bool { return strings.Contains(v, "-") }

// Newer says whether a comes after b, by the rules of semantic versioning.
func Newer(a, b string) bool {
	x, y := versionShape.FindStringSubmatch(a), versionShape.FindStringSubmatch(b)
	if x == nil || y == nil {
		return false
	}
	for i := 1; i <= 3; i++ {
		p, _ := strconv.Atoi(x[i])
		q, _ := strconv.Atoi(y[i])
		if p != q {
			return p > q
		}
	}
	if x[4] == "" || y[4] == "" {
		return x[4] == "" && y[4] != "" // 1.0.0 comes after 1.0.0-beta
	}
	p, q := strings.Split(x[4], "."), strings.Split(y[4], ".")
	for i := 0; i < len(p) && i < len(q); i++ {
		if p[i] == q[i] {
			continue
		}
		m, e1 := strconv.ParseUint(p[i], 10, 63)
		n, e2 := strconv.ParseUint(q[i], 10, 63)
		switch {
		case e1 == nil && e2 == nil:
			if m == n {
				continue
			}
			return m > n
		case e1 == nil:
			return false // numbers come before words
		case e2 == nil:
			return true
		}
		return p[i] > q[i]
	}
	return len(p) > len(q)
}

type release struct {
	Tag    string `json:"tag_name"`
	Draft  bool   `json:"draft"`
	Pre    bool   `json:"prerelease"`
	Assets []struct {
		Name  string `json:"name"`
		State string `json:"state"`
	} `json:"assets"`
}

func fileName(v string) string { return "DirDuoDrive-" + v + ".exe" }

// pick returns the newest version after current that's complete, or "".
func pick(list []release, current string, betas bool) string {
	best := ""
	for _, r := range list {
		v, ok := strings.CutPrefix(r.Tag, "v")
		if !ok || !Valid(v) || r.Draft || (!betas && (r.Pre || IsBeta(v))) || !Newer(v, current) || (best != "" && !Newer(v, best)) {
			continue
		}
		have := 0
		for _, a := range r.Assets {
			if a.State == "uploaded" && (a.Name == fileName(v) || a.Name == fileName(v)+".sig") {
				have++
			}
		}
		if have == 2 { // a release still being filled, or from before updates, doesn't count
			best = v
		}
	}
	return best
}

var client = &http.Client{Timeout: 15 * time.Minute}

func get(ctx context.Context, url string) (*http.Response, error) {
	q, err := http.NewRequestWithContext(ctx, "GET", url, nil)
	if err != nil {
		return nil, err
	}
	q.Header.Set("User-Agent", "DirDuo-Drive")
	r, err := client.Do(q)
	if err != nil {
		return nil, errors.New("couldn't reach GitHub")
	}
	if r.StatusCode != 200 {
		r.Body.Close()
		if r.StatusCode == 403 || r.StatusCode == 429 {
			return nil, errors.New("GitHub is taking a break from questions from this network. Try again in an hour")
		}
		return nil, fmt.Errorf("GitHub answered with error %d", r.StatusCode)
	}
	return r, nil
}

// Check asks GitHub for the newest version after current. "" means there is none.
func Check(current string, betas bool) (string, error) {
	ctx, stop := context.WithTimeout(context.Background(), 30*time.Second)
	defer stop()
	r, err := get(ctx, Feed)
	if err != nil {
		return "", err
	}
	defer r.Body.Close()
	var list []release
	if json.NewDecoder(io.LimitReader(r.Body, 8<<20)).Decode(&list) != nil {
		return "", errors.New("GitHub's answer made no sense")
	}
	return pick(list, current, betas), nil
}

// Message is what gets signed. The version is in it, so an old file can't be passed off as a new one.
func Message(v string, sum []byte) []byte {
	return []byte("DirDuo Drive update\n" + v + "\n" + hex.EncodeToString(sum) + "\n")
}

func verify(v string, sum, sig []byte) error {
	der := signerCert
	if testSigner != "" {
		der, _ = base64.StdEncoding.DecodeString(testSigner)
	}
	c, err := x509.ParseCertificate(der)
	if err != nil {
		return err
	}
	k, ok := c.PublicKey.(*rsa.PublicKey)
	if !ok {
		return errors.New("wrong kind of key")
	}
	h := sha256.Sum256(Message(v, sum))
	if rsa.VerifyPKCS1v15(k, crypto.SHA256, h[:], sig) != nil {
		return errors.New("the download isn't signed by DirDuo's maker, so it was thrown away")
	}
	return nil
}

// Download saves version v to path and leaves it there only if it's genuine.
func Download(v, path string, progress func(percent int)) (err error) {
	if !Valid(v) {
		return errors.New("that isn't a version")
	}
	url := Files + "v" + v + "/" + fileName(v)
	r, err := get(context.Background(), url+".sig")
	if err != nil {
		return err
	}
	sig, err := io.ReadAll(io.LimitReader(r.Body, 4096))
	r.Body.Close()
	if err != nil {
		return errors.New("the download broke off")
	}
	if r, err = get(context.Background(), url); err != nil {
		return err
	}
	defer r.Body.Close()
	f, err := os.OpenFile(path, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o700)
	if err != nil {
		return err
	}
	defer func() {
		if e := f.Close(); err == nil {
			err = e
		}
		if err != nil {
			os.Remove(path)
		}
	}()
	sum, buf, n := sha256.New(), make([]byte, 128<<10), int64(0)
	for {
		k, e := r.Body.Read(buf)
		if n += int64(k); n > maxSize {
			return errors.New("the download is far too big")
		}
		sum.Write(buf[:k])
		if _, err := f.Write(buf[:k]); err != nil {
			return err
		}
		if r.ContentLength > 0 {
			progress(int(n * 100 / r.ContentLength))
		}
		if e == io.EOF {
			break
		}
		if e != nil {
			return errors.New("the download broke off")
		}
	}
	return verify(v, sum.Sum(nil), sig)
}

// Swap puts the file at fresh in place of the running program at exe, which Windows allows to be renamed but not
// overwritten. The old one stays next to it, as undo's insurance, until CleanUp.
func Swap(exe, fresh string) (undo func(), err error) {
	next, old := exe+".new", exe+".old"
	os.Remove(old)
	if err := copyFile(fresh, next); err != nil {
		os.Remove(next)
		return nil, errors.New("DirDuo Drive can't write to the folder it's in. Move it somewhere of your own, or get the new version from GitHub")
	}
	if err := os.Rename(exe, old); err != nil {
		os.Remove(next)
		return nil, err
	}
	if err := os.Rename(next, exe); err != nil {
		os.Rename(old, exe)
		os.Remove(next)
		return nil, err
	}
	return func() { os.Rename(exe, next); os.Rename(old, exe); os.Remove(next) }, nil
}

func CleanUp(exe string) { os.Remove(exe + ".old"); os.Remove(exe + ".new") }

func copyFile(from, to string) error {
	in, err := os.Open(from)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(to, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o755)
	if err != nil {
		return err
	}
	if _, err = io.Copy(out, in); err == nil {
		err = out.Sync()
	}
	if e := out.Close(); err == nil {
		err = e
	}
	return err
}
