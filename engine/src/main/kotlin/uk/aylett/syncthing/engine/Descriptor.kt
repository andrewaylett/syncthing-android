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

import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolFamily
import java.net.SocketAddress
import java.net.SocketOption
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.nio.channels.NetworkChannel
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.Executor

/**
 * Something Syncthing has a file descriptor for that is not a file.
 *
 * Nothing here blocks. What would have to wait throws [ErrnoException] with [Errno.AGAIN], and
 * [Network.poll] says when to try again.
 */
internal sealed class Descriptor : AutoCloseable {
  /** Reads into [buffer], leaving it unchanged at the end of the stream. */
  abstract fun read(buffer: ByteBuffer)

  abstract fun write(buffer: ByteBuffer)
}

internal sealed class Socket : Descriptor() {
  abstract val family: ProtocolFamily

  /** Can change during the life of the socket, so must not be kept. */
  abstract val channel: SelectableChannel

  /** The [SelectionKey] operation that means there is something to read, or to accept. */
  open val readOperation: Int get() = SelectionKey.OP_READ

  open val writeOperation: Int get() = SelectionKey.OP_WRITE

  val localAddress: InetSocketAddress?
    get() = (channel as NetworkChannel).localAddress as InetSocketAddress?

  abstract val remoteAddress: InetSocketAddress?

  abstract fun bind(address: InetSocketAddress)

  abstract fun connect(address: InetSocketAddress)

  /** Finds out how connecting went, once polling has said that it finished. */
  abstract fun finishConnecting()

  open fun <T : Any> setOption(
    option: SocketOption<T>,
    value: T,
  ) {
    (channel as NetworkChannel).setOption(option, value)
  }

  fun <T : Any> getOption(option: SocketOption<T>): T =
    (channel as NetworkChannel).getOption(option)

  override fun close() = channel.close()
}

/**
 * A TCP socket.
 *
 * A socket can either connect or listen, and Unix finds out which when it does it. Java has a class
 * for each, so this assumes that it will connect, and starts again if told to listen.
 */
internal class StreamSocket(
  override val family: ProtocolFamily,
  connected: SocketChannel? = null,
) : Socket() {
  // Whatever the family, this makes a socket that can use both IPv4 and IPv6 if the device can.
  // Being able to ask for just one came too late for Android.
  override var channel: SelectableChannel = connected ?: SocketChannel.open()
    private set

  private var bound: InetSocketAddress? = null

  init {
    channel.configureBlocking(false)
  }

  override val readOperation
    get() =
      if (channel is ServerSocketChannel) SelectionKey.OP_ACCEPT else SelectionKey.OP_READ

  override val writeOperation
    get() =
      if ((channel as? SocketChannel)?.isConnectionPending == true) {
        SelectionKey.OP_CONNECT
      } else {
        SelectionKey.OP_WRITE
      }

  override val remoteAddress
    get() = (channel as? SocketChannel)?.remoteAddress as InetSocketAddress?

  /** Only takes effect, and only fails, when it is known what the socket is for. */
  override fun bind(address: InetSocketAddress) {
    bound = address
  }

  fun listen(backlog: Int) {
    channel.close()
    val listener = ServerSocketChannel.open()
    channel = listener
    listener.configureBlocking(false)
    listener.setOption(StandardSocketOptions.SO_REUSEADDR, true)
    listener.bind(bound, backlog)
  }

  fun accept(): StreamSocket {
    val listener = channel as? ServerSocketChannel ?: throw ErrnoException(Errno.INVAL)
    val accepted = listener.accept() ?: throw ErrnoException(Errno.AGAIN)
    return StreamSocket(family, accepted)
  }

  override fun connect(address: InetSocketAddress) {
    val socket = connection()
    bound?.let(socket::bind)
    if (!socket.connect(address)) throw ErrnoException(Errno.INPROGRESS)
  }

  override fun finishConnecting() {
    val socket = connection()
    if (socket.isConnectionPending && !socket.finishConnect()) {
      throw ErrnoException(Errno.INPROGRESS)
    }
  }

  fun shutdown(
    input: Boolean,
    output: Boolean,
  ) {
    val socket = connection()
    if (input) socket.shutdownInput()
    if (output) socket.shutdownOutput()
  }

  override fun read(buffer: ByteBuffer) {
    if (buffer.hasRemaining() && connection().read(buffer) == 0) throw ErrnoException(Errno.AGAIN)
  }

  override fun write(buffer: ByteBuffer) {
    if (buffer.hasRemaining() && connection().write(buffer) == 0) throw ErrnoException(Errno.AGAIN)
  }

  private fun connection() = channel as? SocketChannel ?: throw ErrnoException(Errno.NOTCONN)
}

