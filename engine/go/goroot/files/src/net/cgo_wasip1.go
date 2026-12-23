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

package net

import (
	"context"
	"internal/byteorder"
	"internal/poll"
	"syscall"
)

// This stands in for the C library's resolver, which net can use instead of its own. Its own needs
// the addresses of DNS servers, and Android does not say what they are.

const cgoAvailable = true

// socket_resolve starts looking up a name, and makes a file descriptor that becomes readable when
// that is done. Waiting in the host instead would stop every goroutine, as there is one thread.
//
// What can be read is 20 bytes per address: 16 of address, IPv4 being mapped into IPv6, and the
// index of the interface that a link-local address belongs to.
//
//go:wasmimport socket resolve
//go:noescape
func socket_resolve(name *byte, nameLen uint32, fd *int32) syscall.Errno

const resolvedAddrLen = 20

func cgoLookupIP(ctx context.Context, network, name string) ([]IPAddr, error) {
	fail := func(err error) error {
		return newDNSError(mapErr(err), name, "")
	}
	if name == "" {
		return nil, fail(errNoSuchHost)
	}
	var sysfd int32
	if errno := socket_resolve(&[]byte(name)[0], uint32(len(name)), &sysfd); errno != 0 {
		return nil, fail(errno)
	}
	pfd := poll.FD{Sysfd: int(sysfd)}
	if err := pfd.Init("tcp", true); err != nil {
		poll.CloseFunc(int(sysfd))
		return nil, fail(err)
	}
	defer pfd.Close()
	stop := context.AfterFunc(ctx, func() { pfd.SetReadDeadline(aLongTimeAgo) })
	defer stop()

	// The host has more to say than this about very few names, and leaves out what does not fit.
	buf := make([]byte, 64*resolvedAddrLen)
	n, err := pfd.Read(buf)
	if ctxErr := ctx.Err(); ctxErr != nil {
		return nil, fail(ctxErr)
	}
	if err == syscall.ENOENT {
		return nil, fail(errNoSuchHost)
	}
	if err != nil {
		return nil, fail(err)
	}

	var addrs []IPAddr
	for buf = buf[:n]; len(buf) >= resolvedAddrLen; buf = buf[resolvedAddrLen:] {
		addr := IPAddr{IP: IP(buf[:16:16])}
		if zone := byteorder.LEUint32(buf[16:]); zone != 0 {
			addr.Zone = zoneCache.name(int(zone))
		}
		isIPv4 := addr.IP.To4() != nil
		if ipVersion(network) == '4' && !isIPv4 || ipVersion(network) == '6' && isIPv4 {
			continue
		}
		addrs = append(addrs, addr)
	}
	if len(addrs) == 0 {
		return nil, fail(errNoSuchHost)
	}
	return addrs, nil
}

func cgoLookupHost(ctx context.Context, name string) ([]string, error) {
	addrs, err := cgoLookupIP(ctx, "ip", name)
	if err != nil {
		return nil, err
	}
	var result []string
	for _, addr := range addrs {
		result = append(result, addr.String())
	}
	return result, nil
}

func cgoLookupPort(ctx context.Context, network, service string) (port int, err error) {
	return goLookupPort(network, service)
}

func cgoLookupCNAME(ctx context.Context, name string) (cname string, err error) {
	return "", newDNSError(syscall.ENOSYS, name, "")
}

func cgoLookupPTR(ctx context.Context, addr string) (ptrs []string, err error) {
	return nil, newDNSError(syscall.ENOSYS, addr, "")
}
