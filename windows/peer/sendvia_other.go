//go:build !windows

package peer

import (
	"net"
	"syscall"
)

func sendVia(c *net.UDPConn, ip net.IP) {
	if r, err := c.SyscallConn(); err == nil {
		r.Control(func(fd uintptr) {
			syscall.SetsockoptInet4Addr(int(fd), syscall.IPPROTO_IP, syscall.IP_MULTICAST_IF, [4]byte(ip))
		})
	}
}
