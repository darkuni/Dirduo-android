package peer

import (
	"net"
	"syscall"
)

// sendVia makes multicast leave through the network that owns ip.
func sendVia(c *net.UDPConn, ip net.IP) {
	if r, err := c.SyscallConn(); err == nil {
		r.Control(func(fd uintptr) {
			syscall.SetsockoptInet4Addr(syscall.Handle(fd), syscall.IPPROTO_IP, 9 /* IP_MULTICAST_IF */, [4]byte(ip))
		})
	}
}
