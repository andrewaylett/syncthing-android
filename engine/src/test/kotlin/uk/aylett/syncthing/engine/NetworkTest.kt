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

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily.INET
import java.net.StandardProtocolFamily.INET6
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

class NetworkTest {
  private val network = Network()
  private val loopback = InetSocketAddress(InetAddress.getLoopbackAddress(), 0)
  private val data = "hello".encodeToByteArray()

  @AfterEach
  fun close() = network.close()

  @Test
  fun `connects, transfers data and sees the other end close`() {
    val listener = listen()
    val client = network.openStream(INET6)
    assertFails(Errno.INPROGRESS) {
      network.socket(client).connect(network.socket(listener).localAddress!!)
    }

    awaitReady(listener)
    val server = network.accept(listener)
    awaitReady(client, isWrite = true)
    network.socket(client).finishConnecting()

    assertFails(Errno.AGAIN) { read(server) }
    network[client].write(ByteBuffer.wrap(data))
    awaitReady(server)
    assertArrayEquals(data, read(server))

    network.close(client)
    awaitReady(server)
    assertEquals(0, read(server).size)
  }

  @Test
  fun `reports a refused connection when asked how it went`() {
    val listener = listen()
    val address = network.socket(listener).localAddress!!
    network.close(listener)

    val client = network.openStream(INET6)
    val error =
      when (val immediate = errnoOf { network.socket(client).connect(address) }) {
        Errno.INPROGRESS -> {
          awaitReady(client, isWrite = true)
          errnoOf { network.socket(client).finishConnecting() }
        }

        else -> {
          immediate
        }
      }
    assertEquals(Errno.CONNREFUSED, error)
  }

  @Test
  fun `a closed listener gives up its port at once, even after being polled`() {
    val first = listen()
    val address = network.socket(first).localAddress!!
    network.poll(listOf(Network.Interest(first, isWrite = false)), 0)
    network.close(first)

    val second = network.openStream(INET6)
    network.stream(second).bind(address)
    network.stream(second).listen(1)
    assertEquals(address.port, network.socket(second).localAddress!!.port)
  }

  @Test
  fun `exchanges datagrams`() {
    val (from, to) = List(2) { network.openDatagram(INET6) }
    network.socket(from).bind(loopback)
    network.socket(to).bind(loopback)
    assertFails(Errno.AGAIN) { read(to) }

    val sender = network.socket(from) as DatagramSocket
    sender.send(ByteBuffer.wrap(data), network.socket(to).localAddress!!)
    awaitReady(to)
    val received = ByteBuffer.allocate(100)
    val source = (network.socket(to) as DatagramSocket).receive(received)
    assertEquals(sender.localAddress, source)
    assertArrayEquals(data, received.array().copyOf(received.position()))
  }

  @Test
  fun `an IPv4 socket can listen on every address`() {
    val socket = network.openDatagram(INET)
    // What Android has for "any address" is IPv6's, whichever family it is for.
    network.bind(socket, InetSocketAddress(InetAddress.getByName("::"), 0))
    assertTrue(network.socket(socket).localAddress!!.address is Inet4Address)
  }

  @Test
  fun `sockets for IPv4 and for only IPv6 can share a port, and keep to their own`() {
    val ipv6 = network.openDatagram(INET6)
    // Not every machine that runs this has IPv6.
    assumeTrue(errnoOf { datagram(ipv6).setIpv6Only() } == Errno.SUCCESS)
    val ipv4 = network.openDatagram(INET)
    network.bind(ipv6, InetSocketAddress(InetAddress.getByName("::"), 0))
    val port = datagram(ipv6).localAddress!!.port
    network.bind(ipv4, InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))

    val sender = datagram(network.openDatagram(INET6))
    for ((address, receiver) in listOf("127.0.0.1" to ipv4, "::1" to ipv6)) {
      val target = InetSocketAddress(InetAddress.getByName(address), port)
      sender.send(ByteBuffer.wrap(data), target)
      awaitReady(receiver)
      assertArrayEquals(data, read(receiver))
    }
    assertFails(Errno.AGAIN) { read(ipv4) }
    assertFails(Errno.AGAIN) { read(ipv6) }
  }

  @Test
  fun `sockets that are both for IPv4 cannot share a port`() {
    val (first, second) = List(2) { network.openDatagram(INET) }
    network.bind(first, loopback)
    val address = datagram(first).localAddress!!
    assertFails(Errno.ADDRINUSE) { network.bind(second, address) }
  }

  @Test
  fun `only what is ready now is reported as ready`() {
    val listener = listen()
    val client = network.openStream(INET6)
    errnoOf { network.socket(client).connect(network.socket(listener).localAddress!!) }
    awaitReady(listener)
    network.accept(listener)
    assertEquals(
      emptyList<Int>(),
      network.poll(listOf(Network.Interest(listener, isWrite = false)), 0),
    )
  }

  @Test
  fun `polling stops when the time is up`() {
    val started = System.nanoTime()
    val ready = network.poll(listOf(Network.Interest(listen(), isWrite = false)), 20_000_000)
    assertEquals(emptyList<Int>(), ready)
    assertTrue(System.nanoTime() - started >= 20_000_000)
  }

  @Test
  fun `looks up names without waiting for the answer`() {
    val lookup = network.lookUp("localhost")
    awaitReady(lookup)
    val addresses = read(lookup)
    assertEquals(0, addresses.size % 20)
    val first = InetAddress.getByAddress(addresses.copyOf(16))
    assertTrue(first.isLoopbackAddress, first.toString())
  }

  @Test
  fun `a name that does not exist is an error to read`() {
    val lookup = network.lookUp("does-not-exist.invalid")
    awaitReady(lookup)
    assertFails(Errno.NOENT) { read(lookup) }
  }

  private fun listen(): Int {
    val listener = network.openStream(INET6)
    network.stream(listener).bind(loopback)
    network.stream(listener).listen(10)
    return listener
  }

  private fun datagram(descriptor: Int) = network.socket(descriptor) as DatagramSocket

  private fun read(descriptor: Int): ByteArray {
    val buffer = ByteBuffer.allocate(100)
    network[descriptor].read(buffer)
    return buffer.array().copyOf(buffer.position())
  }

  private fun awaitReady(
    descriptor: Int,
    isWrite: Boolean = false,
  ) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    val interests = listOf(Network.Interest(descriptor, isWrite))
    while (network.poll(interests, TimeUnit.SECONDS.toNanos(1)).isEmpty()) {
      check(System.nanoTime() < deadline) { "$descriptor never became ready" }
    }
  }

  private fun assertFails(
    errno: Int,
    action: () -> Unit,
  ) = assertEquals(errno, errnoOf(action))
}
