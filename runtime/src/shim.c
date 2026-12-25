/*
 * Preloaded into every musl program of the app. It bridges three differences
 * between Android and the Linux systems those programs were built for.
 *
 * 1. System calls. Android puts every app process behind a seccomp filter that raises SIGSYS
 * for system calls Bionic does not use. The bundled Node.js is built for Linux
 * (musl) and expects ENOSYS for a call the kernel does not offer, which makes
 * it fall back to an older call. The handler here turns the signal back into that
 * ENOSYS result. It must never be blocked: see also `masks` in build.mjs.
 *
 * 2. Name resolution. Android has no /etc/resolv.conf, so musl cannot find a
 * DNS server. getaddrinfo asks the forwarder that the app runs on loopback, at
 * the address in MOTRIX_ANDROID_DNS.
 *
 * 3. Android's own programs, such as the `uname` that yt-dlp runs. They have
 * another C library and must not get this file through LD_PRELOAD.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <netdb.h>
#include <poll.h>
#include <pthread.h>
#include <resolv.h>
#include <signal.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <sys/random.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <ucontext.h>
#include <unistd.h>

typedef int (*sigaction_fn)(int, const struct sigaction *, struct sigaction *);
typedef int (*sigmask_fn)(int, const sigset_t *, sigset_t *);

static void on_sigsys(int signal_number, siginfo_t *info, void *context) {
  (void)signal_number;
  (void)info;
  ucontext_t *uc = context;
#if defined(__aarch64__)
  uc->uc_mcontext.regs[0] = (unsigned long)-ENOSYS;
#elif defined(__x86_64__)
  uc->uc_mcontext.gregs[REG_RAX] = -ENOSYS;
#else
#error "unsupported architecture"
#endif
}

static int real_sigaction(int sig, const struct sigaction *act,
                          struct sigaction *old) {
  static sigaction_fn next;
  if (!next) next = (sigaction_fn)dlsym(RTLD_NEXT, "sigaction");
  return next(sig, act, old);
}

__attribute__((constructor)) static void install(void) {
  struct sigaction action = {0};
  action.sa_sigaction = on_sigsys;
  action.sa_flags = SA_SIGINFO | SA_NODEFER | SA_RESTART | SA_ONSTACK;
  real_sigaction(SIGSYS, &action, NULL);
}

/* Node resets every disposition at start-up; ours has to survive that. */
int sigaction(int sig, const struct sigaction *restrict act,
              struct sigaction *restrict old) {
  return real_sigaction(sig, sig == SIGSYS ? NULL : act, old);
}

/* A blocked SIGSYS kills the process, so it can never be in a mask. */
static int set_mask(const char *symbol, sigmask_fn *next, int how,
                    const sigset_t *set, sigset_t *old) {
  if (!*next) *next = (sigmask_fn)dlsym(RTLD_NEXT, symbol);
  if (!set || how == SIG_UNBLOCK) return (*next)(how, set, old);
  sigset_t copy = *set;
  sigdelset(&copy, SIGSYS);
  return (*next)(how, &copy, old);
}

int pthread_sigmask(int how, const sigset_t *restrict set,
                    sigset_t *restrict old) {
  static sigmask_fn next;
  return set_mask("pthread_sigmask", &next, how, set, old);
}

int sigprocmask(int how, const sigset_t *restrict set,
                sigset_t *restrict old) {
  static sigmask_fn next;
  return set_mask("sigprocmask", &next, how, set, old);
}

/* ── Android's own programs ──────────────────────────────────────────────── */

/* Runs between vfork and exec, so it leaves no trace in memory but the stack. */
int execve(const char *path, char *const argv[], char *const envp[]) {
  int foreign = !strncmp(path, "/system/", 8) || !strncmp(path, "/bin/", 5);
  size_t count = 0, kept = 0;
  while (envp && envp[count]) count++;
  char *clean[count + 1];
  for (size_t i = 0; i < count; i++)
    if (!foreign || strncmp(envp[i], "LD_PRELOAD=", 11)) clean[kept++] = envp[i];
  clean[kept] = NULL;
  return syscall(SYS_execve, path, argv, clean);
}

int execv(const char *path, char *const argv[]) {
  return execve(path, argv, environ);
}

/* ── Name resolution ─────────────────────────────────────────────────────── */

typedef int (*getaddrinfo_fn)(const char *, const char *,
                              const struct addrinfo *, struct addrinfo **);
typedef void (*freeaddrinfo_fn)(struct addrinfo *);

struct node {
  struct addrinfo info;
  union {
    struct sockaddr_in v4;
    struct sockaddr_in6 v6;
  } address;
};

/* Every result this library returns is a chain of nodes it owns. */
void freeaddrinfo(struct addrinfo *list) {
  while (list) {
    struct addrinfo *next = list->ai_next;
    free(list->ai_canonname);
    free(list);
    list = next;
  }
}

