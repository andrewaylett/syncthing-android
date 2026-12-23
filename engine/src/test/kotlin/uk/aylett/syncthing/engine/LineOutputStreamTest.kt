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

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LineOutputStreamTest {
  @Test
  fun `only complete lines are passed on, however they were written`() {
    val lines = mutableListOf<String>()
    LineOutputStream(lines::add).run {
      write("caf".encodeToByteArray())
      write("é\nsecond\n\nunfinished".encodeToByteArray())
    }
    assertEquals(listOf("café", "second", ""), lines)
  }
}
