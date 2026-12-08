/*
 * Copyright (c) 2026 Beeper
 *
 * This file is part of FFmpegKit.
 *
 * FFmpegKit is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * FFmpegKit is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with FFmpegKit.  If not, see <http://www.gnu.org/licenses/>.
 */

/*
 * Android drops the tombstones of isolated processes, so a worker writes its own crash report.
 * The report uses debuggerd's backtrace format, so ndk-stack can symbolize it.
 *
 * The crashed thread only hands its registers to a reporter thread and waits for it. Unwinding
 * needs more stack than the crashed thread's signal stack has left, and it may fault on a
 * corrupted stack. The reporter recovers from such a fault, which would otherwise kill the
 * process before debuggerd runs. Everything both threads do during a crash must be
 * async-signal-safe.
 */

#define _GNU_SOURCE

#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <poll.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <sys/syscall.h>
#include <ucontext.h>
#include <unistd.h>

#include "ffmpegkit_crash.h"

#define MAX_FRAMES 64
#define MAX_BUILD_ID_SIZE 32
#define REPORTER_STACK_SIZE (256 * 1024)
#define REPORT_TIMEOUT_MILLIS 2000

static const int crashSignals[] = {SIGABRT, SIGBUS, SIGFPE, SIGILL, SIGSEGV, SIGTRAP};

static struct sigaction previousActions[NSIG];

/* Always open, so the handler never writes to a closed or reused descriptor */
static int reportFd = -1;
static int nullFd = -1;

static atomic_flag reporting = ATOMIC_FLAG_INIT;

/* A copy, since the crashed thread's signal stack is reused once it stops waiting for the reporter */
static struct {
    int signum;
    siginfo_t info;
    ucontext_t context;
} crash;

/* The crashed thread writes a byte to requestPipe once it has filled crash, and the reporter writes one to donePipe once the report is written */
static int requestPipe[2] = {-1, -1};
static int donePipe[2] = {-1, -1};
static atomic_int reporterTid;
static volatile sig_atomic_t reporterUnwinding;
static sigjmp_buf reporterRecovery;

typedef struct {
    char data[512];
    size_t length;
} Line;

/* Leaves room for the line's newline */
static void append(Line *line, const char *text) {
    size_t length = strlen(text);
    if (length > sizeof(line->data) - 1 - line->length) {
        length = sizeof(line->data) - 1 - line->length;
    }
    memcpy(line->data + line->length, text, length);
    line->length += length;
}

static void appendHex(Line *line, uintptr_t value, int digits) {
    char text[2 * sizeof(uintptr_t) + 1];
    for (int i = digits - 1; i >= 0; i--) {
        text[i] = "0123456789abcdef"[value & 0xf];
        value >>= 4;
    }
    text[digits] = '\0';
    append(line, text);
}

static void appendDecimal(Line *line, long value) {
    char text[24];
    int i = sizeof(text) - 1;
    const int negative = value < 0;
    unsigned long magnitude = negative ? -(unsigned long) value : (unsigned long) value;
    text[i] = '\0';
    do {
        text[--i] = (char) ('0' + magnitude % 10);
        magnitude /= 10;
    } while (magnitude != 0);
    if (negative) {
        text[--i] = '-';
    }
    append(line, text + i);
}

static void writeLine(Line *line) {
    line->data[line->length++] = '\n';
    size_t written = 0;
    while (written < line->length) {
        const ssize_t result = write(reportFd, line->data + written, line->length - written);
        if (result <= 0) {
            break;
        }
        written += result;
    }
    line->length = 0;
}

static const char *signalName(int signum) {
    switch (signum) {
        case SIGABRT: return "SIGABRT";
        case SIGBUS: return "SIGBUS";
        case SIGFPE: return "SIGFPE";
        case SIGILL: return "SIGILL";
        case SIGSEGV: return "SIGSEGV";
        case SIGTRAP: return "SIGTRAP";
        default: return "?";
    }
}

/*
 * libunwind's API for unwinding the current process. The NDK links libunwind into every library
 * but doesn't ship its header. These buffers are larger than libunwind's unw_context_t and
 * unw_cursor_t on every ABI.
 */
typedef struct {
    uint64_t data[128];
} __attribute__((aligned(16))) UnwindContext;

typedef struct {
    uint64_t data[128];
} __attribute__((aligned(16))) UnwindCursor;

#define UNW_REG_IP -1
#define UNW_REG_SP -2

int unw_getcontext(UnwindContext *context);
int unw_init_local(UnwindCursor *cursor, UnwindContext *context);
int unw_step(UnwindCursor *cursor);
int unw_get_reg(UnwindCursor *cursor, int reg, uintptr_t *value);
int unw_set_reg(UnwindCursor *cursor, int reg, uintptr_t value);

typedef struct {
    uintptr_t pc;
    uintptr_t loadBias;
    const char *name;
    const uint8_t *buildId;
    size_t buildIdSize;
} Module;

