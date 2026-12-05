/*
 * libfdshim.so - buka /fdsafe/N dan /proc/self/fd/N sebagai dup(N).
 *
 * Android menutup file descriptor di atas 2 saat ProcessBuilder menjalankan
 * proses anak. Supaya file besar dari SAF/USB tetap bisa dibaca chdman tanpa
 * menyalinnya ke cache, aplikasi menaruh FD sumber di stdin (fd 0) dan FD
 * tujuan di stderr (fd 2), lalu chdman diberi path "/fdsafe/0" atau
 * "/fdsafe/2".
 *
 * Tanpa shim, chdman akan membuka ulang path /proc/self/fd/N. Untuk file SAF,
 * pembukaan ulang itu ditolak (EACCES). Shim ini menggantinya dengan dup(N),
 * sehingga isi file yang sudah terbuka langsung dipakai tanpa lookup path.
 *
 * PENTING: chdman juga menulis progres ke stderr (fd 2). Jika fd 2 adalah
 * file tujuan, teks progres akan masuk ke tengah data hasil ekstrak. Karena
 * itu, saat env PS2CHD_FD_OUTPUT=1 diset, konstruktor di bawah menyimpan fd 2
 * sebagai fd data, lalu mengganti fd 2 dengan /dev/null. Path /fdsafe/2.bin
 * mengembalikan dup(fd data), sedangkan progres/error dibuang. Aplikasi
 * memantau ukuran file tujuan untuk menghitung persentase.
 *
 * Library ini dimuat sebagai DT_NEEDED dari libchdman.so.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>

/* fd 2 asli (file tujuan) saat PS2CHD_FD_OUTPUT aktif. */
static int g_data_fd = -1;

static int is_fifo_path(const char *path) {
    if (path == NULL) return 0;
    size_t len = strlen(path);
    return len >= 5 && strcmp(path + len - 5, ".fifo") == 0;
}

static mode_t open_mode(int flags, va_list ap) {
    if (flags & (O_CREAT | O_TMPFILE)) {
        return (mode_t)va_arg(ap, int);
    }
    return 0;
}

static int real_open(const char *path, int flags, mode_t mode) {
    return (int)syscall(SYS_openat, AT_FDCWD, path, flags, mode);
}

static int real_openat(int dirfd, const char *path, int flags, mode_t mode) {
    return (int)syscall(SYS_openat, dirfd, path, flags, mode);
}

/*
 * Saat aplikasi meminta output langsung ke FD, fd 2 pada proses anak adalah
 * file tujuan. Simpan dulu, lalu arahkan fd 2 ke /dev/null supaya tulisan
 * progres dari chdman tidak merusak data. Konstruktor berjalan sebelum main,
 * jadi belum ada tulisan progres yang bisa bocor ke file tujuan.
 */
__attribute__((constructor))
static void fdshim_init(void) {
    const char *enabled = getenv("PS2CHD_FD_OUTPUT");
    if (enabled == NULL || enabled[0] == '\0' || strcmp(enabled, "0") == 0) {
        return;
    }
    int data = dup(2);
    if (data < 0) {
        return;
    }
    int devnull = real_open("/dev/null", O_WRONLY, 0);
    if (devnull >= 0) {
        (void)dup2(devnull, 2);
        (void)close(devnull);
    }
    g_data_fd = data;
}

static int fd_alias(const char *path) {
    if (path == NULL) {
        return -1;
    }
    const char *p = NULL;
    if (strncmp(path, "/proc/self/fd/", 14) == 0) {
        p = path + 14;
    } else if (strncmp(path, "/fdsafe/", 8) == 0) {
        p = path + 8;
    }
    if (p == NULL) {
        return -1;
    }
    char *end = NULL;
    long n = strtol(p, &end, 10);
    if (end == p || end == NULL) {
        return -1;
    }
    /* chdman menambahkan ".bin" pada -ob jika path tidak punya titik.
     * Terima sufiks itu supaya /fdsafe/2.bin tetap menjadi dup(2). */
    if (*end != '\0' && strcmp(end, ".bin") != 0) {
        return -1;
    }
    if (n < 0 || n > 65535) {
        return -1;
    }
    /* Output langsung: fd 2 sudah dialihkan ke /dev/null, jadi kembalikan
     * fd data yang disimpan konstruktor. */
    if (n == 2 && g_data_fd >= 0) {
        return g_data_fd;
    }
    return (int)n;
}

