"""Run a program under a filter that raises SIGSYS for calls Android refuses."""
import os
import sys

import pyseccomp as seccomp

BLOCKED = """io_uring_setup io_uring_enter io_uring_register statx clone3 rseq
faccessat2 openat2 close_range pidfd_open pidfd_getfd pidfd_send_signal
set_mempolicy mbind migrate_pages move_pages keyctl add_key request_key bpf
userfaultfd landlock_create_ruleset landlock_add_rule landlock_restrict_self
epoll_pwait2 fchmodat2 futex_waitv process_madvise cachestat shmget shmat
semget msgget swapon mount umount2 chroot setns unshare""".split()

only = os.environ.pop("ONLY_BLOCK", "").split()
flt = seccomp.SyscallFilter(seccomp.ALLOW)
for name in only or BLOCKED:
    try:
        flt.add_rule(seccomp.TRAP, name)
    except (OSError, RuntimeError) as error:
        print("filter skips", name, error, file=sys.stderr)
flt.load()
os.execv(sys.argv[1], sys.argv[1:])