/* Lets musl handle literals and services, then moves the result into nodes. */
static int append(const char *host, const char *service,
                  const struct addrinfo *hints, struct addrinfo ***tail) {
  static getaddrinfo_fn next;
  static freeaddrinfo_fn release;
  if (!next) {
    release = (freeaddrinfo_fn)dlsym(RTLD_NEXT, "freeaddrinfo");
    next = (getaddrinfo_fn)dlsym(RTLD_NEXT, "getaddrinfo");
  }
  struct addrinfo *found = NULL;
  int status = next(host, service, hints, &found);
  if (status) return status;
  for (struct addrinfo *item = found; item; item = item->ai_next) {
    struct node *node = calloc(1, sizeof *node);
    if (!node) {
      release(found);
      return EAI_MEMORY;
    }
    node->info = *item;
    node->info.ai_next = NULL;
    node->info.ai_canonname =
        item->ai_canonname ? strdup(item->ai_canonname) : NULL;
    node->info.ai_addr = (struct sockaddr *)&node->address;
    memcpy(&node->address, item->ai_addr, item->ai_addrlen);
    **tail = &node->info;
    *tail = &node->info.ai_next;
  }
  release(found);
  return 0;
}

static int dns_server(struct sockaddr_in *address) {
  const char *value = getenv("MOTRIX_ANDROID_DNS");
  const char *colon = value ? strrchr(value, ':') : NULL;
  char host[INET_ADDRSTRLEN] = "";
  if (!colon || (size_t)(colon - value) >= sizeof host) return 0;
  memcpy(host, value, colon - value);
  *address = (struct sockaddr_in){.sin_family = AF_INET,
                                  .sin_port = htons(atoi(colon + 1))};
  return inet_pton(AF_INET, host, &address->sin_addr) == 1;
}

/* Returns the response code, or -1 when the server did not answer. */
static int query(const struct sockaddr_in *server, const char *name, int type,
                 unsigned char *reply, int size, int *length) {
  unsigned char request[512];
  int request_length = res_mkquery(0, name, 1, type, NULL, 0, NULL, request,
                                   sizeof request);
  if (request_length < 0) return 3;
  getrandom(request, 2, 0);
  int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
  if (fd < 0) return -1;
  int code = -1;
  if (!connect(fd, (const struct sockaddr *)server, sizeof *server)) {
    for (int attempt = 0; attempt < 2 && code < 0; attempt++) {
      if (send(fd, request, request_length, 0) != request_length) break;
      struct pollfd wait = {.fd = fd, .events = POLLIN};
      while (poll(&wait, 1, 6000) > 0) {
        *length = recv(fd, reply, size, 0);
        if (*length < 12) break;
        if (memcmp(reply, request, 2)) continue;
        code = reply[3] & 15;
        break;
      }
    }
  }
  close(fd);
  return code;
}

static int is_local(const char *name) {
  size_t length = strlen(name);
  if (length && name[length - 1] == '.') length--;
  return (length == 9 && !strncasecmp(name, "localhost", 9)) ||
         (length > 10 && !strncasecmp(name + length - 10, ".localhost", 10));
}

int getaddrinfo(const char *restrict host, const char *restrict service,
                const struct addrinfo *restrict hints,
                struct addrinfo **restrict result) {
  struct addrinfo *first = NULL, **tail = &first;
  struct addrinfo wanted = hints ? *hints : (struct addrinfo){0};
  struct sockaddr_in server;
  unsigned char literal[16];
  int family = wanted.ai_family;
  int status;

  if (!host || (wanted.ai_flags & AI_NUMERICHOST) || strchr(host, '%') ||
      inet_pton(AF_INET, host, literal) == 1 ||
      inet_pton(AF_INET6, host, literal) == 1 || !dns_server(&server)) {
    status = append(host, service, hints, &tail);
    goto done;
  }
  wanted.ai_flags = (wanted.ai_flags | AI_NUMERICHOST) &
                    ~(AI_ADDRCONFIG | AI_V4MAPPED | AI_ALL);
  if (is_local(host)) {
    status = append(family == AF_INET6 ? "::1" : "127.0.0.1", service, &wanted,
                    &tail);
    goto done;
  }

  status = EAI_NONAME;
  for (int pass = 0; pass < 2; pass++) {
    int version = pass ? AF_INET6 : AF_INET;
    int type = pass ? 28 : 1;
    int size = pass ? 16 : 4;
    if (family != AF_UNSPEC && family != version) continue;
    unsigned char reply[4096];
    int length = 0;
    int code = query(&server, host, type, reply, sizeof reply, &length);
    if (code && code != 3) status = EAI_AGAIN;
    if (code) continue;
    const unsigned char *end = reply + length, *at = reply + 12;
    int questions = reply[4] << 8 | reply[5];
    int answers = reply[6] << 8 | reply[7];
    int skip = 0;
    while (questions-- && (skip = dn_skipname(at, end)) >= 0) at += skip + 4;
    while (answers-- && skip >= 0 && (skip = dn_skipname(at, end)) >= 0) {
      at += skip;
      if (end - at < 10) break;
      int found = at[0] << 8 | at[1];
      int data = at[8] << 8 | at[9];
      at += 10;
      if (end - at < data) break;
      if (found == type && data == size) {
        char text[INET6_ADDRSTRLEN];
        inet_ntop(version, at, text, sizeof text);
        wanted.ai_family = version;
        int failed = append(text, service, &wanted, &tail);
        if (failed) {
          status = failed;
          goto done;
        }
      }
      at += data;
    }
  }
  if (first) status = 0;

done:
  if (status) {
    freeaddrinfo(first);
    return status;
  }
  *result = first;
  return 0;
}
