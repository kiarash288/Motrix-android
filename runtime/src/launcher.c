/*
 * Runs the bundled Node.js for programs that expect an ordinary `node` command,
 * such as yt-dlp. Android cannot start a musl program by itself, so this small
 * static program calls the musl loader.
 */
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

int main(int argc, char **argv) {
  const char *loader = getenv("MOTRIX_ANDROID_LOADER");
  const char *libraries = getenv("MOTRIX_ANDROID_LIBRARY_PATH");
  const char *shim = getenv("MOTRIX_ANDROID_SHIM");
  const char *program = getenv("MOTRIX_ANDROID_NODE_BINARY");
  if (!loader || !libraries || !shim || !program) {
    fputs("node: not started by Motrix\n", stderr);
    return 127;
  }
  const char **next = calloc(argc + 8, sizeof *next);
  int n = 0;
  next[n++] = loader;
  next[n++] = "--library-path";
  next[n++] = libraries;
  next[n++] = "--preload";
  next[n++] = shim;
  next[n++] = program;
  for (int i = 1; i < argc; i++) next[n++] = argv[i];
  unsetenv("LD_PRELOAD");
  execv(loader, (char *const *)next);
  perror("node");
  return 127;
}
