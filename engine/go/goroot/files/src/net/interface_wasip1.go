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
	"internal/byteorder"
	"os"
	"syscall"
)

// The host describes every interface at once, as a series of records. Numbers are 32 bits, and
// little-endian:
//
//	index, MTU, flags (as Flags),
//	length of the name, the name,
//	number of addresses, then for each: its length, the address, the length of its prefix.
//
//go:wasmimport socket interfaces
//go:noescape
func socket_interfaces(buf *byte, bufLen uint32, length *uint32) syscall.Errno

type hostInterface struct {
	Interface
	addrs []Addr
}

func hostInterfaces() ([]hostInterface, error) {
	buf := make([]byte, 4096)
	for {
		var length uint32
		if errno := socket_interfaces(&buf[0], uint32(len(buf)), &length); errno != 0 {
			return nil, os.NewSyscallError("interfaces", errno)
		}
		if int(length) <= len(buf) {
			buf = buf[:length]
			break
		}
		buf = make([]byte, length)
	}

	number := func() int {
		n := byteorder.LEUint32(buf)
		buf = buf[4:]
		return int(n)
	}
	bytes := func() []byte {
		n := number()
		b := buf[:n:n]
		buf = buf[n:]
		return b
	}
	var result []hostInterface
	for len(buf) > 0 {
		var ifi hostInterface
		ifi.Index = number()
		ifi.MTU = number()
		ifi.Flags = Flags(number())
		ifi.Name = string(bytes())
		for range number() {
			ip := IP(bytes())
			ifi.addrs = append(ifi.addrs, &IPNet{IP: ip, Mask: CIDRMask(number(), 8*len(ip))})
		}
		result = append(result, ifi)
	}
	return result, nil
}

// If the ifindex is zero, interfaceTable returns mappings of all
// network interfaces. Otherwise it returns a mapping of a specific
// interface.
func interfaceTable(ifindex int) ([]Interface, error) {
	all, err := hostInterfaces()
	if err != nil {
		return nil, err
	}
	var result []Interface
	for _, ifi := range all {
		if ifindex == 0 || ifindex == ifi.Index {
			result = append(result, ifi.Interface)
		}
	}
	return result, nil
}

// If the ifi is nil, interfaceAddrTable returns addresses for all
// network interfaces. Otherwise it returns addresses for a specific
// interface.
func interfaceAddrTable(ifi *Interface) ([]Addr, error) {
	all, err := hostInterfaces()
	if err != nil {
		return nil, err
	}
	var result []Addr
	for _, candidate := range all {
		if ifi == nil || ifi.Index == candidate.Index {
			result = append(result, candidate.addrs...)
		}
	}
	return result, nil
}

func interfaceMulticastAddrTable(ifi *Interface) ([]Addr, error) {
	return nil, nil
}
