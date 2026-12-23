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

package backend

import "errors"

// OpenLevelDBRO would open the database of a Syncthing older than 2.0, for migration. There has never
// been one of those under WASI, and LevelDB does not compile for it.
func OpenLevelDBRO(string) (Backend, error) {
	return nil, errors.New("LevelDB is not supported on this platform")
}
