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
package uk.aylett.syncthing.engine

import run.endive.runtime.HostFunction
import run.endive.runtime.Memory
import run.endive.runtime.WasmFunctionHandle
import run.endive.wasm.types.ValType.I32
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ProtocolFamily
import java.net.SocketOption
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Gives Syncthing a network.
 *
 * WASI has almost no sockets, so opening them and so on has functions of its own, [functions], which
 * `net_wasip1.go` describes. Go then expects to use them like files, through WASI. [extend] lets it.
 */
internal class SocketHost(
  private val network: Network,
) {
  /** For data on its way through. It limits how much can move at once, which callers allow for. */
  private val buffer = ByteArray(BUFFER_BYTES)

  val functions: Array<HostFunction> =
    HostModule("socket")
      .apply {
        int("open", I32, I32, I32) { memory, args ->
          errnoOf {
            val family = familyOf(args.int(0))
            val socket =
              when (args.int(1)) {
                SOCK_STREAM -> network.openStream(family)
                SOCK_DGRAM -> network.openDatagram(family)
                else -> throw ErrnoException(Errno.PROTOTYPE)
              }
            memory.writeI32(args.int(2), socket)
          }
        }
        int("bind", I32, I32) { memory, args ->
          errnoOf { network.bind(args.int(0), memory.readAddress(args.int(1))) }
        }
        int("listen", I32, I32) { _, args ->
          errnoOf { network.stream(args.int(0)).listen(args.int(1)) }
        }
        int("connect", I32, I32) { memory, args ->
          errnoOf { network.socket(args.int(0)).connect(memory.readAddress(args.int(1))) }
        }
        int("local_address", I32, I32) { memory, args ->
          errnoOf {
            val socket = network.socket(args.int(0))
            memory.writeAddress(args.int(1), socket.localAddress, socket.family)
          }
        }
        int("remote_address", I32, I32) { memory, args ->
          errnoOf {
            val socket = network.socket(args.int(0))
            val address = socket.remoteAddress ?: throw ErrnoException(Errno.NOTCONN)
            memory.writeAddress(args.int(1), address, socket.family)
          }
        }
        int("receive_from", I32, I32, I32, I32, I32) { memory, args ->
          errnoOf {
            val socket = datagram(args.int(0))
            val target = ByteBuffer.wrap(buffer, 0, minOf(args.int(2), buffer.size))
            val sender = socket.receive(target)
            memory.write(args.int(1), buffer, 0, target.position())
            memory.writeI32(args.int(3), target.position())
            memory.writeAddress(args.int(4), sender as InetSocketAddress, socket.family)
          }
        }
        int("send_to", I32, I32, I32, I32) { memory, args ->
          errnoOf {
            val data = ByteBuffer.wrap(memory.bytes(args, 1))
            datagram(args.int(0)).send(data, memory.readAddress(args.int(3)))
          }
        }
        int("get_option", I32, I32, I32) { memory, args ->
          val socket = args.int(0)
          val option = args.int(1)
          if (option == SO_ERROR) {
            // The error is what was asked for, so it is the value, and not how the call went.
            memory.writeI32(args.int(2), errnoOf { network.socket(socket).finishConnecting() })
            Errno.SUCCESS
          } else {
            errnoOf {
              memory.writeI32(args.int(2), network.socket(socket).getOption(numberOption(option)))
            }
          }
        }
        int("set_option", I32, I32, I32) { _, args ->
          errnoOf { setOption(network.socket(args.int(0)), args.int(1), args.int(2)) }
        }
        int("resolve", I32, I32, I32) { memory, args ->
          errnoOf {
            memory.writeI32(args.int(2), network.lookUp(memory.bytes(args, 0).decodeToString()))
          }
        }
        int("interfaces", I32, I32, I32) { memory, args ->
          errnoOf { memory.writeI32(args.int(2), memory.fill(args, 0, encodeInterfaces())) }
        }
      }.functions

  /**
   * Makes [wasi]'s functions work for sockets too. Where the first argument is a socket, it is ours
   * to handle; otherwise the original gets it.
   */
  fun extend(wasi: Array<HostFunction>): Array<HostFunction> {
    val replacements =
      mapOf<String, (Memory, LongArray) -> Int>(
        "fd_read" to ::read,
        "fd_write" to ::write,
        "fd_close" to { _, args -> errnoOf { network.close(args.int(0)) } },
        "fd_fdstat_get" to ::status,
        // The only flag of interest says not to block, and a socket never does.
        "fd_fdstat_set_flags" to { _, _ -> Errno.SUCCESS },
        "sock_accept" to { memory, args ->
          errnoOf { memory.writeI32(args.int(2), network.accept(args.int(0))) }
        },
        "sock_shutdown" to { _, args ->
          errnoOf {
            val how = args.int(1)
            network.stream(args.int(0)).shutdown(how and SHUT_RD != 0, how and SHUT_WR != 0)
          }
        },
      )
    return wasi
      .map { function ->
        val replacement = replacements[function.name()]
        val handle =
          when {
            function.name() == "poll_oneoff" -> {
              WasmFunctionHandle { instance, args ->
                longArrayOf(poll(instance.memory(), args).toLong())
              }
            }

            replacement != null -> {
              WasmFunctionHandle { instance, args ->
                if (args.int(0) in network) {
                  longArrayOf(replacement(instance.memory(), args).toLong())
                } else {
                  function.handle().apply(instance, *args)
                }
              }
            }

            else -> {
              return@map function
            }
          }
        HostFunction(function.module(), function.name(), function.functionType(), handle)
      }.toTypedArray()
  }

  private fun read(
    memory: Memory,
    args: LongArray,
  ) = errnoOf {
    val (address, length) = memory.firstVector(args)
    val target = ByteBuffer.wrap(buffer, 0, length)
    network[args.int(0)].read(target)
    memory.write(address, buffer, 0, target.position())
    memory.writeI32(args.int(3), target.position())
  }

  private fun write(
    memory: Memory,
    args: LongArray,
  ) = errnoOf {
    val (address, length) = memory.firstVector(args)
    val source = ByteBuffer.wrap(memory.readBytes(address, length))
    network[args.int(0)].write(source)
    memory.writeI32(args.int(3), source.position())
  }

  /**
   * The address and length of the first buffer in a list that WASI calls I/O vectors. Moving less
   * than was asked is allowed, and Go only ever has one.
   */
  private fun Memory.firstVector(args: LongArray): Pair<Int, Int> {
    if (args.int(2) < 1) throw ErrnoException(Errno.INVAL)
    val vector = args.int(1)
    return readInt(vector) to minOf(readInt(vector + 4), buffer.size)
  }

  private fun status(
    memory: Memory,
    args: LongArray,
  ) = errnoOf {
    val type =
      if (network[args.int(0)] is DatagramSocket) FILETYPE_DATAGRAM else FILETYPE_STREAM
    val status =
      littleEndian(24)
        .put(type)
        .put(0)
        .putShort(FLAG_NONBLOCK)
        .putInt(0)
        // Rights, which nothing looks at.
        .putLong(-1)
        .putLong(-1)
    memory.write(args.int(1), status.array())
  }

  /**
   * WASI's `poll_oneoff`. Go puts at most one timeout in the list along with the sockets it is
   * interested in, or by itself to sleep.
   */
  private fun poll(
    memory: Memory,
    args: LongArray,
  ): Int {
    val started = System.nanoTime()
    val count = args.int(2)
    val input =
      ByteBuffer
        .wrap(memory.readBytes(args.int(0), count * SUBSCRIPTION_BYTES))
        .order(ByteOrder.LITTLE_ENDIAN)
    val interests = ArrayList<Network.Interest>(count)
    val userData = ArrayList<Long>(count)
    var timeout: Long? = null
    var timeoutUserData = 0L
    for (start in 0 until count * SUBSCRIPTION_BYTES step SUBSCRIPTION_BYTES) {
      when (val type = input.get(start + 8).toInt()) {
        EVENT_CLOCK -> {
          if (input.getShort(start + 40).toInt() != 0) return Errno.NOTSUP
          timeout = input.getLong(start + 24)
          timeoutUserData = input.getLong(start)
        }

        else -> {
          interests += Network.Interest(input.getInt(start + 16), isWrite = type == EVENT_WRITE)
          userData += input.getLong(start)
        }
      }
    }

    val ready = network.poll(interests, timeout)

    val output = littleEndian((ready.size + 1) * EVENT_BYTES)
    for (index in ready) {
      val type = if (interests[index].isWrite) EVENT_WRITE else EVENT_READ
      output.putEvent(userData[index], type)
    }
    if (timeout != null && System.nanoTime() - started >= timeout) {
      output.putEvent(timeoutUserData, EVENT_CLOCK)
    }
    memory.write(args.int(1), output.array(), 0, output.position())
    memory.writeI32(args.int(3), output.position() / EVENT_BYTES)
    return Errno.SUCCESS
  }

  private fun ByteBuffer.putEvent(
    userData: Long,
    type: Int,
  ) {
    putLong(userData)
    putShort(Errno.SUCCESS.toShort())
    put(type.toByte())
    // Padding, and then details of what can be read, which Go does not use.
    put(ByteArray(EVENT_BYTES - 11))
  }

  private fun datagram(descriptor: Int) =
    network.socket(descriptor) as? DatagramSocket ?: throw ErrnoException(Errno.NOTSUP)

  private fun numberOption(option: Int): SocketOption<Int> =
    when (option) {
      SO_LINGER -> StandardSocketOptions.SO_LINGER
      SO_RCVBUF -> StandardSocketOptions.SO_RCVBUF
      SO_SNDBUF -> StandardSocketOptions.SO_SNDBUF
      else -> throw ErrnoException(Errno.NOPROTOOPT)
    }

  private fun setOption(
    socket: Socket,
    option: Int,
    value: Int,
  ) {
    if (option == IPV6_V6ONLY) {
      if (value != 0) (socket as? DatagramSocket)?.setIpv6Only()
      return
    }
    val switch =
      when (option) {
        SO_REUSEADDR -> StandardSocketOptions.SO_REUSEADDR
        SO_BROADCAST -> StandardSocketOptions.SO_BROADCAST
        SO_KEEPALIVE -> StandardSocketOptions.SO_KEEPALIVE
        TCP_NODELAY -> StandardSocketOptions.TCP_NODELAY
        else -> null
      }
    if (switch != null) {
      socket.setOption(switch, value != 0)
    } else {
      socket.setOption(numberOption(option), value)
    }
  }

  private fun familyOf(number: Int): ProtocolFamily =
    when (number) {
      AF_INET -> StandardProtocolFamily.INET
      AF_INET6 -> StandardProtocolFamily.INET6
      else -> throw ErrnoException(Errno.AFNOSUPPORT)
    }

  private fun Memory.readAddress(pointer: Int): InetSocketAddress {
    val zone = readInt(pointer + 8)
    val address =
      when (familyOf(readInt(pointer))) {
        StandardProtocolFamily.INET -> {
          InetAddress.getByAddress(readBytes(pointer + 12, 4))
        }

        else -> {
          val bytes = readBytes(pointer + 12, 16)
          if (zone == 0) {
            InetAddress.getByAddress(bytes)
          } else {
            Inet6Address.getByAddress(null, bytes, zone)
          }
        }
      }
    val port = readInt(pointer + 4)
    // For "any address" Java wants to pick between IPv4 and IPv6 for itself.
    return if (address.isAnyLocalAddress) {
      InetSocketAddress(
        port,
      )
    } else {
      InetSocketAddress(address, port)
    }
  }

  /** Go goes by the family of the socket, so an IPv6 one has to have IPv6 addresses. */
  private fun Memory.writeAddress(
    pointer: Int,
    address: InetSocketAddress?,
    family: ProtocolFamily,
  ) {
    if (address == null) {
      write(pointer, ByteArray(ADDRESS_BYTES))
      return
    }
    val ip = address.address
    val bytes =
      when {
        !family.isIpv6 -> ip.address.takeLast(4).toByteArray()

        // Listening on every address comes out as IPv4's version of that, but is for IPv6 too.
        ip.isAnyLocalAddress -> ByteArray(16)

        else -> ip.toIpv6Bytes()
      }
    val raw =
      littleEndian(ADDRESS_BYTES)
        .putInt(if (family.isIpv6) AF_INET6 else AF_INET)
        .putInt(address.port)
        .putInt((ip as? Inet6Address)?.scopeId ?: 0)
        .put(bytes)
    write(pointer, raw.array())
  }

  private fun encodeInterfaces(): ByteArray =
    NetworkInterface
      .getNetworkInterfaces()
      ?.toList()
      .orEmpty()
      .filter { it.index >= 0 }
      .map(::encodeInterface)
      .fold(ByteArray(0), ByteArray::plus)

  private fun encodeInterface(network: NetworkInterface): ByteArray {
    val name = network.name.encodeToByteArray()
    val addresses = network.interfaceAddresses.filterNotNull()
    var flags = 0
    if (network.isUp) flags = flags or FLAG_UP or FLAG_RUNNING
    if (addresses.any { it.broadcast != null }) flags = flags or FLAG_BROADCAST
    if (network.isLoopback) flags = flags or FLAG_LOOPBACK
    if (network.isPointToPoint) flags = flags or FLAG_POINT_TO_POINT
    if (network.supportsMulticast()) flags = flags or FLAG_MULTICAST

    val encoded =
      littleEndian(5 * Int.SIZE_BYTES + name.size + addresses.size * (2 * Int.SIZE_BYTES + 16))
        .putInt(network.index)
        .putInt(network.mtu)
        .putInt(flags)
        .putInt(name.size)
        .put(name)
        .putInt(addresses.size)
    for (address in addresses) {
      val bytes = address.address.address
      encoded.putInt(bytes.size).put(bytes).putInt(address.networkPrefixLength.toInt())
    }
    return encoded.array().copyOf(encoded.position())
  }

  private fun littleEndian(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

  private companion object {
    const val BUFFER_BYTES = 1 shl 16
    const val ADDRESS_BYTES = 28
    const val SUBSCRIPTION_BYTES = 48
    const val EVENT_BYTES = 32

    // From WASI.
    const val EVENT_CLOCK = 0
    const val EVENT_READ = 1
    const val EVENT_WRITE = 2
    const val FILETYPE_DATAGRAM: Byte = 5
    const val FILETYPE_STREAM: Byte = 6
    const val FLAG_NONBLOCK: Short = 4
    const val SHUT_RD = 1
    const val SHUT_WR = 2

    // From net_wasip1.go.
    const val AF_INET = 2
    const val AF_INET6 = 3
    const val SOCK_STREAM = 1
    const val SOCK_DGRAM = 2
    const val SO_ERROR = 1
    const val SO_REUSEADDR = 2
    const val SO_BROADCAST = 3
    const val SO_KEEPALIVE = 4
    const val SO_LINGER = 5
    const val SO_RCVBUF = 6
    const val SO_SNDBUF = 7
    const val TCP_NODELAY = 8
    const val IPV6_V6ONLY = 9

    // From Go's net.Flags.
    const val FLAG_UP = 1
    const val FLAG_BROADCAST = 2
    const val FLAG_LOOPBACK = 4
    const val FLAG_POINT_TO_POINT = 8
    const val FLAG_MULTICAST = 16
    const val FLAG_RUNNING = 32
  }
}
