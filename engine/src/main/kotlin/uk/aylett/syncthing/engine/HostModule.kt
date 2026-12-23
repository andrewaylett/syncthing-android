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
import run.endive.wasm.types.FunctionType
import run.endive.wasm.types.ValType

/**
 * Collects the functions that make up one WASM import module.
 *
 * Arguments arrive as `long`s whatever their type, which is Endive's calling convention; see the
 * extensions below for unpacking them.
 */
internal class HostModule(
  private val name: String,
) {
  private val collected = mutableListOf<HostFunction>()

  val functions: Array<HostFunction> get() = collected.toTypedArray()

  /** Adds a function returning an i32. */
  fun int(
    name: String,
    vararg parameters: ValType,
    body: (Memory, LongArray) -> Int,
  ) = add(name, parameters, ValType.I32) { memory, args -> body(memory, args).toLong() }

  /** Adds a function returning an i64. */
  fun long(
    name: String,
    vararg parameters: ValType,
    body: (Memory, LongArray) -> Long,
  ) = add(name, parameters, ValType.I64, body)

  /** Adds a function returning an f64. */
  fun double(
    name: String,
    vararg parameters: ValType,
    body: (Memory, LongArray) -> Double,
  ) = add(name, parameters, ValType.F64) { memory, args -> body(memory, args).toRawBits() }

  /** Adds a function returning nothing. */
  fun unit(
    name: String,
    vararg parameters: ValType,
    body: (Memory, LongArray) -> Unit,
  ) = add(name, parameters, null) { memory, args ->
    body(memory, args)
    0
  }

  private fun add(
    function: String,
    parameters: Array<out ValType>,
    result: ValType?,
    body: (Memory, LongArray) -> Long,
  ) {
    collected +=
      HostFunction(name, function, FunctionType.of(parameters.asList(), listOfNotNull(result))) {
        instance,
        args,
        ->
        val value = body(instance.memory(), args)
        if (result == null) null else longArrayOf(value)
      }
  }
}

internal fun LongArray.int(index: Int): Int = this[index].toInt()

internal fun LongArray.double(index: Int): Double = Double.fromBits(this[index])

/** The bytes at the address in argument [index], whose length is in the argument after it. */
internal fun Memory.bytes(
  args: LongArray,
  index: Int,
): ByteArray = readBytes(args.int(index), args.int(index + 1))

/**
 * Copies [bytes] to the buffer whose address is in argument [index] and whose capacity is in the one
 * after it. Returns the length of [bytes]; if they did not all fit, the caller comes back with a
 * bigger buffer.
 */
internal fun Memory.fill(
  args: LongArray,
  index: Int,
  bytes: ByteArray,
): Int {
  write(args.int(index), bytes, 0, minOf(bytes.size, args.int(index + 1)))
  return bytes.size
}
