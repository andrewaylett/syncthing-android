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

import java.net.InetSocketAddress
import java.net.ProtocolFamily
import java.net.StandardSocketOptions
import java.nio.channels.CancelledKeyException
import java.nio.channels.ClosedChannelException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Syncthing's sockets, and the one place where its thread waits.
 *
 * Everything but the looking up of names happens on that thread.
 */
internal class Network : AutoCloseable {
  // WASI hands out the lowest number that is free, so it will not get this far.
  private val descriptors = Handles<Descriptor>(first = FIRST_DESCRIPTOR)
  private val selector = Selector.open()
  private val lookups =
    Executors.newCachedThreadPool { Thread(it, "syncthing-dns").apply { isDaemon = true } }

  /** Whether [descriptor] is one of ours, rather than a file. */
  operator fun contains(descriptor: Int) = descriptor >= FIRST_DESCRIPTOR

  operator fun get(descriptor: Int): Descriptor =
    descriptors.find(descriptor) ?: throw ErrnoException(Errno.BADF)

  fun socket(descriptor: Int): Socket =
    this[descriptor] as? Socket ?: throw ErrnoException(Errno.INVAL)

  fun openStream(family: ProtocolFamily): Int = descriptors.add(StreamSocket(family))

  fun openDatagram(family: ProtocolFamily): Int = descriptors.add(DatagramSocket(family))

  fun bind(
    descriptor: Int,
    address: InetSocketAddress,
  ) {
    val socket = socket(descriptor)
    if (socket is DatagramSocket) allowSharing(socket, address.port)
    socket.bind(address)
  }

  /**
   * Lets [socket] have the same [port] as another of ours, if one is for IPv4 and the other for only
   * IPv6. To the operating system the latter is for both, so it would say that the port was taken.
   *
   * Asking for this only when it is needed means that a port that somebody else has is still an error.
   */
  private fun allowSharing(
    socket: DatagramSocket,
    port: Int,
  ) {
    if (port == 0) return
    val others =
      descriptors.values.filterIsInstance<DatagramSocket>().filter {
        it.localAddress?.port == port && (it complements socket || socket complements it)
      }
    if (others.isEmpty()) return
    (others + socket).forEach { it.setOption(StandardSocketOptions.SO_REUSEADDR, true) }
  }

  fun accept(descriptor: Int): Int = descriptors.add(stream(descriptor).accept())

  fun stream(descriptor: Int): StreamSocket =
    this[descriptor] as? StreamSocket ?: throw ErrnoException(Errno.NOTSUP)

  fun lookUp(name: String): Int = descriptors.add(NameLookup(name, lookups) { selector.wakeup() })

  fun close(descriptor: Int) {
    this[descriptor].close()
    descriptors.remove(descriptor)
    // Java leaves the socket open, holding its port, until the selector has let go of it.
    selector.selectNow()
    selector.selectedKeys().clear()
  }

  /** Something to wait for: that [descriptor] can be read from, or that it can be written to. */
  data class Interest(
    val descriptor: Int,
    val isWrite: Boolean,
  )

  /**
   * Waits until at least one of [interests] is ready, or for [timeoutNanos] if that is not null.
   * Returns the positions of those that are. It may return none early.
   *
   * What is wrong is also ready, as trying to use it is how to find out what is the matter.
   */
  fun poll(
    interests: List<Interest>,
    timeoutNanos: Long?,
  ): List<Int> {
    val operations = HashMap<Socket, Int>()
    var isReady = false
    for ((descriptor, isWrite) in interests) {
      when (val target = descriptors.find(descriptor)) {
        is Socket -> {
          val operation = if (isWrite) target.writeOperation else target.readOperation
          operations.merge(target, operation, Int::or)
        }

        is NameLookup -> {
          isReady = isReady || target.isDone
        }

        // Files are always ready.
        null -> {
          isReady = true
        }
      }
    }
    if (!watch(operations)) isReady = true

    val selected = selector.selectedKeys()
    selected.clear()
    when {
      isReady || timeoutNanos == 0L -> selector.selectNow()

      timeoutNanos == null -> selector.select()

      // Rounded up, as zero would mean for ever.
      else -> selector.select(TimeUnit.NANOSECONDS.toMillis(timeoutNanos + NANOS_PER_MILLI - 1))
    }

    return interests.indices.filter { index ->
      val (descriptor, isWrite) = interests[index]
      when (val target = descriptors.find(descriptor)) {
        is Socket -> {
          val operation = if (isWrite) target.writeOperation else target.readOperation
          val key = target.channel.keyFor(selector)
          // A key that was not selected still has whatever was ready the last time that it was.
          key == null || !key.isValid || (key in selected && key.readyOps() and operation != 0)
        }

        is NameLookup -> {
          target.isDone
        }

        null -> {
          true
        }
      }
    }
  }

  /** Makes the selector look out for just [operations]. Returns false if it cannot for some. */
  private fun watch(operations: Map<Socket, Int>): Boolean {
    for (key in selector.keys()) {
      if (key.isValid && key.attachment() !in operations) key.interestOps(0)
    }
    var watching = true
    for ((socket, wanted) in operations) {
      try {
        val key: SelectionKey? = socket.channel.keyFor(selector)
        if (key == null) {
          socket.channel.register(selector, wanted, socket)
        } else if (key.interestOps() != wanted) {
          key.interestOps(wanted)
        }
      } catch (e: ClosedChannelException) {
        watching = false
      } catch (e: CancelledKeyException) {
        watching = false
      }
    }
    return watching
  }

  override fun close() {
    descriptors.values.forEach(Descriptor::close)
    selector.close()
    lookups.shutdownNow()
  }

  private companion object {
    const val FIRST_DESCRIPTOR = 1 shl 20
    const val NANOS_PER_MILLI = 1_000_000L
  }
}