/** A UDP socket. */
internal class DatagramSocket(
  override val family: ProtocolFamily,
) : Socket() {
  private var usesIpv6 = family.isIpv6

  override val channel: DatagramChannel =
    try {
      DatagramChannel.open(family)
    } catch (e: UnsupportedOperationException) {
      // The device has no IPv6. Go is told that it always does, and uses such a socket for IPv4.
      usesIpv6 = false
      DatagramChannel.open(StandardProtocolFamily.INET)
    }

  private var isIpv6Only = false

  init {
    channel.configureBlocking(false)
  }

  override val remoteAddress get() = channel.remoteAddress as InetSocketAddress?

  /**
   * Has nothing to do with IPv4 from now on. Java has no way to ask for that, so [receive] ignores
   * what comes over IPv4, and [Network.bind] lets another socket have the same port for it.
   */
  fun setIpv6Only() {
    if (!usesIpv6) throw ErrnoException(Errno.AFNOSUPPORT)
    isIpv6Only = true
  }

  /** Whether this is for only IPv6 and [other] is for only IPv4. */
  infix fun complements(other: DatagramSocket) = isIpv6Only && !other.usesIpv6

  override fun bind(address: InetSocketAddress) {
    // Android's "any address" is always IPv6's, which it then refuses to use for an IPv4 socket.
    val isIpv4Any = !usesIpv6 && address.address.isAnyLocalAddress
    channel.bind(if (isIpv4Any) InetSocketAddress(IPV4_ANY, address.port) else address)
  }

  override fun connect(address: InetSocketAddress) {
    channel.connect(address)
  }

  override fun finishConnecting() = Unit

  fun receive(buffer: ByteBuffer): SocketAddress {
    val start = buffer.position()
    while (true) {
      val sender = channel.receive(buffer) ?: throw ErrnoException(Errno.AGAIN)
      if (!isIpv6Only || (sender as InetSocketAddress).address !is Inet4Address) return sender
      buffer.position(start)
    }
  }

  fun send(
    buffer: ByteBuffer,
    address: InetSocketAddress,
  ) = checkSent(buffer) { channel.send(buffer, address) }

  override fun read(buffer: ByteBuffer) {
    receive(buffer)
  }

  override fun write(buffer: ByteBuffer) = checkSent(buffer) { channel.write(buffer) }

  /** A datagram goes all at once or not at all, but an empty one looks like neither. */
  private inline fun checkSent(
    buffer: ByteBuffer,
    send: () -> Int,
  ) {
    val empty = !buffer.hasRemaining()
    if (send() == 0 && !empty) throw ErrnoException(Errno.AGAIN)
  }

  private companion object {
    val IPV4_ANY: InetAddress = InetAddress.getByAddress(ByteArray(4))
  }
}

/**
 * The addresses for a name. It can be read once they have been looked up, which has to happen on
 * another thread because Java can only do it by waiting.
 */
internal class NameLookup(
  name: String,
  executor: Executor,
  onDone: () -> Unit,
) : Descriptor() {
  @Volatile
  private var result: Result<ByteBuffer>? = null

  val isDone get() = result != null

  init {
    executor.execute {
      result = runCatching { encode(InetAddress.getAllByName(name)) }
      onDone()
    }
  }

  override fun read(buffer: ByteBuffer) {
    val addresses =
      (result ?: throw ErrnoException(Errno.AGAIN)).getOrElse {
        throw ErrnoException(if (it is IOException) errnoFor(it) else Errno.IO)
      }
    while (addresses.hasRemaining() && buffer.remaining() >= ENTRY_BYTES) {
      repeat(ENTRY_BYTES) { buffer.put(addresses.get()) }
    }
  }

  override fun write(buffer: ByteBuffer) = throw ErrnoException(Errno.NOTSUP)

  override fun close() = Unit

  private fun encode(addresses: Array<InetAddress>): ByteBuffer {
    val buffer =
      ByteBuffer.allocate(addresses.size * ENTRY_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    for (address in addresses) {
      buffer.put(address.toIpv6Bytes()).putInt((address as? Inet6Address)?.scopeId ?: 0)
    }
    buffer.flip()
    return buffer
  }

  private companion object {
    const val ENTRY_BYTES = 20
  }
}

/** This as an IPv6 address, into which IPv4 ones are mapped. */
internal fun InetAddress.toIpv6Bytes(): ByteArray =
  when (this) {
    is Inet4Address -> ByteArray(10) + byteArrayOf(-1, -1) + address
    else -> address
  }

internal val ProtocolFamily.isIpv6 get() = this == StandardProtocolFamily.INET6
