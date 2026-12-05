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

#define JCN_ABI_VERSION 2u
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

#ifdef __cplusplus
}
#endif

#endif
