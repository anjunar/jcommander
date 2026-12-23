#ifndef JCOMMANDER_NATIVE_H
#define JCOMMANDER_NATIVE_H

#include <stdint.h>

#ifdef JCN_BUILD
#define JCN_API __declspec(dllexport)
#else
#define JCN_API __declspec(dllimport)
#endif

#ifdef __cplusplus
extern "C" {
#endif

#define JCN_ABI_VERSION 4u
#define JCN_MAX_DRIVES 26u
#define JCN_VOLUME_LABEL_CAPACITY 264u

typedef struct jcn_volume {
    uint64_t total_bytes;
    uint64_t available_bytes;
    uint32_t drive_type;
    uint32_t has_space;
    uint16_t root[4];
    uint16_t label[JCN_VOLUME_LABEL_CAPACITY];
} jcn_volume;

typedef struct jcn_watch jcn_watch;
typedef struct jcn_copy jcn_copy;

typedef struct jcn_copy_progress {
    uint64_t bytes;
    uint32_t done;
    uint32_t status;
} jcn_copy_progress;

#define JCN_COPY_RUN 0u
#define JCN_COPY_PAUSE 1u
#define JCN_COPY_CANCEL 2u

JCN_API uint32_t jcn_abi_version(void);

/* All status codes are Win32 codes. Zero means success. The volume array is caller-owned. */
JCN_API uint32_t jcn_list_volumes(jcn_volume* volumes, uint32_t capacity, uint32_t* written);

/* Open, poll and close a watch in order. Only one caller may use a handle at a time.
   The path is null-terminated UTF-16. A timeout is a successful poll with changed == 0. */
JCN_API uint32_t jcn_watch_open(const uint16_t* path, jcn_watch** out);
JCN_API uint32_t jcn_watch_poll(jcn_watch* watch, uint32_t timeout_ms, uint32_t* changed);
JCN_API void jcn_watch_close(jcn_watch* watch);

/* The copy starts asynchronously into a new staging file. Poll controls the worker and
   reports its last progress. Close cancels pending work and waits for the worker. */
JCN_API uint32_t jcn_copy_open(const uint16_t* source, const uint16_t* staged, jcn_copy** out);
JCN_API uint32_t jcn_copy_poll(jcn_copy* copy, uint32_t timeout_ms, uint32_t action, jcn_copy_progress* out);
JCN_API void jcn_copy_close(jcn_copy* copy);

/* A same-volume move without replacement, and cleanup restricted to a caller-owned staging file. */
JCN_API uint32_t jcn_move_new(const uint16_t* source, const uint16_t* target);
JCN_API uint32_t jcn_discard_copy(const uint16_t* staged);

/* ---------------------------------------------------------------------------------------------
   Shell, COM and terminal (ABI 3).

   Status codes stay Win32 codes; an HRESULT without a Win32 equivalent is returned unchanged
   (high bit set). Shell functions take plain absolute paths without the \\?\ prefix. A path list
   is a sequence of NUL-terminated UTF-16 strings closed by an empty string (double NUL).

   Shell and COM calls run on library-owned STA threads with a message loop and a hidden owner
   window, never on the caller's thread. Calls that show UI block until it closes; callers use
   platform threads. jcn_shutdown stops these threads; no other call may be in flight then.
   --------------------------------------------------------------------------------------------- */
JCN_API void jcn_shutdown(void);

/* IFileOperation on its own STA thread. TRASH recycles with an Explorer undo entry and no UI
   (a drive without a recycle bin yields ERROR_NOT_SUPPORTED; an item too large to recycle shows
   the shell's warning instead of being destroyed silently). The other kinds overwrite existing
   targets and show the UAC prompt when elevation is needed.
     COPY, MOVE: items -> directory `target`   DELETE: items, permanently
     MKDIR: the single item is the new folder   RENAME: the single item gets the name `target` */
#define JCN_SHELL_TRASH 0u
#define JCN_SHELL_DELETE 1u
#define JCN_SHELL_COPY 2u
#define JCN_SHELL_MOVE 3u
#define JCN_SHELL_MKDIR 4u
#define JCN_SHELL_RENAME 5u

typedef struct jcn_shell_op jcn_shell_op;

JCN_API uint32_t jcn_shell_op_open(uint32_t kind, const uint16_t* items, const uint16_t* target, jcn_shell_op** out);
/* Waits up to timeout_ms; cancel != 0 aborts at the next item. done becomes 1 with the final status. */
JCN_API uint32_t jcn_shell_op_poll(jcn_shell_op* op, uint32_t timeout_ms, uint32_t cancel, uint32_t* done, uint32_t* status);
/* TRASH: the shell first looks at every entry below the item (entries counts them, cancel works), then moves
   the item in one step without any report (moving is 1, cancel waits for its end). */
JCN_API uint32_t jcn_shell_op_progress(jcn_shell_op* op, uint32_t* entries, uint32_t* moving);
/* Cancels pending work and waits for the operation thread. */
JCN_API void jcn_shell_op_close(jcn_shell_op* op);

/* ShellExecuteExW with the default verb, the properties sheet and the "Open with" dialog. */
JCN_API uint32_t jcn_shell_open(const uint16_t* path);
JCN_API uint32_t jcn_shell_properties(const uint16_t* path);
JCN_API uint32_t jcn_shell_open_with(const uint16_t* path);

/* Explorer context menu for items of one folder at a screen point in JavaFX logical pixels
   (mapped per monitor); the chosen command is invoked. invoked is 1 when a command ran. */
JCN_API uint32_t jcn_shell_context_menu(const uint16_t* items, int32_t x, int32_t y, uint32_t* invoked);

/* Target path of a .lnk file. length counts UTF-16 units without the terminator; when the buffer
   is too small the status is ERROR_MORE_DATA and length is the size needed. */
JCN_API uint32_t jcn_shell_resolve_link(const uint16_t* path, uint16_t* target, uint32_t capacity, uint32_t* length);

/* Shell icon as size x size straight-alpha ARGB pixels (0xAARRGGBB), 1 <= size <= 256.
   Without JCN_ICON_REAL_FILE only the name and the directory flag count. */
#define JCN_ICON_REAL_FILE 1u
#define JCN_ICON_DIRECTORY 2u
JCN_API uint32_t jcn_icon(const uint16_t* path, uint32_t flags, uint32_t size, uint32_t* argb, uint32_t capacity);

/* CF_HDROP plus "Preferred DropEffect" (DROPEFFECT_MOVE for cut). read: length counts UTF-16
   units of the path list including its closing NUL, 0 when the clipboard holds no files;
   ERROR_MORE_DATA when the buffer is too small. */
JCN_API uint32_t jcn_clipboard_write(const uint16_t* items, uint32_t move);
JCN_API uint32_t jcn_clipboard_read(uint16_t* items, uint32_t capacity, uint32_t* length, uint32_t* move);

/* ITaskbarList3 progress of this process's top-level window with exactly this title
   (ERROR_NOT_FOUND when there is none). */
#define JCN_TASKBAR_NONE 0u
#define JCN_TASKBAR_INDETERMINATE 1u
#define JCN_TASKBAR_NORMAL 2u
#define JCN_TASKBAR_PAUSED 3u
#define JCN_TASKBAR_ERROR 4u
JCN_API uint32_t jcn_taskbar_progress(const uint16_t* title, uint32_t state, uint32_t completed, uint32_t total);

/* Generic credentials of the Credential Manager; the secret is UTF-16 of `length` units and
   library buffers are wiped. A missing credential is ERROR_NOT_FOUND. */
JCN_API uint32_t jcn_secret_store(const uint16_t* target, const uint16_t* secret, uint32_t length);
JCN_API uint32_t jcn_secret_load(const uint16_t* target, uint16_t* secret, uint32_t capacity, uint32_t* length);
JCN_API uint32_t jcn_secret_remove(const uint16_t* target);

/* ConPTY. The command line runs in a job object, so close ends the whole process tree.
   read waits up to timeout_ms: success with *read == 0 is a timeout, ERROR_HANDLE_EOF the end
   of output. read, write, resize, status and kill may run concurrently on different threads;
   close frees the handle and must be the last call. */
typedef struct jcn_pty jcn_pty;

JCN_API uint32_t jcn_pty_open(const uint16_t* command_line, const uint16_t* directory, uint32_t columns, uint32_t rows, jcn_pty** out);
JCN_API uint32_t jcn_pty_read(jcn_pty* pty, void* buffer, uint32_t capacity, uint32_t timeout_ms, uint32_t* read);
JCN_API uint32_t jcn_pty_write(jcn_pty* pty, const void* data, uint32_t length);
JCN_API uint32_t jcn_pty_resize(jcn_pty* pty, uint32_t columns, uint32_t rows);
JCN_API uint32_t jcn_pty_status(jcn_pty* pty, uint32_t* alive, uint32_t* exit_code);
JCN_API void jcn_pty_kill(jcn_pty* pty);
JCN_API void jcn_pty_close(jcn_pty* pty);

#ifdef __cplusplus
}
#endif

#endif
