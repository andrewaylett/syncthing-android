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
import java.net.BindException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.UnknownHostException
import java.nio.channels.AlreadyConnectedException
import java.nio.channels.ClosedChannelException
import java.nio.channels.NotYetBoundException
import java.nio.channels.NotYetConnectedException

/** The numbers that WASI gives to errors, or those of them that sockets can produce. */
internal object Errno {
  const val SUCCESS = 0
  const val ACCES = 2
  const val ADDRINUSE = 3
  const val ADDRNOTAVAIL = 4
  const val AFNOSUPPORT = 5
  const val AGAIN = 6
  const val BADF = 8
  const val CONNREFUSED = 14
  const val CONNRESET = 15
  const val HOSTUNREACH = 23
  const val INPROGRESS = 26
  const val INVAL = 28
  const val IO = 29
  const val ISCONN = 30
  const val MSGSIZE = 35
  const val NETUNREACH = 40
  const val NOENT = 44
  const val NOPROTOOPT = 50
  const val NOTCONN = 53
  const val NOTSUP = 58
  const val PIPE = 64
  const val PROTOTYPE = 67
  const val TIMEDOUT = 73
}

/** Thrown to report an error that has not come from Java. */
internal class ErrnoException(
  val errno: Int,
) : RuntimeException("errno $errno")

/** Runs [action] and returns the error number that describes how it went. */
internal inline fun errnoOf(action: () -> Unit): Int =
  try {
    action()
    Errno.SUCCESS
  } catch (e: ErrnoException) {
    e.errno
  } catch (e: IOException) {
    errnoFor(e)
  } catch (e: UnsupportedOperationException) {
    Errno.NOPROTOOPT
  } catch (e: IllegalArgumentException) {
    Errno.INVAL
  } catch (e: AlreadyConnectedException) {
    Errno.ISCONN
  } catch (e: NotYetConnectedException) {
    Errno.NOTCONN
  } catch (e: NotYetBoundException) {
    Errno.INVAL
  } catch (e: SecurityException) {
    Errno.ACCES
  }

/**
 * Java has classes for a few errors, and for the rest there is only the text that the operating
 * system supplies. Android puts the error's name in that text as well.
 */
internal fun errnoFor(e: IOException): Int {
  val message = e.message.orEmpty()
  val described =
    DESCRIPTIONS.entries.firstOrNull { (text, _) -> message.contains(text, ignoreCase = true) }
  return when {
    described != null -> described.value
    e is ClosedChannelException -> Errno.BADF
    e is UnknownHostException -> Errno.NOENT
    e is BindException -> Errno.ADDRINUSE
    e is ConnectException || e is PortUnreachableException -> Errno.CONNREFUSED
    e is NoRouteToHostException -> Errno.HOSTUNREACH
    else -> Errno.IO
  }
}

private val DESCRIPTIONS =
  mapOf(
    "address already in use" to Errno.ADDRINUSE,
    "EADDRINUSE" to Errno.ADDRINUSE,
    "cannot assign requested address" to Errno.ADDRNOTAVAIL,
    "EADDRNOTAVAIL" to Errno.ADDRNOTAVAIL,
    "permission denied" to Errno.ACCES,
    "EACCES" to Errno.ACCES,
    "operation not permitted" to Errno.ACCES,
    "EPERM" to Errno.ACCES,
    "connection refused" to Errno.CONNREFUSED,
    "ECONNREFUSED" to Errno.CONNREFUSED,
    "connection reset" to Errno.CONNRESET,
    "ECONNRESET" to Errno.CONNRESET,
    "broken pipe" to Errno.PIPE,
    "EPIPE" to Errno.PIPE,
    "timed out" to Errno.TIMEDOUT,
    "ETIMEDOUT" to Errno.TIMEDOUT,
    "network is unreachable" to Errno.NETUNREACH,
    "ENETUNREACH" to Errno.NETUNREACH,
    "no route to host" to Errno.HOSTUNREACH,
    "EHOSTUNREACH" to Errno.HOSTUNREACH,
    "message too long" to Errno.MSGSIZE,
    "EMSGSIZE" to Errno.MSGSIZE,
  )
