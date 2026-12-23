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

/*
 * SQLite's operating system layer, for WASI.
 *
 * SQLite's own Unix layer needs file locks and mmap, which WASI has not got. We need neither.
 * Every connection to a database lives in this one module instance, so locks are fields in a
 * struct, and the memory that WAL mode shares between connections is simply malloc'd.
 *
 * The other side of that bargain is that NOTHING else may open the same database. SQLite would
 * not notice, and the file would be corrupted.
 *
 * The locking rules are SQLite's own: https://sqlite.org/lockingv3.html and
 * https://sqlite.org/walformat.html#wal_locks. The module is single-threaded, so nothing here is
 * atomic, and nothing here waits: a lock that is taken returns SQLITE_BUSY at once.
 */

#include "sqlite3.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define MAX_PATH 4096
#define SHM_REGION_BYTES 32768

/* What all of the connections to one file share. */
typedef struct Shared Shared;
struct Shared {
  char *path;
  int refs;

  int readers;       /* connections holding SHARED or more */
  struct File *writer;  /* holds RESERVED or more */
  int pending;       /* the writer is waiting for readers to leave */

  int shm_refs;
  int shm_regions;
  char **shm;        /* each SHM_REGION_BYTES long; never moved, as SQLite keeps pointers */
  int shm_shared[SQLITE_SHM_NLOCK];
  struct File *shm_exclusive[SQLITE_SHM_NLOCK];

  Shared *next;
};

typedef struct File File;
struct File {
  sqlite3_file base;
  int fd;
  int lock;
  int delete_on_close;
  char *path;
  Shared *shared;    /* null for anything but a main database */
  int shm_mapped;
  unsigned shm_held_shared;
  unsigned shm_held_exclusive;
};

static Shared *all_shared;

static Shared *shared_acquire(const char *path) {
  for (Shared *s = all_shared; s; s = s->next) {
    if (strcmp(s->path, path) == 0) {
      s->refs++;
      return s;
    }
  }
  Shared *s = calloc(1, sizeof *s);
  if (!s) return NULL;
  s->path = strdup(path);
  if (!s->path) {
    free(s);
    return NULL;
  }
  s->refs = 1;
  s->next = all_shared;
  all_shared = s;
  return s;
}

static void shm_free(Shared *s) {
  for (int i = 0; i < s->shm_regions; i++) free(s->shm[i]);
  free(s->shm);
  s->shm = NULL;
  s->shm_regions = 0;
}

static void shared_release(Shared *s) {
  if (--s->refs > 0) return;
  Shared **link = &all_shared;
  while (*link != s) link = &(*link)->next;
  *link = s->next;
  shm_free(s);
  free(s->path);
  free(s);
}

/* ---- Files ---- */

static int file_unlock(sqlite3_file *base, int level) {
  File *f = (File *)base;
  Shared *s = f->shared;
  if (!s || f->lock <= level) return SQLITE_OK;
  if (s->writer == f) {
    s->writer = NULL;
    s->pending = 0;
  }
  if (level == SQLITE_LOCK_NONE) s->readers--;
  f->lock = level;
  return SQLITE_OK;
}

static int shm_unmap(sqlite3_file *base, int delete_it) {
  File *f = (File *)base;
  Shared *s = f->shared;
  (void)delete_it; /* there is no file to delete */
  if (!f->shm_mapped) return SQLITE_OK;
  for (int i = 0; i < SQLITE_SHM_NLOCK; i++) {
    if (f->shm_held_shared & (1u << i)) s->shm_shared[i]--;
    if (f->shm_held_exclusive & (1u << i)) s->shm_exclusive[i] = NULL;
  }
  f->shm_held_shared = f->shm_held_exclusive = 0;
  f->shm_mapped = 0;
  /* Losing the WAL index is safe: the next connection rebuilds it from the WAL. */
  if (--s->shm_refs == 0) shm_free(s);
  return SQLITE_OK;
}

