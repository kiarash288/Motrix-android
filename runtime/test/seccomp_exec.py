"""Run a program under the system call filter that Android puts on every app.

usage: seccomp_exec.py <program> [argument ...]
ANDROID_API chooses the Android version; 26 is the strictest that the app supports.
"""
import errno
import os
import socket
import sys

import pyseccomp as seccomp

level = int(os.environ.pop("ANDROID_API", "26"))
allowed = set()
since = 0
with open(os.path.join(os.path.dirname(__file__), "android-syscalls.txt")) as lines:
    for line in lines:
        words = [] if line.startswith("#") else line.split()
        if words and words[0].endswith(":"):
            since = int(words.pop(0)[:-1])
        if since <= level:
            allowed.update(words)

# The programs for x86_64 also use old calls that a phone's processor never had.
if seccomp.system_arch() == seccomp.Arch.X86_64:
    for number in range(512):
        try:
            name = seccomp.resolve_syscall(seccomp.Arch.X86_64, number).decode()
        except ValueError:
            continue
        if seccomp.resolve_syscall(seccomp.Arch.AARCH64, name) < 0:
            allowed.add(name)

flt = seccomp.SyscallFilter(seccomp.TRAP)
if level > 30:  # SELinux keeps the list of network addresses from apps
    allowed.remove("socket")
    flt.add_rule(seccomp.ALLOW, "socket", seccomp.Arg(0, seccomp.NE, socket.AF_NETLINK))
    flt.add_rule(seccomp.ERRNO(errno.EACCES), "socket", seccomp.Arg(0, seccomp.EQ, socket.AF_NETLINK))
for name in sorted(allowed):
    if seccomp.resolve_syscall(seccomp.system_arch(), name) != -1:  # known to libseccomp
        flt.add_rule(seccomp.ALLOW, name)
flt.load()
os.execv(sys.argv[1], sys.argv[1:])