static void findBuildId(Module *module, const struct dl_phdr_info *info) {
    for (int i = 0; i < info->dlpi_phnum; i++) {
        const ElfW(Phdr) *header = &info->dlpi_phdr[i];
        if (header->p_type != PT_NOTE) {
            continue;
        }
        const uint8_t *note = (const uint8_t *) (info->dlpi_addr + header->p_vaddr);
        const uint8_t *end = note + header->p_memsz;
        while (note + sizeof(ElfW(Nhdr)) <= end) {
            const ElfW(Nhdr) *noteHeader = (const ElfW(Nhdr) *) note;
            const uint8_t *name = note + sizeof(ElfW(Nhdr));
            const uint8_t *description = name + ((noteHeader->n_namesz + 3) & ~3u);
            if (noteHeader->n_type == NT_GNU_BUILD_ID && noteHeader->n_namesz == 4 && memcmp(name, "GNU", 4) == 0
                    && description + noteHeader->n_descsz <= end) {
                module->buildId = description;
                module->buildIdSize = noteHeader->n_descsz;
                return;
            }
            note = description + ((noteHeader->n_descsz + 3) & ~3u);
        }
    }
}

static int findModule(struct dl_phdr_info *info, size_t size, void *argument) {
    Module *module = argument;
    for (int i = 0; i < info->dlpi_phnum; i++) {
        const ElfW(Phdr) *header = &info->dlpi_phdr[i];
        const uintptr_t start = info->dlpi_addr + header->p_vaddr;
        if (header->p_type == PT_LOAD && module->pc >= start && module->pc - start < header->p_memsz) {
            module->loadBias = info->dlpi_addr;
            module->name = info->dlpi_name;
            findBuildId(module, info);
            return 1;
        }
    }
    return 0;
}

static void writeFrame(int index, uintptr_t pc) {
    Module module = {.pc = pc};
    dl_iterate_phdr(findModule, &module);

    Line line = {.length = 0};
    append(&line, "      #");
    if (index < 10) {
        append(&line, "0");
    }
    appendDecimal(&line, index);
    append(&line, " pc ");
    if (module.name == NULL) {
        appendHex(&line, pc, 2 * sizeof(uintptr_t));
        append(&line, "  <unknown>");
    } else {
        appendHex(&line, pc - module.loadBias, 2 * sizeof(uintptr_t));
        append(&line, "  ");
        append(&line, module.name);
        if (module.buildIdSize > 0 && module.buildIdSize <= MAX_BUILD_ID_SIZE) {
            append(&line, " (BuildId: ");
            for (size_t i = 0; i < module.buildIdSize; i++) {
                appendHex(&line, module.buildId[i], 2);
            }
            append(&line, ")");
        }
    }
    writeLine(&line);
}

/**
 * Points the cursor at the crashed code by loading the registers it had when the signal arrived,
 * so unwinding never has to step through the signal frame.
 */
static void setCrashRegisters(UnwindCursor *cursor, const ucontext_t *context) {
#if defined(__aarch64__)
    for (int i = 0; i <= 30; i++) {
        unw_set_reg(cursor, i, context->uc_mcontext.regs[i]);
    }
    unw_set_reg(cursor, UNW_REG_SP, context->uc_mcontext.sp);
    unw_set_reg(cursor, UNW_REG_IP, context->uc_mcontext.pc);
#elif defined(__arm__)
    const unsigned long *registers = &context->uc_mcontext.arm_r0;
    for (int i = 0; i <= 14; i++) {
        unw_set_reg(cursor, i, registers[i]);
    }
    unw_set_reg(cursor, UNW_REG_IP, context->uc_mcontext.arm_pc);
#elif defined(__x86_64__)
    static const int dwarfToGreg[] = {REG_RAX, REG_RDX, REG_RCX, REG_RBX, REG_RSI, REG_RDI, REG_RBP, REG_RSP,
                                      REG_R8, REG_R9, REG_R10, REG_R11, REG_R12, REG_R13, REG_R14, REG_R15};
    for (int i = 0; i < 16; i++) {
        unw_set_reg(cursor, i, context->uc_mcontext.gregs[dwarfToGreg[i]]);
    }
    unw_set_reg(cursor, UNW_REG_IP, context->uc_mcontext.gregs[REG_RIP]);
#elif defined(__i386__)
    static const int dwarfToGreg[] = {REG_EAX, REG_ECX, REG_EDX, REG_EBX, REG_EBP, REG_ESP, REG_ESI, REG_EDI};
    for (int i = 0; i < 8; i++) {
        unw_set_reg(cursor, i, context->uc_mcontext.gregs[dwarfToGreg[i]]);
    }
    unw_set_reg(cursor, UNW_REG_IP, context->uc_mcontext.gregs[REG_EIP]);
#endif
}