static int file_close(sqlite3_file *base) {
  File *f = (File *)base;
  if (f->shared) {
    shm_unmap(base, 0);
    file_unlock(base, SQLITE_LOCK_NONE);
    shared_release(f->shared);
    f->shared = NULL;
  }
  int rc = close(f->fd) == 0 ? SQLITE_OK : SQLITE_IOERR_CLOSE;
  if (f->delete_on_close) unlink(f->path);
  free(f->path);
  f->path = NULL;
  return rc;
}

static int file_read(sqlite3_file *base, void *buf, int n, sqlite3_int64 offset) {
  File *f = (File *)base;
  int done = 0;
  while (done < n) {
    ssize_t got = pread(f->fd, (char *)buf + done, n - done, offset + done);
    if (got < 0 && errno == EINTR) continue;
    if (got < 0) return SQLITE_IOERR_READ;
    if (got == 0) {
      /* SQLite relies on the rest being zeroed. */
      memset((char *)buf + done, 0, n - done);
      return SQLITE_IOERR_SHORT_READ;
    }
    done += got;
  }
  return SQLITE_OK;
}

static int file_write(sqlite3_file *base, const void *buf, int n, sqlite3_int64 offset) {
  File *f = (File *)base;
  int done = 0;
  while (done < n) {
    ssize_t put = pwrite(f->fd, (const char *)buf + done, n - done, offset + done);
    if (put < 0 && errno == EINTR) continue;
    if (put < 0) return errno == ENOSPC ? SQLITE_FULL : SQLITE_IOERR_WRITE;
    if (put == 0) return SQLITE_IOERR_WRITE;
    done += put;
  }
  return SQLITE_OK;
}

static int file_truncate(sqlite3_file *base, sqlite3_int64 size) {
  return ftruncate(((File *)base)->fd, size) == 0 ? SQLITE_OK : SQLITE_IOERR_TRUNCATE;
}

static int file_sync(sqlite3_file *base, int flags) {
  (void)flags;
  return fsync(((File *)base)->fd) == 0 ? SQLITE_OK : SQLITE_IOERR_FSYNC;
}

static int file_size(sqlite3_file *base, sqlite3_int64 *size) {
  struct stat st;
  if (fstat(((File *)base)->fd, &st) != 0) return SQLITE_IOERR_FSTAT;
  *size = st.st_size;
  return SQLITE_OK;
}

static int file_lock(sqlite3_file *base, int level) {
  File *f = (File *)base;
  Shared *s = f->shared;
  if (!s || f->lock >= level) return SQLITE_OK;

  if (f->lock == SQLITE_LOCK_NONE) {
    if (s->pending) return SQLITE_BUSY;
    s->readers++;
    f->lock = SQLITE_LOCK_SHARED;
  }
  if (level == SQLITE_LOCK_SHARED) return SQLITE_OK;

  if (s->writer && s->writer != f) return SQLITE_BUSY;
  s->writer = f;
  if (level == SQLITE_LOCK_RESERVED) {
    f->lock = SQLITE_LOCK_RESERVED;
    return SQLITE_OK;
  }

  /* Keep PENDING even if we fail, so that new readers cannot starve us out. */
  s->pending = 1;
  f->lock = SQLITE_LOCK_PENDING;
  if (s->readers > 1) return SQLITE_BUSY;
  f->lock = SQLITE_LOCK_EXCLUSIVE;
  return SQLITE_OK;
}

static int file_check_reserved(sqlite3_file *base, int *out) {
  File *f = (File *)base;
  *out = f->shared && f->shared->writer != NULL;
  return SQLITE_OK;
}

static int file_control(sqlite3_file *base, int op, void *arg) {
  (void)base;
  (void)op;
  (void)arg;
  return SQLITE_NOTFOUND;
}

static int file_sector_size(sqlite3_file *base) {
  (void)base;
  return 4096;
}

static int file_characteristics(sqlite3_file *base) {
  (void)base;
  return 0;
}

/* ---- The memory WAL mode shares ---- */