static int shim_open(const char *path, int flags, mode_t mode) {
    int n = fd_alias(path);
    if (n >= 0) {
        int fd = dup(n);
        if (fd >= 0) {
            /* Untuk output fd (stderr/pipe tujuan) pastikan posisi di awal.
             * Beberapa FD tujuan SAF mungkin tidak seekable; abaikan error. */
            lseek(fd, 0, SEEK_SET);
        }
        return fd;
    }
    if (is_fifo_path(path)) {
        /* FIFO output: jangan O_TRUNC (EINVAL pada FIFO) dan jangan O_RDWR
         * (Linux O_RDWR FIFO tidak block seperti writer normal). */
        flags &= ~(O_TRUNC | O_CREAT);
        flags &= ~O_ACCMODE;
        flags |= O_WRONLY;
        return real_open(path, flags, 0);
    }
    int fd = real_open(path, flags, mode);
    if (fd < 0 && (errno == EINVAL) && (flags & O_TRUNC)) {
        int e = errno;
        int fd2 = real_open(path, flags & ~O_TRUNC, mode);
        if (fd2 >= 0) return fd2;
        errno = e;
    }
    return fd;
}

static int shim_openat(int dirfd, const char *path, int flags, mode_t mode) {
    int n = fd_alias(path);
    if (n >= 0) {
        int fd = dup(n);
        if (fd >= 0) {
            lseek(fd, 0, SEEK_SET);
        }
        return fd;
    }
    if (is_fifo_path(path)) {
        flags &= ~(O_TRUNC | O_CREAT);
        flags &= ~O_ACCMODE;
        flags |= O_WRONLY;
        return real_openat(dirfd, path, flags, 0);
    }
    int fd = real_openat(dirfd, path, flags, mode);
    if (fd < 0 && (errno == EINVAL) && (flags & O_TRUNC)) {
        int e = errno;
        int fd2 = real_openat(dirfd, path, flags & ~O_TRUNC, mode);
        if (fd2 >= 0) return fd2;
        errno = e;
    }
    return fd;
}

int open(const char *path, int flags, ...) {
    va_list ap;
    va_start(ap, flags);
    mode_t mode = open_mode(flags, ap);
    va_end(ap);
    return shim_open(path, flags, mode);
}

int open64(const char *path, int flags, ...) {
    va_list ap;
    va_start(ap, flags);
    mode_t mode = open_mode(flags, ap);
    va_end(ap);
    return shim_open(path, flags, mode);
}

int openat(int dirfd, const char *path, int flags, ...) {
    va_list ap;
    va_start(ap, flags);
    mode_t mode = open_mode(flags, ap);
    va_end(ap);
    return shim_openat(dirfd, path, flags, mode);
}

int openat64(int dirfd, const char *path, int flags, ...) {
    va_list ap;
    va_start(ap, flags);
    mode_t mode = open_mode(flags, ap);
    va_end(ap);
    return shim_openat(dirfd, path, flags, mode);
}

int __open_2(const char *path, int flags) {
    return shim_open(path, flags, 0);
}

int __openat_2(int dirfd, const char *path, int flags) {
    return shim_openat(dirfd, path, flags, 0);
}

/* Fallback: jika output adalah pipe/FIFO (non-seekable), jangan gagalkan
 * chdman hanya karena lseek. Untuk sequential extract, chdman melakukan
 * seek(SET, outputoffs) yang meningkat; kembalikan offset yang diminta
 * agar wrapper core_file tidak menganggap posisi salah. */
static off64_t fake_lseek(int fd, off64_t offset, int whence) {
    off64_t r = (off64_t)syscall(SYS_lseek, fd, offset, whence);
    if (r == (off64_t)-1 && errno == ESPIPE) {
        errno = 0;
        if (whence == SEEK_SET) return offset;
        /* SEEK_CUR/SEEK_END: tidak tahu posisi nyata, tapi jangan error. */
        return 0;
    }
    return r;
}

off_t lseek(int fd, off_t offset, int whence) {
    return (off_t)fake_lseek(fd, (off64_t)offset, whence);
}

off64_t lseek64(int fd, off64_t offset, int whence) {
    return fake_lseek(fd, offset, whence);
}