static void writeReport(int signum, const siginfo_t *info, const ucontext_t *context) {
    Line line = {.length = 0};
    append(&line, "*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***");
    writeLine(&line);
    append(&line, "signal ");
    appendDecimal(&line, signum);
    append(&line, " (");
    append(&line, signalName(signum));
    append(&line, "), code ");
    appendDecimal(&line, info->si_code);
    // Signals sent by kill() or abort() have no fault address
    if (info->si_code > 0) {
        append(&line, ", fault addr 0x");
        appendHex(&line, (uintptr_t) info->si_addr, 2 * sizeof(uintptr_t));
    }
    writeLine(&line);
    append(&line, "backtrace:");
    writeLine(&line);

    UnwindContext unwindContext;
    UnwindCursor cursor;
    unw_getcontext(&unwindContext);
    unw_init_local(&cursor, &unwindContext);
    setCrashRegisters(&cursor, context);

    uintptr_t pc = 0;
    unw_get_reg(&cursor, UNW_REG_IP, &pc);
    writeFrame(0, pc);
    // The other frames hold return addresses. One byte back is inside the call instruction,
    // which is the line a symbolizer should show.
    for (int i = 1; i < MAX_FRAMES && unw_step(&cursor) > 0; i++) {
        if (unw_get_reg(&cursor, UNW_REG_IP, &pc) < 0 || pc == 0) {
            break;
        }
        writeFrame(i, pc - 1);
    }
}

static void *runReporter(void *argument) {
    atomic_store(&reporterTid, gettid());
    while (1) {
        char request;
        if (read(requestPipe[0], &request, 1) != 1) {
            continue;
        }
        if (sigsetjmp(reporterRecovery, 1) == 0) {
            reporterUnwinding = 1;
            writeReport(crash.signum, &crash.info, &crash.context);
            reporterUnwinding = 0;
        } else {
            reporterUnwinding = 0;
            Line line = {.length = 0};
            append(&line, "      (unwinding faulted)");
            writeLine(&line);
        }
        const char done = 1;
        write(donePipe[1], &done, 1);
    }
    return NULL;
}

static void requestReport(int signum, const siginfo_t *info, const ucontext_t *context) {
    crash.signum = signum;
    memcpy(&crash.info, info, sizeof(crash.info));
    memcpy(&crash.context, context, sizeof(crash.context));
    const char request = 1;
    if (write(requestPipe[1], &request, 1) != 1) {
        return;
    }
    // The reporter may block, e.g. on the loader lock if this thread crashed while holding it
    struct pollfd done = {.fd = donePipe[0], .events = POLLIN};
    if (poll(&done, 1, REPORT_TIMEOUT_MILLIS) == 1) {
        char byte;
        read(donePipe[0], &byte, 1);
    }
}

static void handleCrash(int signum, siginfo_t *info, void *context) {
    if (reporterUnwinding && gettid() == atomic_load(&reporterTid)) {
        siglongjmp(reporterRecovery, 1);
    }

    if (!atomic_flag_test_and_set(&reporting)) {
        requestReport(signum, info, context);
    }

    sigaction(signum, &previousActions[signum], NULL);
    // A signal sent by kill() or abort() isn't raised again when the handler returns
    if (info->si_code <= 0) {
        syscall(SYS_tgkill, getpid(), gettid(), signum);
    }
}

int ffmpegkit_crash_init(void) {
    nullFd = open("/dev/null", O_WRONLY | O_CLOEXEC);
    if (nullFd < 0) {
        return -1;
    }
    reportFd = fcntl(nullFd, F_DUPFD_CLOEXEC, 0);
    if (reportFd < 0 || pipe2(requestPipe, O_CLOEXEC) < 0 || pipe2(donePipe, O_CLOEXEC) < 0) {
        return -1;
    }

    pthread_attr_t attributes;
    pthread_t reporter;
    pthread_attr_init(&attributes);
    pthread_attr_setstacksize(&attributes, REPORTER_STACK_SIZE);
    pthread_attr_setdetachstate(&attributes, PTHREAD_CREATE_DETACHED);
    const int created = pthread_create(&reporter, &attributes, runReporter, NULL);
    pthread_attr_destroy(&attributes);
    if (created != 0) {
        return -1;
    }
    pthread_setname_np(reporter, "ffmpegkit-crash");

    struct sigaction action;
    memset(&action, 0, sizeof(action));
    sigemptyset(&action.sa_mask);
    action.sa_sigaction = handleCrash;
    action.sa_flags = SA_SIGINFO | SA_ONSTACK;
    for (size_t i = 0; i < sizeof(crashSignals) / sizeof(crashSignals[0]); i++) {
        sigaction(crashSignals[i], &action, &previousActions[crashSignals[i]]);
    }
    return 0;
}

void ffmpegkit_crash_set_report_fd(int fd) {
    if (reportFd < 0) {
        return;
    }
    if (fd >= 0) {
        // A full pipe must not keep a crashed worker from exiting
        fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
    }
    dup3(fd >= 0 ? fd : nullFd, reportFd, O_CLOEXEC);
}