static int shm_map(sqlite3_file *base, int region, int size, int extend, void volatile **out) {
  File *f = (File *)base;
  Shared *s = f->shared;
  *out = NULL;
  if (!s || size != SHM_REGION_BYTES) return SQLITE_IOERR_SHMMAP;
  if (!f->shm_mapped) {
    f->shm_mapped = 1;
    s->shm_refs++;
  }
  if (region >= s->shm_regions) {
    if (!extend) return SQLITE_OK;
    char **grown = realloc(s->shm, (region + 1) * sizeof *grown);
    if (!grown) return SQLITE_IOERR_NOMEM;
    s->shm = grown;
    while (s->shm_regions <= region) {
      char *memory = calloc(1, SHM_REGION_BYTES);
      if (!memory) return SQLITE_IOERR_NOMEM;
      s->shm[s->shm_regions++] = memory;
    }
  }
  *out = s->shm[region];
  return SQLITE_OK;
}

static int shm_lock(sqlite3_file *base, int offset, int n, int flags) {
  File *f = (File *)base;
  Shared *s = f->shared;
  unsigned mask = ((1u << n) - 1) << offset;

  if (flags & SQLITE_SHM_UNLOCK) {
    for (int i = offset; i < offset + n; i++) {
      if (f->shm_held_shared & (1u << i)) s->shm_shared[i]--;
      if (f->shm_held_exclusive & (1u << i)) s->shm_exclusive[i] = NULL;
    }
    f->shm_held_shared &= ~mask;
    f->shm_held_exclusive &= ~mask;
    return SQLITE_OK;
  }

  if (flags & SQLITE_SHM_SHARED) {
    if (f->shm_held_shared & mask) return SQLITE_OK;
    if (s->shm_exclusive[offset] && s->shm_exclusive[offset] != f) return SQLITE_BUSY;
    s->shm_shared[offset]++;
    f->shm_held_shared |= mask;
    return SQLITE_OK;
  }

  for (int i = offset; i < offset + n; i++) {
    int mine = (f->shm_held_shared >> i) & 1;
    if (s->shm_shared[i] > mine) return SQLITE_BUSY;
    if (s->shm_exclusive[i] && s->shm_exclusive[i] != f) return SQLITE_BUSY;
  }
  for (int i = offset; i < offset + n; i++) s->shm_exclusive[i] = f;
  f->shm_held_exclusive |= mask;
  return SQLITE_OK;
}

static void shm_barrier(sqlite3_file *base) { (void)base; }

static const sqlite3_io_methods io_methods = {
    2,
    file_close,
    file_read,
    file_write,
    file_truncate,
    file_sync,
    file_size,
    file_lock,
    file_unlock,
    file_check_reserved,
    file_control,
    file_sector_size,
    file_characteristics,
    shm_map,
    shm_lock,
    shm_barrier,
    shm_unmap,
    NULL,
    NULL,
};

/* ---- The VFS ---- */

static int vfs_randomness(sqlite3_vfs *vfs, int n, char *out) {
  (void)vfs;
  /* getentropy takes at most 256 bytes at a time. */
  for (int done = 0; done < n;) {
    int chunk = n - done > 256 ? 256 : n - done;
    if (getentropy(out + done, chunk) != 0) return done;
    done += chunk;
  }
  return n;
}

static int temp_name(char *out, size_t size) {
  const char *dir = getenv("SQLITE_TMPDIR");
  unsigned long long id;
  vfs_randomness(NULL, sizeof id, (char *)&id);
  int n = snprintf(out, size, "%s/sqlite-%016llx", dir ? dir : "/tmp", id);
  return n > 0 && (size_t)n < size ? SQLITE_OK : SQLITE_CANTOPEN;
}

static int vfs_open(sqlite3_vfs *vfs, const char *name, sqlite3_file *base, int flags,
                    int *out_flags) {
  File *f = (File *)base;
  char temp[MAX_PATH];
  (void)vfs;
  memset(f, 0, sizeof *f);

  if (!name) {
    int rc = temp_name(temp, sizeof temp);
    if (rc != SQLITE_OK) return rc;
    name = temp;
  }

  int mode = flags & SQLITE_OPEN_READWRITE ? O_RDWR : O_RDONLY;
  if (flags & SQLITE_OPEN_CREATE) mode |= O_CREAT;
  if (flags & SQLITE_OPEN_EXCLUSIVE) mode |= O_EXCL;
  f->fd = open(name, mode, 0600);
  if (f->fd < 0) return SQLITE_CANTOPEN;

  f->path = strdup(name);
  if (!f->path) {
    close(f->fd);
    return SQLITE_NOMEM;
  }
  f->delete_on_close = (flags & SQLITE_OPEN_DELETEONCLOSE) != 0;
  if (flags & SQLITE_OPEN_MAIN_DB) {
    f->shared = shared_acquire(name);
    if (!f->shared) {
      close(f->fd);
      free(f->path);
      return SQLITE_NOMEM;
    }
  }
  if (out_flags) *out_flags = flags;
  f->base.pMethods = &io_methods;
  return SQLITE_OK;
}

