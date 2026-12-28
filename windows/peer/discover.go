package peer

import (
	"encoding/binary"
	"errors"
	"net"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Found is a device announcing itself on this network. Everything here is only a claim until TLS checks the key.
type Found struct{ Fingerprint, Name, Addr string }

const service = "_dirduo._tcp.local"

var group = &net.UDPAddr{IP: net.IPv4(224, 0, 0, 251), Port: 5353}
var fpShape = regexp.MustCompile("^[0-9a-f]{64}$")

func question(name string, kind uint16) []byte {
	b := []byte{0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0}
	for _, l := range strings.Split(name, ".") {
		b = append(append(b, byte(len(l))), l...)
	}
	b = binary.BigEndian.AppendUint16(append(b, 0), kind)
	return binary.BigEndian.AppendUint16(b, 0x8001) // internet class, and "answer me directly, please"
}

var errDNS = errors.New("bad DNS message")

func dnsName(m []byte, at int) (string, int, error) {
	var parts []string
	end := -1
	for hops := 0; hops < 64; hops++ {
		if at >= len(m) {
			return "", 0, errDNS
		}
		n := int(m[at])
		switch {
		case n == 0:
			if end < 0 {
				end = at + 1
			}
			return strings.Join(parts, "."), end, nil
		case n >= 0xc0:
			if at+1 >= len(m) {
				return "", 0, errDNS
			}
			if end < 0 {
				end = at + 2
			}
			at = (n&0x3f)<<8 | int(m[at+1])
		case n < 64 && at+1+n <= len(m):
			parts = append(parts, string(m[at+1:at+1+n]))
			at += 1 + n
		default:
			return "", 0, errDNS
		}
	}
	return "", 0, errDNS
}

type instance struct {
	port int
	txt  map[string]string
}

// parseDNS collects ports and TXT records per service instance.
func parseDNS(m []byte, out map[string]*instance) error {
	if len(m) < 12 || m[2]&0x80 == 0 {
		return errDNS
	}
	n := func(i int) int { return int(binary.BigEndian.Uint16(m[i:])) }
	at := 12
	for range n(4) {
		_, e, err := dnsName(m, at)
		if err != nil {
			return err
		}
		at = e + 4
	}
	get := func(name string) *instance {
		k := strings.ToLower(name)
		if out[k] == nil {
			out[k] = &instance{}
		}
		return out[k]
	}
	for range n(6) + n(8) + n(10) {
		name, e, err := dnsName(m, at)
		if err != nil || e+10 > len(m) {
			return errDNS
		}
		kind, size := n(e), n(e+8)
		d := e + 10
		at = d + size
		if at > len(m) {
			return errDNS
		}
		ours := strings.HasSuffix(strings.ToLower(name), "."+service)
		switch {
		case kind == 12 && strings.EqualFold(name, service):
			if t, _, err := dnsName(m, d); err == nil {
				get(t)
			}
		case kind == 33 && ours && size > 6:
			get(name).port = n(d + 4)
		case kind == 16 && ours:
			t := map[string]string{}
			for i := d; i < at; {
				l := int(m[i])
				if i+1+l > at {
					break
				}
				k, v, _ := strings.Cut(string(m[i+1:i+1+l]), "=")
				t[strings.ToLower(k)] = v
				i += 1 + l
			}
			get(name).txt = t
		}
	}
	return nil
}

// Discover asks every network this PC is on, and waits for the answers.
func Discover(wait time.Duration) []Found {
	var mu sync.Mutex
	found := map[string]Found{}
	var w sync.WaitGroup
	listen := func(c *net.UDPConn) {
		defer w.Done()
		defer c.Close()
		c.SetReadDeadline(time.Now().Add(wait))
		per := map[string]map[string]*instance{}
		b := make([]byte, 9000)
		for {
			k, from, err := c.ReadFromUDP(b)
			if ne, ok := err.(net.Error); ok && ne.Timeout() || errors.Is(err, net.ErrClosed) {
				return
			} else if err != nil {
				continue // Windows reports an unreachable neighbour this way
			}
			ip := from.IP.String()
			if per[ip] == nil {
				per[ip] = map[string]*instance{}
			}
			if parseDNS(b[:k], per[ip]) != nil {
				continue
			}
			for name, i := range per[ip] {
				if i.port == 0 || i.txt == nil {
					c.WriteToUDP(question(name, 33), group)
					c.WriteToUDP(question(name, 16), group)
				} else if fp := i.txt["fp"]; fpShape.MatchString(fp) {
					mu.Lock()
					found[fp] = Found{fp, cleanName(i.txt["n"]), net.JoinHostPort(ip, strconv.Itoa(i.port))}
					mu.Unlock()
				}
			}
		}
	}
	ifs, _ := net.Interfaces()
	for _, i := range ifs {
		if i.Flags&net.FlagUp == 0 || i.Flags&net.FlagMulticast == 0 || i.Flags&net.FlagLoopback != 0 {
			continue
		}
		var socks []*net.UDPConn
		// The usual mDNS port hears answers sent to everyone. It may be blocked or taken, so a private port asks too.
		if c, err := net.ListenMulticastUDP("udp4", &i, group); err == nil {
			socks = append(socks, c)
		}
		addrs, _ := i.Addrs()
		for _, a := range addrs {
			if n, ok := a.(*net.IPNet); ok && n.IP.To4() != nil {
				if c, err := net.ListenUDP("udp4", &net.UDPAddr{IP: n.IP}); err == nil {
					sendVia(c, n.IP.To4())
					socks = append(socks, c)
				}
			}
		}
		for _, c := range socks {
			w.Add(1)
			go listen(c)
			go func() {
				for range 3 {
					c.WriteToUDP(question(service, 12), group)
					time.Sleep(wait / 4)
				}
			}()
		}
	}
	w.Wait()
	out := make([]Found, 0, len(found))
	for _, f := range found {
		out = append(out, f)
	}
	return out
}
