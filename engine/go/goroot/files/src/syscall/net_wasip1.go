/*
 * Copyright 2026 Andrew Aylett
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package syscall

import "unsafe"

// Sockets, provided by the host. It gives them numbers like any other file descriptor, so reading,
// writing, closing and polling them go through WASI as usual. All of them are non-blocking.
//
// SocketHost.kt is the other side of this, and has its own copy of the constants.

const (
	AF_UNSPEC = iota
	AF_UNIX
	AF_INET
	AF_INET6
)

const (
	SOCK_STREAM = 1 + iota
	SOCK_DGRAM
	SOCK_RAW
	SOCK_SEQPACKET
)

const (
	IPPROTO_IP   = 0
	IPPROTO_IPV4 = 4
	IPPROTO_IPV6 = 0x29
	IPPROTO_TCP  = 6
	IPPROTO_UDP  = 0x11
)

const (
	SHUT_RD   = 0x1
	SHUT_WR   = 0x2
	SHUT_RDWR = SHUT_RD | SHUT_WR

	SOMAXCONN = 0x80
)

// Options. The host tells them apart by number alone, so numbers are not reused between levels.
const (
	SOL_SOCKET = 0xffff

	SO_ERROR = iota
	SO_REUSEADDR
	SO_BROADCAST
	SO_KEEPALIVE
	SO_LINGER
	SO_RCVBUF
	SO_SNDBUF
	TCP_NODELAY
	IPV6_V6ONLY
)

const (
	_ = iota
	F_DUPFD_CLOEXEC
	SYS_FCNTL = 500 // unsupported
)

type Sockaddr any

type SockaddrInet4 struct {
	Port int
	Addr [4]byte
}

type SockaddrInet6 struct {
	Port   int
	ZoneId uint32
	Addr   [16]byte
}

type SockaddrUnix struct {
	Name string
}

type Linger struct {
	Onoff  int32
	Linger int32
}

type sdflags = uint32

// rawSockaddr is how an address crosses to the host. An IPv4 address is in the first four bytes.
type rawSockaddr struct {
	family uint32
	port   uint32
	zone   uint32
	addr   [16]byte
}

func toRaw(sa Sockaddr) (raw rawSockaddr, err error) {
	switch sa := sa.(type) {
	case *SockaddrInet4:
		raw.family = AF_INET
		raw.port = uint32(sa.Port)
		copy(raw.addr[:], sa.Addr[:])
	case *SockaddrInet6:
		raw.family = AF_INET6
		raw.port = uint32(sa.Port)
		raw.zone = sa.ZoneId
		raw.addr = sa.Addr
	default:
		return raw, EAFNOSUPPORT
	}
	return raw, nil
}

func (raw *rawSockaddr) sockaddr() Sockaddr {
	switch raw.family {
	case AF_INET:
		return &SockaddrInet4{Port: int(raw.port), Addr: [4]byte(raw.addr[:4])}
	case AF_INET6:
		return &SockaddrInet6{Port: int(raw.port), ZoneId: raw.zone, Addr: raw.addr}
	}
	return nil
}

//go:wasmimport wasi_snapshot_preview1 sock_accept
//go:noescape
func sock_accept(fd int32, flags fdflags, newfd *int32) Errno

//go:wasmimport wasi_snapshot_preview1 sock_shutdown
//go:noescape
func sock_shutdown(fd int32, flags sdflags) Errno

//go:wasmimport socket open
//go:noescape
func socket_open(family, sotype int32, fd *int32) Errno

//go:wasmimport socket bind
//go:noescape
func socket_bind(fd int32, addr unsafe.Pointer) Errno

//go:wasmimport socket listen
//go:noescape
func socket_listen(fd, backlog int32) Errno

//go:wasmimport socket connect
//go:noescape
func socket_connect(fd int32, addr unsafe.Pointer) Errno

//go:wasmimport socket local_address
//go:noescape
func socket_local_address(fd int32, addr unsafe.Pointer) Errno

//go:wasmimport socket remote_address
//go:noescape
func socket_remote_address(fd int32, addr unsafe.Pointer) Errno

//go:wasmimport socket receive_from
//go:noescape
func socket_receive_from(fd int32, buf *byte, bufLen size, n *size, addr unsafe.Pointer) Errno

//go:wasmimport socket send_to
//go:noescape
func socket_send_to(fd int32, buf *byte, bufLen size, addr unsafe.Pointer) Errno

//go:wasmimport socket get_option
//go:noescape
func socket_get_option(fd, option int32, value *int32) Errno

//go:wasmimport socket set_option
//go:noescape
func socket_set_option(fd, option, value int32) Errno

func Socket(family, sotype, unused int) (fd int, err error) {
	var newfd int32
	if errno := socket_open(int32(family), int32(sotype), &newfd); errno != 0 {
		return -1, errnoErr(errno)
	}
	return int(newfd), nil
}

func Bind(fd int, sa Sockaddr) error {
	raw, err := toRaw(sa)
	if err != nil {
		return err
	}
	return errnoErr(socket_bind(int32(fd), unsafe.Pointer(&raw)))
}

func Listen(fd int, backlog int) error {
	return errnoErr(socket_listen(int32(fd), int32(backlog)))
}

func Accept(fd int) (int, Sockaddr, error) {
	var newfd int32
	if errno := sock_accept(int32(fd), 0, &newfd); errno != 0 {
		return -1, nil, errnoErr(errno)
	}
	// This fails if the other end has already gone, which the first read will find out.
	sa, _ := Getpeername(int(newfd))
	return int(newfd), sa, nil
}

func Connect(fd int, sa Sockaddr) error {
	raw, err := toRaw(sa)
	if err != nil {
		return err
	}
	return errnoErr(socket_connect(int32(fd), unsafe.Pointer(&raw)))
}

func Getsockname(fd int) (Sockaddr, error) {
	var raw rawSockaddr
	if errno := socket_local_address(int32(fd), unsafe.Pointer(&raw)); errno != 0 {
		return nil, errnoErr(errno)
	}
	return raw.sockaddr(), nil
}

func Getpeername(fd int) (Sockaddr, error) {
	var raw rawSockaddr
	if errno := socket_remote_address(int32(fd), unsafe.Pointer(&raw)); errno != 0 {
		return nil, errnoErr(errno)
	}
	return raw.sockaddr(), nil
}

func Recvfrom(fd int, p []byte, flags int) (n int, from Sockaddr, err error) {
	var read size
	var raw rawSockaddr
	errno := socket_receive_from(int32(fd), unsafe.SliceData(p), size(len(p)), &read, unsafe.Pointer(&raw))
	if errno != 0 {
		return -1, nil, errnoErr(errno)
	}
	return int(read), raw.sockaddr(), nil
}

func Sendto(fd int, p []byte, flags int, to Sockaddr) error {
	raw, err := toRaw(to)
	if err != nil {
		return err
	}
	return errnoErr(socket_send_to(int32(fd), unsafe.SliceData(p), size(len(p)), unsafe.Pointer(&raw)))
}

// Recvmsg never returns any control messages, as the host cannot see them.
func Recvmsg(fd int, p, oob []byte, flags int) (n, oobn, recvflags int, from Sockaddr, err error) {
	n, from, err = Recvfrom(fd, p, flags)
	return n, 0, 0, from, err
}

// SendmsgN sends to the address the socket is connected to if to is nil.
func SendmsgN(fd int, p, oob []byte, to Sockaddr, flags int) (n int, err error) {
	if len(oob) > 0 {
		return 0, EINVAL
	}
	if to == nil {
		return Write(fd, p)
	}
	if err := Sendto(fd, p, flags, to); err != nil {
		return 0, err
	}
	return len(p), nil
}

func GetsockoptInt(fd, level, opt int) (value int, err error) {
	var result int32
	errno := socket_get_option(int32(fd), int32(opt), &result)
	return int(result), errnoErr(errno)
}

func SetsockoptInt(fd, level, opt int, value int) error {
	return errnoErr(socket_set_option(int32(fd), int32(opt), int32(value)))
}

func SetsockoptInet4Addr(fd, level, opt int, value [4]byte) error {
	return ENOPROTOOPT
}

func SetsockoptLinger(fd, level, opt int, l *Linger) error {
	seconds := l.Linger
	if l.Onoff == 0 {
		seconds = -1
	}
	return SetsockoptInt(fd, level, opt, int(seconds))
}

func StopIO(fd int) error {
	return ENOSYS
}

func SetReadDeadline(fd int, t int64) error {
	return ENOSYS
}

func SetWriteDeadline(fd int, t int64) error {
	return ENOSYS
}

func Shutdown(fd int, how int) error {
	return errnoErr(sock_shutdown(int32(fd), sdflags(how)))
}