static int vfs_delete(sqlite3_vfs *vfs, const char *name, int sync_dir) {
  (void)vfs;
  /* WASI cannot open a directory for syncing, so sync_dir is ignored. */
  (void)sync_dir;
  if (unlink(name) == 0) return SQLITE_OK;
  return errno == ENOENT ? SQLITE_IOERR_DELETE_NOENT : SQLITE_IOERR_DELETE;
}

static int vfs_access(sqlite3_vfs *vfs, const char *name, int flags, int *out) {
  struct stat st;
  (void)vfs;
  *out = stat(name, &st) == 0;
  /* An empty file counts as absent, as in SQLite's own Unix layer. */
  if (*out && flags == SQLITE_ACCESS_EXISTS && S_ISREG(st.st_mode) && st.st_size == 0) *out = 0;
  return SQLITE_OK;
}

static int vfs_full_pathname(sqlite3_vfs *vfs, const char *name, int size, char *out) {
  (void)vfs;
  /* The locks are keyed on this, so there must be one spelling per file. We only accept absolute
   * paths, and leave it to the caller to always spell a path the same way. */
  if (name[0] != '/' || (int)strlen(name) >= size) return SQLITE_CANTOPEN;
  strcpy(out, name);
  return SQLITE_OK;
}

static int vfs_sleep(sqlite3_vfs *vfs, int micros) {
  (void)vfs;
  (void)micros;
  /* Sleeping cannot help: whoever holds the lock needs this thread in order to let go of it. */
  return 0;
}

static int vfs_current_time_int64(sqlite3_vfs *vfs, sqlite3_int64 *out) {
  struct timespec ts;
  (void)vfs;
  clock_gettime(CLOCK_REALTIME, &ts);
  *out = 210866760000000LL + ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
  return SQLITE_OK;
}

static int vfs_current_time(sqlite3_vfs *vfs, double *out) {
  sqlite3_int64 millis;
  vfs_current_time_int64(vfs, &millis);
  *out = millis / 86400000.0;
  return SQLITE_OK;
}

static int vfs_last_error(sqlite3_vfs *vfs, int n, char *out) {
  (void)vfs;
  (void)n;
  (void)out;
  return errno;
}

static sqlite3_vfs vfs = {
    .iVersion = 2,
    .szOsFile = sizeof(File),
    .mxPathname = MAX_PATH,
    .zName = "wasi",
    .xOpen = vfs_open,
    .xDelete = vfs_delete,
    .xAccess = vfs_access,
    .xFullPathname = vfs_full_pathname,
    .xRandomness = vfs_randomness,
    .xSleep = vfs_sleep,
    .xCurrentTime = vfs_current_time,
    .xGetLastError = vfs_last_error,
    .xCurrentTimeInt64 = vfs_current_time_int64,
};

int sqlite3_os_init(void) { return sqlite3_vfs_register(&vfs, 1); }

int sqlite3_os_end(void) { return SQLITE_OK; }

/* sqlite3_bind_text and _blob take a destructor, and the one we want is a cast -1. */
int bind_text(sqlite3_stmt *stmt, int i, const char *text, int n) {
  return sqlite3_bind_text(stmt, i, text, n, SQLITE_TRANSIENT);
}

int bind_blob(sqlite3_stmt *stmt, int i, const void *blob, int n) {
  /* A null pointer would bind NULL, which is not the same thing as an empty blob. */
  if (n == 0) return sqlite3_bind_zeroblob(stmt, i, 0);
  return sqlite3_bind_blob(stmt, i, blob, n, SQLITE_TRANSIENT);
}
