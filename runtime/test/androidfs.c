/* Pass-through FUSE mount that behaves like shared storage on Android 11+:
 * fixed 0660/0770 permissions, no hard links, no symbolic links, no chmod.
 * NO_RENAME2=1 also refuses renameat2 flags, as Android 10 and older do. */
#define FUSE_USE_VERSION 31
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <fuse.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>

static int root;
static int no_rename2;
#define P(p) ((p)[1] ? (p) + 1 : ".")
#define R(x) ((x) == -1 ? -errno : 0)

static void mask(struct stat *s) {
  s->st_mode = S_ISDIR(s->st_mode) ? S_IFDIR | S_ISGID | 0770 : S_IFREG | 0660;
}
static int fs_getattr(const char *p, struct stat *s, struct fuse_file_info *f) {
  int r = f ? fstat(f->fh, s) : fstatat(root, P(p), s, AT_SYMLINK_NOFOLLOW);
  if (r == -1) return -errno;
  mask(s);
  return 0;
}
static int fs_readdir(const char *p, void *b, fuse_fill_dir_t fill, off_t o,
                      struct fuse_file_info *f, enum fuse_readdir_flags fl) {
  (void)o; (void)f; (void)fl;
  int fd = openat(root, P(p), O_RDONLY | O_DIRECTORY);
  if (fd == -1) return -errno;
  DIR *d = fdopendir(fd);
  for (struct dirent *e; (e = readdir(d));) fill(b, e->d_name, NULL, 0, 0);
  closedir(d);
  return 0;
}
static int fs_mkdir(const char *p, mode_t m) { (void)m; return R(mkdirat(root, P(p), 0770)); }
static int fs_unlink(const char *p) { return R(unlinkat(root, P(p), 0)); }
static int fs_rmdir(const char *p) { return R(unlinkat(root, P(p), AT_REMOVEDIR)); }
static int fs_link(const char *a, const char *b) { (void)a; (void)b; return -EPERM; }
static int fs_symlink(const char *a, const char *b) { (void)a; (void)b; return -EPERM; }
static int fs_chmod(const char *p, mode_t m, struct fuse_file_info *f) { (void)p; (void)m; (void)f; return 0; }
static int fs_rename(const char *a, const char *b, unsigned fl) {
  if (no_rename2 && fl) return -EINVAL;
  return R(renameat2(root, P(a), root, P(b), fl));
}
static int fs_truncate(const char *p, off_t n, struct fuse_file_info *f) {
  if (f) return R(ftruncate(f->fh, n));
  int fd = openat(root, P(p), O_WRONLY);
  if (fd == -1) return -errno;
  int r = R(ftruncate(fd, n));
  close(fd);
  return r;
}
static int fs_open(const char *p, struct fuse_file_info *f) {
  int fd = openat(root, P(p), f->flags & ~O_NOFOLLOW);
  if (fd == -1) return -errno;
  f->fh = fd;
  return 0;
}
static int fs_create(const char *p, mode_t m, struct fuse_file_info *f) {
  (void)m;
  int fd = openat(root, P(p), f->flags | O_CREAT, 0660);
  if (fd == -1) return -errno;
  f->fh = fd;
  return 0;
}
static int fs_read(const char *p, char *b, size_t n, off_t o, struct fuse_file_info *f) {
  (void)p; ssize_t r = pread(f->fh, b, n, o); return r == -1 ? -errno : r;
}
static int fs_write(const char *p, const char *b, size_t n, off_t o, struct fuse_file_info *f) {
  (void)p; ssize_t r = pwrite(f->fh, b, n, o); return r == -1 ? -errno : r;
}
static int fs_statfs(const char *p, struct statvfs *s) { (void)p; return R(fstatvfs(root, s)); }
static int fs_release(const char *p, struct fuse_file_info *f) { (void)p; close(f->fh); return 0; }
static int fs_fsync(const char *p, int d, struct fuse_file_info *f) { (void)p; (void)d; return R(fsync(f->fh)); }
static int fs_utimens(const char *p, const struct timespec t[2], struct fuse_file_info *f) {
  (void)f; return R(utimensat(root, P(p), t, AT_SYMLINK_NOFOLLOW));
}

static const struct fuse_operations ops = {
    .getattr = fs_getattr, .readdir = fs_readdir, .mkdir = fs_mkdir,
    .unlink = fs_unlink, .rmdir = fs_rmdir, .link = fs_link,
    .symlink = fs_symlink, .chmod = fs_chmod, .rename = fs_rename,
    .truncate = fs_truncate, .open = fs_open, .create = fs_create,
    .read = fs_read, .write = fs_write, .statfs = fs_statfs,
    .release = fs_release, .fsync = fs_fsync, .utimens = fs_utimens,
};

int main(int argc, char **argv) {
  root = open(getenv("BACKING_DIR"), O_RDONLY | O_DIRECTORY);
  if (root == -1) { perror("BACKING_DIR"); return 1; }
  no_rename2 = getenv("NO_RENAME2") != NULL;
  umask(0);
  return fuse_main(argc, argv, &ops, NULL);
}
