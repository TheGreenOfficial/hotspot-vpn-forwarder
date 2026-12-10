/*
 * native.c - tiny libc-free JNI helper (arm64 raw syscalls).
 *
 * Why C at all? Android's public Java API has no way to do
 * setsockopt(SO_BINDTODEVICE). That option lets the "strict" listener mode
 * pin the proxy's listening socket to the hotspot interface so reply packets
 * can never be pulled into the VPN tunnel. Linux >= 5.7 (Android 12+ GKI
 * kernels) allows it without root. Everything degrades gracefully if this
 * library is missing or the kernel refuses.
 *
 * Written without libc on purpose: the same file builds with the Android NDK
 * clang *or* with any aarch64 freestanding compiler (e.g. `zig cc`).
 */
#include <jni.h>

#if defined(__aarch64__)
static long sc3(long n, long a, long b, long c) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory", "cc");
    return x0;
}
static long sc5(long n, long a, long b, long c, long d, long e) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4) : "memory", "cc");
    return x0;
}
#define SYS_getuid      174
#define SYS_setsockopt  208
#define SOL_SOCKET_     1
#define SO_BINDTODEVICE_ 25
#define HAVE_SYSCALLS 1
#endif

/* returns 0 on success, negative errno on failure, -38 (ENOSYS) if unsupported */
JNIEXPORT jint JNICALL
Java_com_thegreen_vpnfwd_Native_bindToDevice(JNIEnv *env, jclass cls, jint fd, jstring dev)
{
#ifdef HAVE_SYSCALLS
    const char *name = (*env)->GetStringUTFChars(env, dev, 0);
    if (!name) return -22;
    long len = 0;
    while (name[len] && len < 15) len++;          /* IFNAMSIZ-1 */
    long r = sc5(SYS_setsockopt, fd, SOL_SOCKET_, SO_BINDTODEVICE_, (long)name, len + 1);
    (*env)->ReleaseStringUTFChars(env, dev, name);
    return (jint)r;
#else
    (void)env; (void)cls; (void)fd; (void)dev;
    return -38;
#endif
}

JNIEXPORT jint JNICALL
Java_com_thegreen_vpnfwd_Native_uid(JNIEnv *env, jclass cls)
{
#ifdef HAVE_SYSCALLS
    return (jint)sc3(SYS_getuid, 0, 0, 0);
#else
    return -1;
#endif
}

JNIEXPORT jstring JNICALL
Java_com_thegreen_vpnfwd_Native_info(JNIEnv *env, jclass cls)
{
#ifdef HAVE_SYSCALLS
    return (*env)->NewStringUTF(env, "native ok (arm64, raw syscalls)");
#else
    return (*env)->NewStringUTF(env, "native loaded, but no syscall support on this ABI");
#endif
}
