/* Isolated JVMTI environment per scan. No JNI handles live in the native graph. */
#include "com_Harbinger_Spore_Core_agents_JVMTIPointerUtil.h"
#include "spore_jvmti_filter.h"
#include <jvmti.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <windows.h>

#define JNI_METHOD(name) Java_com_Harbinger_Spore_Core_agents_JVMTIPointerUtil_##name
#define PAGE_BITS 14
#define PAGE_SIZE_ITEMS (1u << PAGE_BITS)
#define PAGE_MASK (PAGE_SIZE_ITEMS - 1)
#define NODE_PAGES 512
/* Reserve headroom so ordinary owners and their mirror metadata cannot crowd
   the original structural graph out of its 512 pages. */
#define EXTRA_PAGES 8
/* Additional ids used only for wrapper ownership and pending AtomicReferences. */
#define WRAPPER_PAGES 16
#define TOTAL_PAGES (NODE_PAGES + EXTRA_PAGES + WRAPPER_PAGES)
#define EDGE_PAGES 1024
#define MAX_COLLECTION_RESULTS 16384
#define MAX_COLLECTION_LOCATIONS 65536
#define MAX_REFERENCE_OWNERS 32768
#define MAX_DIRECT_REFERENCES 262144
/* A wrapper may be reached through a Spore field after its contents were seen.
   Bound staging separately from the limit on unprotected locations. */
#define MAX_PENDING_REFERENCES (2 * MAX_DIRECT_REFERENCES)
#define MAX_KEY_ARRAYS 8192
#define SET_MEMBERS UINT32_MAX
#define ALTERNATING_KEYS (UINT32_MAX - 1)
_Static_assert(MAX_COLLECTION_RESULTS + MAX_REFERENCE_OWNERS + MAX_KEY_ARRAYS <= UINT16_MAX, "slot width");
#define MAX_TARGETS 262144

enum { STORAGE = 1, LINK = 2, ARRAY = 4, BACKING = 8, SEEN = 16, TARGET = 32, LEAF = 64,
       DIRECT = 128, ORDERED = 0x2000, INDEXED = 0x8000 };
/* The upper byte describes instances of a class mirror. PLAIN and INTERNAL
   are metadata only. They must never participate in the structural BFS. */
enum { INTERNAL = 8, PLAIN = 16 };
#define MIRROR_BITS ((STORAGE | LINK | ARRAY | INTERNAL | PLAIN | LEAF) << 8)
/* A key with no structural role needs no Node. Its marker is replaced on identification. */
#define KEY_ONLY ((jlong)0x80000000u)
#define ORDERED_ONLY ((jlong)0x80000001u)
#define EARLY_ONLY ((jlong)0x80000002u)
/* An array instance is never a class mirror. Reuse the upper flag byte for
   its key layout and whether any ordinary member preceded classification. */
enum { FLAT_KEYS = 0x0100, EVEN_KEYS = 0x0200, EARLY = 0x0400 };
#define IS_MARKER(tag) ((uint32_t)(tag) >= (uint32_t)KEY_ONLY)
/* Low 32 bits are a unique index. High bits on class mirrors describe their instances. */
#define TYPE(tag) ((uint32_t)((uint64_t)(tag) >> 32))
typedef struct {
    uint32_t first;
    uint16_t flags, slot;
} Node;
typedef struct {
    uint32_t parent, next;
} Edge;
typedef struct {
    uint32_t parent, next;
    jint index; /* static field i is ~i, array locations have an ARRAY parent */
} Holder;
typedef struct {
    uint32_t owner, target, owner_class;
    jint index; /* as in Holder, the ARRAY node flag distinguishes an element from a field */
} DirectReference;
/* Sparse, scan-local metadata indexed by the existing low tag id. Class mirrors
   and wrapper instances share the id space, never Node.flags or tag type bits. */
enum { SPORE_CLASS = 1, ATOMIC_CLASS = 2, SPORE_OWNED = 4, UNKNOWN_SOURCE = 8 };
typedef struct {
    uint8_t *pages[TOTAL_PAGES];
    uint32_t extra_ids, run_start;
    uint32_t instances, statics, arrays, atomics;
} Sources;
typedef struct {
    jvmtiEnv *ti;
    Node *nodes[TOTAL_PAGES];
    Sources *sources;
    Edge *edges[EDGE_PAGES];
    Holder *holders[EDGE_PAGES];
    uint32_t *queue;
    uint32_t count, edge_count, holder_count, capacity, tail, cursor, current_edge, duplicates, calls;
    jlong bytes, micros;
    int incomplete, collections_incomplete, references_incomplete;
    DirectReference *direct;
    uint32_t *target_index;
    uint32_t target_base, input, snapshot, direct_count, direct_capacity, owners, markers;
    uint32_t discovered, skipped_collection, skipped_internal, unresolved, skipped_index;
    uint32_t ordinary_owners, plain_classes;
    uint32_t *key_arrays, key_count, key_capacity;
} Scan;

static void fail(JNIEnv *env, const char *message) {
    if ((*env)->ExceptionCheck(env)) return;
    jclass type = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (type) (*env)->ThrowNew(env, type, message);
}

static jvmtiEnv *open_environment(JNIEnv *env) {
    JavaVM *vm;
    jvmtiEnv *ti = NULL;
    jvmtiCapabilities potential = {0}, request = {0}, active = {0};
    if ((*env)->GetJavaVM(env, &vm) != JNI_OK ||
        spore_jvmti_open_internal_env(vm, &ti, JVMTI_VERSION_1_2, 0) != JNI_OK || !ti) return NULL;
    request.can_tag_objects = 1;
    if (!(*ti)->GetPotentialCapabilities(ti, &potential) && potential.can_tag_objects &&
        !(*ti)->AddCapabilities(ti, &request) && !(*ti)->GetCapabilities(ti, &active) &&
        active.can_tag_objects) return ti;
    spore_jvmti_dispose_internal_env(ti);
    return NULL;
}

JNIEXPORT jboolean JNICALL JNI_METHOD(canScanHeapReferences0)(JNIEnv *env, jclass type) {
    (void)type;
    jvmtiEnv *ti = open_environment(env);
    if (!ti) return JNI_FALSE;
    spore_jvmti_dispose_internal_env(ti);
    return JNI_TRUE;
}

static void release_scan(Scan *s) {
    if (!s) return;
    if (s->ti) spore_jvmti_dispose_internal_env(s->ti);
    for (unsigned i = 0; i < TOTAL_PAGES && s->nodes[i]; i++) free(s->nodes[i]);
    if (s->sources) {
        for (unsigned i = 0; i < TOTAL_PAGES; i++) free(s->sources->pages[i]);
        free(s->sources);
    }
    for (unsigned i = 0; i < EDGE_PAGES && s->edges[i]; i++) free(s->edges[i]);
    for (unsigned i = 0; i < EDGE_PAGES && s->holders[i]; i++) free(s->holders[i]);
    free(s->key_arrays);
    free(s->direct);
    free(s->target_index);
    free(s->queue);
    free(s);
}

static inline Node *node(Scan *s, uint32_t id) {
    return &s->nodes[id >> PAGE_BITS][id & PAGE_MASK];
}
static inline Edge *edge(Scan *s, uint32_t id) {
    return &s->edges[id >> PAGE_BITS][id & PAGE_MASK];
}
static inline Holder *holder(Scan *s, uint32_t id) {
    return &s->holders[id >> PAGE_BITS][id & PAGE_MASK];
}

static uint32_t identify(Scan *s, jlong *tag, unsigned flags) {
    if (IS_MARKER(*tag)) {
        flags |= *tag == EARLY_ONLY ? EARLY : *tag == ORDERED_ONLY ? ORDERED : INDEXED;
        s->markers--;
        *tag = 0;
    }
    uint32_t id = (uint32_t)*tag;
    if (id) return id;
    id = s->count + 1;
    unsigned page = id >> PAGE_BITS;
    if (page >= (s->snapshot ? TOTAL_PAGES : NODE_PAGES)) return 0;
    if (!s->nodes[page]) {
        s->nodes[page] = calloc(PAGE_SIZE_ITEMS, sizeof(Node));
        if (!s->nodes[page]) return 0;
        s->bytes += PAGE_SIZE_ITEMS * sizeof(Node);
    }
    s->count = id;
    *tag |= id;
    node(s, id)->flags = flags;
    return id;
}

static inline unsigned source_flags(Scan *s, uint32_t id) {
    /* Late class mirrors can still carry key-only markers, not node ids. */
    if (id > s->count) return 0;
    uint8_t *page = s->sources->pages[id >> PAGE_BITS];
    return page ? page[id & PAGE_MASK] : 0;
}

static void mark_source(Scan *s, uint32_t id, unsigned flags) {
    uint8_t **page = &s->sources->pages[id >> PAGE_BITS];
    if (!*page) {
        *page = calloc(PAGE_SIZE_ITEMS, 1);
        if (!*page) { s->references_incomplete = 1; return; }
        s->bytes += PAGE_SIZE_ITEMS;
    }
    (*page)[id & PAGE_MASK] |= flags;
}

static inline unsigned field_source(Scan *s, jlong mirror) {
    /* A late-loaded class might already have an ordinary object id as a
       collection holder. Only prepare_types assigns mirror type bits. */
    if (!TYPE(mirror)) return UNKNOWN_SOURCE;
    return source_flags(s, (uint32_t)mirror) & SPORE_CLASS;
}

static void protect_wrapper(Scan *s, jlong *tag, unsigned child, unsigned source) {
    if ((!*tag || IS_MARKER(*tag)) && ++s->sources->extra_ids > WRAPPER_PAGES * PAGE_SIZE_ITEMS) {
        s->references_incomplete = 1;
        return;
    }
    uint32_t id = identify(s, tag, child);
    if (!id) s->references_incomplete = 1;
    else mark_source(s, id, source == SPORE_CLASS ? SPORE_OWNED : UNKNOWN_SOURCE);
}

static int skip_wrapper(Scan *s, uint32_t id, uint32_t count) {
    unsigned flags = source_flags(s, id);
    if (flags & SPORE_OWNED) {
        if (node(s, id)->flags & ARRAY) s->sources->arrays += count;
        else s->sources->atomics += count;
        return 1;
    }
    if (flags & UNKNOWN_SOURCE) { s->unresolved += count; return 1; }
    return 0;
}

static void record_direct(Scan *s, jlong *parent_tag, unsigned parent, jlong parent_class_tag,
                          uint32_t target, jint index) {
    s->discovered++;
    if (s->references_incomplete) return;
    if ((uint32_t)*parent_tag == s->input || (uint32_t)*parent_tag == s->snapshot) {
        s->skipped_internal++;
        return;
    }
    uint32_t owner_class = (uint32_t)parent_class_tag;
    if (parent != ARRAY) {
        unsigned source = field_source(s, index < 0 ? *parent_tag : parent_class_tag);
        if (source == UNKNOWN_SOURCE) { s->unresolved++; return; }
        if (source == SPORE_CLASS) {
            if (index < 0) s->sources->statics++;
            else s->sources->instances++;
            return;
        }
    }
    if (*parent_tag && !IS_MARKER(*parent_tag)) {
        if (skip_wrapper(s, (uint32_t)*parent_tag, 1)) return;
    } else if (!parent) {
        if (source_flags(s, owner_class) & ATOMIC_CLASS) {
            if (++s->sources->extra_ids > WRAPPER_PAGES * PAGE_SIZE_ITEMS) goto limit;
        } else if (++s->ordinary_owners > MAX_REFERENCE_OWNERS) goto limit;
    }
    uint32_t owner = identify(s, parent_tag, parent);
    if (!owner) goto limit;
    /* An array that by itself exceeds the entire result limit can never be
       delivered. Keep just its count (target id zero) until ownership is known.
       Interleaved runs are also checked against the limit in select_direct. */
    if (!s->direct_count || s->direct[s->direct_count - 1].owner != owner) {
        s->sources->run_start = s->direct_count;
    } else if (parent == ARRAY) {
        uint32_t start = s->sources->run_start;
        if (!s->direct[start].target) {
            s->direct[start].index++;
            return;
        }
        if (s->direct_count - start == MAX_DIRECT_REFERENCES) {
            s->direct[start].target = 0;
            s->direct[start].index = MAX_DIRECT_REFERENCES + 1;
            s->direct_count = start + 1;
            return;
        }
    }
    if (s->direct_count == MAX_PENDING_REFERENCES) goto limit;
    if (s->direct_count == s->direct_capacity) {
        uint32_t capacity = s->direct_capacity ? 2 * s->direct_capacity : 1024;
        DirectReference *block = realloc(s->direct, capacity * sizeof(*block));
        if (!block) goto limit;
        s->bytes += (capacity - s->direct_capacity) * sizeof(*block);
        s->direct_capacity = capacity;
        s->direct = block;
    }
    s->direct[s->direct_count++] = (DirectReference){owner, target, owner_class, index};
    return;
limit:
    s->references_incomplete = 1;
}

/* Save only structural array ids. Their elements can have been visited before
   the store itself. A MapN has alternating key/value slots. */
static void remember_keys(Scan *s, uint32_t id, int alternating) {
    if (s->references_incomplete) return;
    Node *array = node(s, id);
    unsigned role = alternating ? EVEN_KEYS : FLAT_KEYS;
    if (array->flags & (FLAT_KEYS | role)) return;
    array->flags |= role;
    if (!(array->flags & EARLY)) return;
    if (s->key_count == MAX_KEY_ARRAYS) goto limit;
    if (s->key_count == s->key_capacity) {
        uint32_t capacity = s->key_capacity ? 2 * s->key_capacity : 128;
        uint32_t *ids = realloc(s->key_arrays, capacity * sizeof(*ids));
        if (!ids) goto limit;
        s->bytes += (capacity - s->key_capacity) * sizeof(*ids);
        s->key_capacity = capacity;
        s->key_arrays = ids;
    }
    s->key_arrays[s->key_count++] = alternating ? ~id : id;
    return;
limit:
    s->references_incomplete = 1;
}

static inline void mark_key(Scan *s, jlong *tag, uint32_t id, int ordered) {
    if (id) node(s, id)->flags |= ordered ? ORDERED : INDEXED;
    else if (!*tag || ordered) {
        if (!*tag) s->markers++;
        *tag = ordered ? ORDERED_ONLY : KEY_ONLY;
    }
}

/* Keep all holders of containers, but only structural links on the way to a member.
   Continue through arbitrary business objects, even when the edge itself can be discarded. */
static jint JNICALL record_reference(jvmtiHeapReferenceKind kind,
        const jvmtiHeapReferenceInfo *info, jlong class_tag, jlong parent_class_tag,
        jlong size, jlong *tag, jlong *parent_tag, jint length, void *context) {
    (void)size;
    if (TYPE(class_tag) == LEAF && !*tag) return 0;
    if (!parent_tag || !info || (kind != JVMTI_HEAP_REFERENCE_FIELD &&
        kind != JVMTI_HEAP_REFERENCE_STATIC_FIELD &&
        kind != JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT)) return JVMTI_VISIT_OBJECTS;
    Scan *s = context;
    unsigned child = TYPE(class_tag), parent = TYPE(parent_class_tag);
    if (child == LEAF || child == PLAIN || child == INTERNAL) child = 0;
    /* Only direct FIELD edges confer ownership. Never follow ownership from a
       wrapper to its contents. Preserve the normal key, holder and BFS paths. */
    if (s->snapshot && !s->references_incomplete && kind != JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT) {
        jlong mirror = kind == JVMTI_HEAP_REFERENCE_STATIC_FIELD ? *parent_tag : parent_class_tag;
        unsigned source = field_source(s, mirror);
        if (source && (child == ARRAY || (source_flags(s, (uint32_t)class_tag) & ATOMIC_CLASS)))
            protect_wrapper(s, tag, child, source);
    }
    if (parent == PLAIN || kind == JVMTI_HEAP_REFERENCE_STATIC_FIELD) parent = 0;
    if (parent == INTERNAL || (s->snapshot && !TYPE(parent_class_tag) &&
                               kind == JVMTI_HEAP_REFERENCE_FIELD)) {
        /* Includes previous batches' columns, other live scans and objects of
           classes loaded after prepare_types. Never assume their arrays are free. */
        if (child == ARRAY) {
            uint32_t array = identify(s, tag, ARRAY);
            if (array) node(s, array)->flags |= BACKING;
            else s->references_incomplete = 1;
        }
        if (parent == INTERNAL) return JVMTI_VISIT_OBJECTS;
    }
    /* Both tag pointers can designate the same word. Read target identity before
       assigning an owner id. Only the low half is an object id, including for mirrors. */
    uint32_t id = IS_MARKER(*tag) ? 0 : (uint32_t)*tag;
    unsigned flags = id ? node(s, id)->flags : 0;
    jint index = kind == JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT ? info->array.index :
            kind == JVMTI_HEAP_REFERENCE_STATIC_FIELD ? ~info->field.index : info->field.index;
    /* A business value remains eligible even if its sibling key is protected.
       Mark identity only, without retaining edges to non-target business objects. */
    if (s->snapshot && !child && index >= 0) {
        if (parent & (LINK | STORAGE)) {
            Node *layout = node(s, (uint32_t)parent_class_tag);
            if (layout->first == SET_MEMBERS || layout->first == (uint32_t)index + 1)
                mark_key(s, tag, id, layout->flags & ORDERED);
        } else if (parent == ARRAY) {
            if (!*parent_tag) {
                *parent_tag = EARLY_ONLY;
                s->markers++;
            } else if (!IS_MARKER(*parent_tag)) {
                Node *array = node(s, (uint32_t)*parent_tag);
                if ((array->flags & FLAT_KEYS) || ((array->flags & EVEN_KEYS) && !(index & 1)))
                    mark_key(s, tag, id, 0);
                else array->flags |= EARLY;
            }
        }
    }
    if (flags & DIRECT) {
        if ((kind == JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT && !(parent & ARRAY)) ||
            (kind == JVMTI_HEAP_REFERENCE_FIELD && !TYPE(parent_class_tag))) s->unresolved++;
        else record_direct(s, parent_tag, parent, parent_class_tag, id, index);
    }
    if (!(child & STORAGE) && (!parent || (!child && !(flags & TARGET))))
        return JVMTI_VISIT_OBJECTS;
    uint32_t to = identify(s, tag, child);
    uint32_t from = identify(s, parent_tag, parent);
    if (!from || !to || s->edge_count + s->holder_count + 1 >= EDGE_PAGES * PAGE_SIZE_ITEMS) goto limit;
    Node *dest = node(s, to);
    if (dest->flags & STORAGE) {
        uint32_t pos = ++s->holder_count;
        unsigned page = pos >> PAGE_BITS;
        if (!s->holders[page]) {
            s->holders[page] = malloc(PAGE_SIZE_ITEMS * sizeof(Holder));
            if (!s->holders[page]) goto limit;
            s->bytes += PAGE_SIZE_ITEMS * sizeof(Holder);
        }
        Holder *h = holder(s, pos);
        h->parent = from;
        h->index = index;
        h->next = dest->first;
        dest->first = pos;
    } else {
        uint32_t pos = ++s->edge_count;
        unsigned page = pos >> PAGE_BITS;
        if (!s->edges[page]) {
            s->edges[page] = malloc(PAGE_SIZE_ITEMS * sizeof(Edge));
            if (!s->edges[page]) goto limit;
            s->bytes += PAGE_SIZE_ITEMS * sizeof(Edge);
        }
        if ((child & ARRAY) && (parent & (STORAGE | LINK))) {
            dest->flags |= BACKING;
            if (s->snapshot && parent == STORAGE && length > 0) {
                uint32_t role = node(s, (uint32_t)parent_class_tag)->first;
                if (role == SET_MEMBERS || role == ALTERNATING_KEYS || role == (uint32_t)index + 1)
                    remember_keys(s, to, role == ALTERNATING_KEYS);
            }
        }
        *edge(s, pos) = (Edge){from, dest->first};
        dest->first = pos;
    }
    return JVMTI_VISIT_OBJECTS;
limit:
    s->incomplete = 1;
    return JVMTI_VISIT_ABORT;
}

static int enqueue(Scan *s, uint32_t id) {
    Node *n = node(s, id);
    if (n->flags & SEEN) {
        s->duplicates++;
        return 1;
    }
    if (s->capacity == s->tail) {
        uint32_t capacity = s->capacity ? 2 * s->capacity : 1024;
        uint32_t *queue = realloc(s->queue, capacity * sizeof(uint32_t));
        if (!queue) return 0;
        s->bytes += (capacity - s->capacity) * sizeof(uint32_t);
        s->capacity = capacity;
        s->queue = queue;
    }
    n->flags |= SEEN;
    s->queue[s->tail++] = id;
    return 1;
}

static int prepare_keys(JNIEnv *env, Scan *s);
static int flat_map_layout(JNIEnv *env, Scan *s, jclass c, Node *layout, const char *signature);

/* Match SporeJudge.isSporeClass exactly, including hidden class suffixes and
   names continuing the prefix without a slash. Array signatures start with '['. */
static int prepare_source(JNIEnv *env, Scan *s, jclass c, jclass atomic, jclass set,
                          jclass map, uint32_t id, unsigned category) {
    static const char prefix[] = "Lcom/Harbinger/Spore";
    char *signature = NULL;
    if ((*s->ti)->GetClassSignature(s->ti, c, &signature, NULL)) return 0;
    unsigned flags = !strncmp(signature, prefix, sizeof(prefix) - 1) ? SPORE_CLASS : 0;
    if ((*env)->IsAssignableFrom(env, c, atomic)) flags |= ATOMIC_CLASS;
    if (flags) mark_source(s, id, flags);
    int ok = 1;
    if (category == STORAGE) {
        Node *layout = node(s, id);
        if ((*env)->IsAssignableFrom(env, c, set)) layout->first = SET_MEMBERS;
        else if ((*env)->IsAssignableFrom(env, c, map)) ok = flat_map_layout(env, s, c, layout, signature);
    }
    (*s->ti)->Deallocate(s->ti, (unsigned char *)signature);
    return ok;
}

static int prepare_types(JNIEnv *env, Scan *s) {
    jvmtiEnv *ti = s->ti;
    /* These exact JDK 17 instance layouts have no outward references other than
       primitive arrays. Class mirrors and their static fields are still traversed. */
    const char *leaves[] = {"[I", "[J", "[B", "[C", "[F", "[D", "[Z", "[S",
        "java/lang/String", "java/lang/Integer", "java/lang/Long", "java/lang/Byte",
        "java/lang/Double", "java/lang/Float", "java/lang/Boolean", "java/lang/Short",
        "java/lang/Character"};
    for (unsigned i = 0; i < sizeof(leaves)/sizeof(leaves[0]); i++) {
        jclass c = (*env)->FindClass(env, leaves[i]);
        jlong tag = (jlong)LEAF << 32;
        if (!c || !identify(s, &tag, LEAF << 8) || (*ti)->SetTag(ti, c, tag)) return 0;
        (*env)->DeleteLocalRef(env, c);
    }
    jclass atomic = NULL;
    if (s->snapshot) {
        s->sources = calloc(1, sizeof(Sources));
        if (s->sources) {
            s->bytes += sizeof(Sources);
            atomic = (*env)->FindClass(env, "java/util/concurrent/atomic/AtomicReference");
        }
        if (!atomic) {
            (*env)->ExceptionClear(env);
            s->references_incomplete = 1;
        }
        const char *internal[] = {"com/Harbinger/Spore/Core/agents/ReferenceBatch$EntityReferences",
            "com/Harbinger/Spore/Core/agents/JVMTIPointerUtil$ReferenceScan",
            "com/Harbinger/Spore/Core/utils/entityCollection/CleanJob"};
        for (unsigned i = 0; i < sizeof(internal)/sizeof(internal[0]); i++) {
            jclass c = (*env)->FindClass(env, internal[i]);
            jlong tag = (jlong)INTERNAL << 32;
            if (!c || !identify(s, &tag, INTERNAL << 8) || (*ti)->SetTag(ti, c, tag)) {
                (*env)->ExceptionClear(env);
                s->references_incomplete = 1;
                break;
            }
            (*env)->DeleteLocalRef(env, c);
        }
    }
    const char *types[] = {"java/util/Collection", "java/util/Map", "[Ljava/lang/Object;",
        "java/util/Map$Entry", "java/util/LinkedList$Node",
        "java/util/concurrent/ConcurrentLinkedQueue$Node",
        "java/util/concurrent/ConcurrentLinkedDeque$Node", "java/util/concurrent/LinkedBlockingQueue$Node",
        "java/util/concurrent/LinkedBlockingDeque$Node", "java/util/concurrent/ConcurrentSkipListMap$Node",
        "java/util/concurrent/LinkedTransferQueue$Node"};
    jclass classes[sizeof(types)/sizeof(types[0])];
    for (unsigned i = 0; i < sizeof(types)/sizeof(types[0]); i++) {
        classes[i] = (*env)->FindClass(env, types[i]);
        if (!classes[i]) return 0;
    }
    jclass set = (*env)->FindClass(env, "java/util/Set");
    if (!set) return 0;
    jint count;
    jclass *loaded;
    /* GetLoadedClasses returns the entire snapshot as JNI locals in a single call. */
    if ((*env)->EnsureLocalCapacity(env, 65536) < 0) return 0;
    if ((*ti)->GetLoadedClasses(ti, &count, &loaded)) return 0;
    int ok = 1;
    for (jint i = 0; i < count; i++) {
        jclass c = loaded[i];
        unsigned category = 0;
        if ((*env)->IsAssignableFrom(env, c, classes[0]) || (*env)->IsAssignableFrom(env, c, classes[1]))
            category = STORAGE;
        else if ((*env)->IsAssignableFrom(env, c, classes[2])) category = ARRAY;
        else if ((*env)->IsAssignableFrom(env, c, classes[3])) category = LINK;
        else for (unsigned j = 4; j < sizeof(classes)/sizeof(classes[0]); j++)
            if ((*env)->IsSameObject(env, c, classes[j])) { category = LINK; break; }
        if (!category && s->snapshot && !s->references_incomplete) {
            jlong existing = 0;
            if ((*ti)->GetTag(ti, c, &existing)) s->references_incomplete = 1;
            else if (!existing) {
                if (++s->plain_classes > EXTRA_PAGES * PAGE_SIZE_ITEMS - MAX_REFERENCE_OWNERS - 8)
                    s->references_incomplete = 1;
                else category = PLAIN;
            }
        }
        if (category) {
            jlong tag = (jlong)category << 32;
            if (!identify(s, &tag, category << 8) || (*ti)->SetTag(ti, c, tag)) ok = 0;
            else if (category != ARRAY && s->snapshot && !s->references_incomplete &&
                    !prepare_source(env, s, c, atomic, set, classes[1], (uint32_t)tag, category)) {
                (*env)->ExceptionClear(env);
                s->references_incomplete = 1;
            }
        }
        (*env)->DeleteLocalRef(env, c);
        if (!ok) break;
    }
    (*ti)->Deallocate(ti, (unsigned char *)loaded);
    if (atomic) (*env)->DeleteLocalRef(env, atomic);
    return ok;
}

JNIEXPORT jlong JNICALL JNI_METHOD(beginTargetScan0)(JNIEnv *env, jclass type, jobjectArray targets,
        jobjectArray snapshot, jbyteArray modes) {
    (void)type;
    jint length = (*env)->GetArrayLength(env, targets);
    if (length > MAX_TARGETS) {
        fail(env, "Incomplete JVMTI scan: target limit exceeded");
        return 0;
    }
    Scan *s = calloc(1, sizeof(Scan));
    if (!s || !(s->ti = open_environment(env))) {
        fail(env, "JVMTI heap scan unavailable (allocation or can_tag_objects)");
        release_scan(s);
        return 0;
    }
    s->bytes = sizeof(Scan);
    jvmtiEnv *ti = s->ti;
    jbyte *bits = NULL;
    if (snapshot) {
        if (!modes || (*env)->GetArrayLength(env, modes) != length ||
            (*env)->GetArrayLength(env, snapshot) != length) goto failed;
        jlong input_tag = 0, snapshot_tag = 0;
        s->input = identify(s, &input_tag, ARRAY);
        s->snapshot = identify(s, &snapshot_tag, ARRAY);
        if (!s->input || !s->snapshot || (*ti)->SetTag(ti, targets, input_tag) ||
            (*ti)->SetTag(ti, snapshot, snapshot_tag)) goto failed;
        s->target_index = malloc(length * sizeof(uint32_t));
        if (!s->target_index) s->references_incomplete = 1;
        else s->bytes += length * sizeof(uint32_t);
    }
    if (!prepare_types(env, s)) goto failed;
    if (snapshot && !prepare_keys(env, s)) {
        (*env)->ExceptionClear(env);
        s->references_incomplete = 1;
    }
    if (snapshot && !(bits = (*env)->GetByteArrayElements(env, modes, NULL))) goto failed;
    s->target_base = s->count + 1;
    for (jint i = 0; i < length; i++) {
        jobject obj = (*env)->GetObjectArrayElement(env, snapshot ? snapshot : targets, i);
        jlong tag = 0;
        if (!obj || (*ti)->GetTag(ti, obj, &tag)) goto failed;
        uint32_t id = (uint32_t)tag;
        if (!tag) {
            id = identify(s, &tag, TARGET);
            if (!id || (*ti)->SetTag(ti, obj, tag)) goto failed;
            if (s->target_index) s->target_index[id - s->target_base] = i;
        } else if (!(node(s, id)->flags & TARGET)) goto failed;
        if (bits && (bits[i] & 2)) node(s, id)->flags |= DIRECT;
        if ((!bits || (bits[i] & 1)) && !s->collections_incomplete && !enqueue(s, id))
            s->collections_incomplete = 1;
        (*env)->DeleteLocalRef(env, obj);
    }
    if (bits) (*env)->ReleaseByteArrayElements(env, modes, bits, JNI_ABORT);
    bits = NULL;
    jvmtiHeapCallbacks callbacks = {0};
    callbacks.heap_reference_callback = record_reference;
    LARGE_INTEGER start, end, frequency;
    QueryPerformanceFrequency(&frequency);
    QueryPerformanceCounter(&start);
    s->calls++;
    jvmtiError status = (*ti)->FollowReferences(ti, 0, NULL, NULL, &callbacks, s);
    QueryPerformanceCounter(&end);
    s->micros = (end.QuadPart - start.QuadPart) * 1000000 / frequency.QuadPart;
    if (status || s->incomplete) goto failed;
    return (jlong)(intptr_t)s;
failed:
    if (bits) (*env)->ReleaseByteArrayElements(env, modes, bits, JNI_ABORT);
    fail(env, s->incomplete ? "Incomplete JVMTI scan: native graph limit or allocation failure" :
                             "Incomplete JVMTI scan: metadata, target tag or FollowReferences failed");
    release_scan(s);
    return 0;
}

/* Index construction is indivisible. Reverse BFS resumes at an edge, even for a high fan-in node.
   Stop at the first physical store. Its views and proxies are holders, never independent clear paths. */
JNIEXPORT jboolean JNICALL JNI_METHOD(advanceReferenceAnalysis0)(JNIEnv *env, jclass type,
        jlong handle, jint budget) {
    (void)type;
    Scan *s = (Scan *)(intptr_t)handle;
    (void)env;
    if (s->collections_incomplete) return JNI_TRUE;
    while (s->cursor < s->tail && budget-- > 0) {
        Node *n = node(s, s->queue[s->cursor]);
        if ((n->flags & STORAGE) || !n->first) {
            s->cursor++;
            continue;
        }
        Edge *e = edge(s, s->current_edge ? s->current_edge : n->first);
        s->current_edge = e->next;
        if (!s->current_edge) s->cursor++;
        if (!enqueue(s, e->parent)) {
            s->collections_incomplete = 1;
            return JNI_TRUE;
        }
    }
    return s->cursor == s->tail;
}


/* JVMTI jvmtiHeapReferenceInfoField: distinct transitive interfaces first, then
   Object..C, including every primitive/static field in GetClassFields order. */
#define TYPE_LIMIT 256
typedef struct {
    jclass interfaces[TYPE_LIMIT];
    int count, fields;
} Interfaces;

static int count_interfaces(JNIEnv *env, jvmtiEnv *ti, jclass c, Interfaces *seen) {
    jclass *direct;
    jint count;
    if ((*ti)->GetImplementedInterfaces(ti, c, &count, &direct)) return 0;
    int ok = 1;
    for (jint i = 0; i < count; i++) {
        int j = 0;
        while (j < seen->count && !(*env)->IsSameObject(env, direct[i], seen->interfaces[j])) j++;
        if (j < seen->count) {
            (*env)->DeleteLocalRef(env, direct[i]);
            continue;
        }
        jint n;
        jfieldID *fields;
        if (seen->count == TYPE_LIMIT || (*ti)->GetClassFields(ti, direct[i], &n, &fields)) {
            ok = 0;
            break;
        }
        if (fields) (*ti)->Deallocate(ti, (unsigned char *)fields);
        seen->interfaces[seen->count++] = direct[i];
        seen->fields += n;
        if (!count_interfaces(env, ti, direct[i], seen)) { ok = 0; break; }
    }
    if (direct) (*ti)->Deallocate(ti, (unsigned char *)direct);
    return ok;
}

/* Used in both directions. A key layout is accepted only for a known JDK
   implementation and its exact field ID, never a name match on application fields. */
static jobject field_at(JNIEnv *env, jvmtiEnv *ti, jclass c, jboolean stat, jint index,
                        jfieldID wanted, uint32_t *position) {
    jclass owner = c;
    jclass lineage[TYPE_LIMIT];
    Interfaces seen = {0};
    int depth = 0;
    while (c) {
        if (depth == TYPE_LIMIT || !count_interfaces(env, ti, c, &seen)) return NULL;
        lineage[depth++] = c;
        c = (*env)->GetSuperclass(env, c);
    }
    if (wanted) *position = seen.fields;
    else index -= seen.fields;
    while (depth && index >= 0) {
        c = lineage[--depth];
        jint count;
        jfieldID *fields;
        if ((*ti)->GetClassFields(ti, c, &count, &fields)) return NULL;
        if (wanted) {
            jint i = 0;
            while (i < count && fields[i] != wanted) i++;
            if (fields) (*ti)->Deallocate(ti, (unsigned char *)fields);
            *position += i;
            if (i < count) return c;
            continue;
        }
        jfieldID id = index < count ? fields[index] : NULL;
        if (fields) (*ti)->Deallocate(ti, (unsigned char *)fields);
        if (id) {
            jclass declaring;
            jint modifiers;
            if ((*ti)->GetFieldDeclaringClass(ti, c, id, &declaring) ||
                (*ti)->GetFieldModifiers(ti, declaring, id, &modifiers) ||
                !!(modifiers & 8) != stat || (stat && !(*env)->IsSameObject(env, declaring, owner)))
                return NULL;
            return (*env)->ToReflectedField(env, declaring, id, stat);
        }
        index -= count;
    }
    return NULL;
}

static jobject resolve_field(JNIEnv *env, jvmtiEnv *ti, jobject owner, jint index) {
    jboolean stat = index < 0;
    jclass c = stat ? (jclass)owner : (*env)->GetObjectClass(env, owner);
    jint status;
    if (stat && ((*ti)->GetClassStatus(ti, c, &status) || !(status & JVMTI_CLASS_STATUS_INITIALIZED)))
        return NULL;
    return c ? field_at(env, ti, c, stat, stat ? ~index : index, NULL, NULL) : NULL;
}

/* JDK immutable maps and the concrete flat fastutil layouts used by the
   project. Verify the exact JVM descriptor before using a key column. */
static int flat_map_layout(JNIEnv *env, Scan *s, jclass c, Node *layout, const char *signature) {
    jvmtiEnv *ti = s->ti;
    int single = !strcmp(signature, "Ljava/util/ImmutableCollections$Map1;");
    int flat = !strcmp(signature, "Lit/unimi/dsi/fastutil/objects/Object2ObjectArrayMap;") ||
               !strcmp(signature, "Lit/unimi/dsi/fastutil/objects/Object2ObjectOpenHashMap;") ||
               !strcmp(signature, "Lit/unimi/dsi/fastutil/objects/Object2ObjectLinkedOpenHashMap;") ||
               !strcmp(signature, "Lit/unimi/dsi/fastutil/objects/Object2FloatOpenHashMap;");
    if (!strcmp(signature, "Ljava/util/ImmutableCollections$MapN;")) layout->first = ALTERNATING_KEYS;
    if (!flat && !single) return 1;
    jint status;
    if ((*ti)->GetClassStatus(ti, c, &status)) return 0;
    if (!(status & JVMTI_CLASS_STATUS_INITIALIZED)) return 1;
    if ((*env)->PushLocalFrame(env, 2 * TYPE_LIMIT + 8) < 0) return 0;
    jfieldID key = (*env)->GetFieldID(env, c, single ? "k0" : "key",
                                     single ? "Ljava/lang/Object;" : "[Ljava/lang/Object;");
    uint32_t index = 0;
    int ok = key && field_at(env, ti, c, JNI_FALSE, 0, key, &index);
    if (ok) layout->first = index + 1;
    (*env)->PopLocalFrame(env, NULL);
    return ok;
}

static int prepare_keys(JNIEnv *env, Scan *s) {
    static const struct { const char *type, *field; int ordered; } entries[] = {
        {"java/util/HashMap$Node", "key", 0}, {"java/util/LinkedHashMap$Entry", "key", 0},
        {"java/util/HashMap$TreeNode", "key", 1}, {"java/util/TreeMap$Entry", "key", 1},
        {"java/util/Hashtable$Entry", "key", 0}, {"java/util/WeakHashMap$Entry", "referent", 0},
        {"java/util/concurrent/ConcurrentHashMap$Node", "key", 0},
        {"java/util/concurrent/ConcurrentHashMap$TreeNode", "key", 1},
        {"java/util/concurrent/ConcurrentSkipListMap$Node", "key", 1}
    };
    for (unsigned i = 0; i < sizeof(entries)/sizeof(entries[0]); i++) {
        if ((*env)->PushLocalFrame(env, 2 * TYPE_LIMIT + 8) < 0) return 0;
        jclass c = (*env)->FindClass(env, entries[i].type);
        jfieldID key = c ? (*env)->GetFieldID(env, c, entries[i].field, "Ljava/lang/Object;") : NULL;
        uint32_t index = 0;
        jlong tag = 0;
        int ok = key && field_at(env, s->ti, c, JNI_FALSE, 0, key, &index) &&
                !(*s->ti)->GetTag(s->ti, c, &tag);
        if (ok && !tag) {
            tag = (jlong)LINK << 32;
            ok = identify(s, &tag, LINK << 8) && !(*s->ti)->SetTag(s->ti, c, tag);
        }
        /* Class mirrors have no incoming member list. Reuse that word for key metadata. */
        if (ok) {
            Node *layout = node(s, (uint32_t)tag);
            layout->first = index + 1;
            if (entries[i].ordered) layout->flags |= ORDERED;
        }
        (*env)->PopLocalFrame(env, NULL);
        if (!ok) return 0;
    }
    return 1;
}

static int select_object(Scan *s, uint32_t id, jlong *tags, jint *count, jint limit) {
    Node *n = node(s, id);
    if (n->slot) return 1;
    if (*count >= limit) return 0;
    unsigned category = n->flags & ARRAY ? 0 : (n->flags & MIRROR_BITS) >> 8;
    tags[*count] = ((jlong)category << 32) | id;
    n->slot = ++*count;
    return 1;
}

static int select_results(Scan *s, jlong *tags, jint *count) {
    unsigned locations = 0;
    for (uint32_t k = 0; k < s->tail; k++) {
        uint32_t i = s->queue[k];
        Node *n = node(s, i);
        if (!(n->flags & STORAGE)) continue;
        if (!select_object(s, i, tags, count, MAX_COLLECTION_RESULTS)) return 0;
        for (uint32_t j = n->first; j; j = holder(s, j)->next) {
            uint32_t parent = holder(s, j)->parent;
            if (++locations > MAX_COLLECTION_LOCATIONS) return 0;
            if (!(node(s, parent)->flags & (LINK | BACKING)) &&
                !select_object(s, parent, tags, count, MAX_COLLECTION_RESULTS)) return 0;
        }
    }
    return 1;
}

static void deliver(JNIEnv *env, Scan *s, jobject batch, jmethodID add, jmethodID share, jobject *objects) {
    for (uint32_t k = 0; k < s->tail; k++) {
        uint32_t i = s->queue[k];
        Node *n = node(s, i);
        if (!(n->flags & STORAGE)) continue;
        jobject storage = objects[n->slot];
        if (!storage) continue; /* unreachable since the traversal */
        (*env)->CallVoidMethod(env, batch, add, storage, NULL, NULL, (jint)-1);
        if ((*env)->ExceptionCheck(env)) return;
        for (uint32_t j = n->first; j; j = holder(s, j)->next) {
            Holder *e = holder(s, j);
            Node *parent = node(s, e->parent);
            jobject holder = objects[parent->slot];
            jobject field = NULL;
            jint index = -2; /* alias in another container, node or backing array */
            if ((*env)->PushLocalFrame(env, 2 * TYPE_LIMIT + 8) < 0) return;
            if (!(parent->flags & (STORAGE | LINK | BACKING)) && holder) {
                if (parent->flags & ARRAY) index = e->index;
                else {
                    field = resolve_field(env, s->ti, holder, e->index);
                    if ((*env)->ExceptionCheck(env)) {
                        (*env)->ExceptionClear(env);
                        field = NULL;
                    }
                    index = field ? -1 : -3;
                }
            }
            if (!(*env)->ExceptionCheck(env))
                (*env)->CallVoidMethod(env, batch, add, storage, holder, field, index);
            (*env)->PopLocalFrame(env, NULL);
            if ((*env)->ExceptionCheck(env)) return;
        }
    }
    /* Distinct stores can wrap the same array (e.g. ObjectArrayList.wrap and
       Arrays.asList). Send only the shared identities, never the whole array. */
    unsigned pairs = 0;
    for (uint32_t k = 0; k < s->tail; k++) {
        Node *n = node(s, s->queue[k]);
        if (!(n->flags & BACKING)) continue;
        jobject first = NULL;
        for (uint32_t j = n->first; j; j = edge(s, j)->next) {
            Node *parent = node(s, edge(s, j)->parent);
            if (!(parent->flags & STORAGE)) continue;
            jobject storage = objects[parent->slot];
            if (!storage) continue;
            if (!first) first = storage;
            else if (!(*env)->IsSameObject(env, first, storage)) {
                if (++pairs > MAX_COLLECTION_LOCATIONS) {
                    s->collections_incomplete = 1;
                    return;
                }
                (*env)->CallVoidMethod(env, batch, share, first, storage);
                if ((*env)->ExceptionCheck(env)) return;
            }
        }
    }
}

static int compare_location(const void *left, const void *right) {
    const DirectReference *a = left, *b = right;
    if (a->owner != b->owner) return a->owner < b->owner ? -1 : 1;
    return (a->index > b->index) - (a->index < b->index);
}

/* The last edge into an array may be the one that proves it is a backing store.
   This filter never depends on BFS reachability, candidate limits or clear success. */
static void select_direct(Scan *s, jlong *tags, jint *count) {
    if (!s->direct_count || s->references_incomplete) return;
    /* Resolve late ownership before charging either result budget or sorting. */
    uint32_t pending = 0;
    for (uint32_t i = 0; i < s->direct_count; i++) {
        DirectReference r = s->direct[i];
        if (skip_wrapper(s, r.owner, r.target ? 1 : (uint32_t)r.index)) continue;
        if (!r.target || pending == MAX_DIRECT_REFERENCES) { s->references_incomplete = 1; return; }
        s->direct[pending++] = r;
    }
    s->direct_count = pending;
    qsort(s->direct, s->direct_count, sizeof(DirectReference), compare_location);
    uint32_t kept = 0, last_owner = 0;
    for (uint32_t i = 0; i < s->direct_count; i++) {
        DirectReference r = s->direct[i];
        Node *owner = node(s, r.owner);
        if (owner->flags & (STORAGE | LINK | BACKING)) { s->skipped_collection++; continue; }
        if (r.index >= 0 && (owner->flags & ORDERED)) { s->skipped_index++; continue; }
        if (r.owner != last_owner) {
            if (s->owners == MAX_REFERENCE_OWNERS ||
                !select_object(s, r.owner, tags, count, MAX_COLLECTION_RESULTS + MAX_REFERENCE_OWNERS)) {
                s->references_incomplete = 1;
                return;
            }
            last_owner = r.owner;
            s->owners++;
        } else if (s->direct[kept - 1].index == r.index) {
            if (s->direct[kept - 1].target != r.target) {
                s->references_incomplete = 1; /* ambiguous location */
                return;
            }
            continue;
        }
        s->direct[kept++] = r;
    }
    s->direct_count = kept;
    if (!kept) return;
    for (uint32_t k = 0; k < s->key_count; k++) {
        uint32_t id = s->key_arrays[k];
        if (!select_object(s, (int32_t)id < 0 ? ~id : id, tags, count,
                           MAX_COLLECTION_RESULTS + MAX_REFERENCE_OWNERS + MAX_KEY_ARRAYS)) {
            s->references_incomplete = 1;
            return;
        }
    }
}

static void deliver_direct(JNIEnv *env, Scan *s, jobject batch, jclass batch_type,
                           jobject *objects, jobjectArray snapshot) {
    jmethodID reserve = (*env)->GetMethodID(env, batch_type, "reserveReferences", "(I)V");
    if (!reserve) return;
    jmethodID add = (*env)->GetMethodID(env, batch_type, "addReference",
        "(Ljava/lang/Object;Ljava/lang/reflect/Field;ILjava/lang/Object;Z)V");
    if (!add) return;
    (*env)->CallVoidMethod(env, batch, reserve, (jint)s->direct_count);
    if ((*env)->ExceptionCheck(env)) return;
    /* Small unbound cache scoped to this JNI frame. Only exact class/slot
       matches can reuse a Field, even when subclasses hide inherited fields. */
    struct { uint32_t type; jint index; jobject field; } cache[64] = {0};
    uint32_t validated = 0;
    for (uint32_t i = 0; i < s->direct_count; i++) {
        DirectReference *r = &s->direct[i];
        Node *n = node(s, r->owner);
        jobject owner = objects[n->slot];
        if (!owner) { s->unresolved++; continue; }
        if (r->index >= 0 && validated != r->owner) {
            jclass type = (*env)->GetObjectClass(env, owner);
            jlong tag = 0;
            if (!type || (*s->ti)->GetTag(s->ti, type, &tag) || (uint32_t)tag != r->owner_class) {
                (*env)->ExceptionClear(env);
                if (type) (*env)->DeleteLocalRef(env, type);
                s->unresolved++;
                continue;
            }
            (*env)->DeleteLocalRef(env, type);
            validated = r->owner;
        }
        jint index = -1;
        jobject field = NULL;
        if (n->flags & ARRAY) index = r->index;
        else {
            uint32_t type = r->index < 0 ? r->owner : r->owner_class;
            unsigned slot = (type + (uint32_t)r->index) & 63;
            if (cache[slot].type != type || cache[slot].index != r->index) {
                if ((*env)->PushLocalFrame(env, 2 * TYPE_LIMIT + 8) < 0) return;
                field = resolve_field(env, s->ti, owner, r->index);
                field = (*env)->PopLocalFrame(env, field);
                if (cache[slot].field) (*env)->DeleteLocalRef(env, cache[slot].field);
                cache[slot].field = field;
                cache[slot].type = type;
                cache[slot].index = r->index;
            } else field = cache[slot].field;
        }
        if ((*env)->ExceptionCheck(env) || (!field && index < 0)) {
            (*env)->ExceptionClear(env);
            s->unresolved++;
        } else {
            jobject expected = (*env)->GetObjectArrayElement(env, snapshot,
                    s->target_index[r->target - s->target_base]);
            if (expected) (*env)->CallVoidMethod(env, batch, add, owner, field, index, expected,
                    (jboolean)(r->index >= 0 && (n->flags & INDEXED)));
            if (!expected || (*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
                s->unresolved++;
            }
            if (expected) (*env)->DeleteLocalRef(env, expected);
        }
    }
}

JNIEXPORT void JNICALL JNI_METHOD(readReferenceBatch0)(JNIEnv *env, jclass type, jlong handle,
        jobject batch, jlongArray metrics, jobjectArray snapshot) {
    (void)type;
    Scan *s = (Scan *)(intptr_t)handle;
    jvmtiEnv *ti = s->ti;
    uint32_t extra = s->references_incomplete ? 0 :
            (s->direct_count < MAX_REFERENCE_OWNERS ? s->direct_count : MAX_REFERENCE_OWNERS);
    uint32_t capacity = MAX_COLLECTION_RESULTS + extra + s->key_count;
    jlong *tags = calloc(capacity, sizeof(jlong));
    jobject *objects = calloc(capacity + 1, sizeof(jobject));
    jlong *found_tags = NULL;
    jobject *found = NULL;
    jint count = 0, actual = 0;
    if (!tags || !objects) {
        fail(env, "Incomplete JVMTI scan: tag buffer allocation");
        goto done;
    }
    if (!s->collections_incomplete && !select_results(s, tags, &count)) {
        s->collections_incomplete = 1;
        while (count) node(s, (uint32_t)tags[--count])->slot = 0;
    }
    jint collection_count = count;
    select_direct(s, tags, &count);
    if (s->references_incomplete) count = collection_count;
    jclass batch_type = (*env)->GetObjectClass(env, batch);
    if (!batch_type) goto done;
    LARGE_INTEGER before, after, frequency;
    QueryPerformanceFrequency(&frequency);
    QueryPerformanceCounter(&before);
    after = before;
    if (count) {
        if ((*env)->EnsureLocalCapacity(env, count + 128) < 0 ||
            (*ti)->GetObjectsWithTags(ti, count, tags, &actual, &found, &found_tags)) {
            fail(env, "Incomplete JVMTI scan: GetObjectsWithTags failed");
            goto done;
        }
        QueryPerformanceCounter(&after);
        for (jint i = 0; i < actual; i++)
            objects[node(s, (uint32_t)found_tags[i])->slot] = found[i];
        if (collection_count) {
            jmethodID add = (*env)->GetMethodID(env, batch_type, "add",
                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/reflect/Field;I)V");
            jmethodID share = add ? (*env)->GetMethodID(env, batch_type, "share",
                "(Ljava/lang/Object;Ljava/lang/Object;)V") : NULL;
            if (share) deliver(env, s, batch, add, share, objects);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
                s->collections_incomplete = 1;
            }
        }
        if (!s->references_incomplete && s->direct_count) {
            deliver_direct(env, s, batch, batch_type, objects, snapshot);
            if (s->key_count && !(*env)->ExceptionCheck(env)) {
                jmethodID protect = (*env)->GetMethodID(env, batch_type, "protectKeys", "([Ljava/lang/Object;I)V");
                for (uint32_t k = 0; protect && k < s->key_count; k++) {
                    uint32_t id = s->key_arrays[k];
                    int pairs = (int32_t)id < 0;
                    jobject array = objects[node(s, pairs ? ~id : id)->slot];
                    if (array) (*env)->CallVoidMethod(env, batch, protect, array, pairs ? 2 : 1);
                    if ((*env)->ExceptionCheck(env)) break;
                }
            }
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
                s->references_incomplete = 1;
            }
        }
    }
    jlong data[] = {s->micros, s->bytes + capacity * sizeof(jlong) +
        (capacity + 1) * sizeof(jobject) + actual * (sizeof(jobject) + sizeof(jlong)),
        s->count + s->markers, s->edge_count + s->holder_count, s->duplicates, s->calls,
        s->collections_incomplete, s->references_incomplete, s->discovered, s->owners,
        s->skipped_collection, s->unresolved, s->skipped_index, s->skipped_internal,
        (after.QuadPart - before.QuadPart) * 1000000 / frequency.QuadPart,
        s->sources ? s->sources->instances : 0, s->sources ? s->sources->statics : 0,
        s->sources ? s->sources->arrays : 0, s->sources ? s->sources->atomics : 0};
    if ((*env)->GetArrayLength(env, metrics) < (jsize)(sizeof(data)/sizeof(data[0]))) {
        fail(env, "Incompatible reference scan metrics");
        goto done;
    }
    (*env)->SetLongArrayRegion(env, metrics, 0, sizeof(data)/sizeof(data[0]), data);
done:
    if (found) {
        for (jint i = 0; i < actual; i++) (*env)->DeleteLocalRef(env, found[i]);
        (*ti)->Deallocate(ti, (unsigned char *)found);
    }
    if (found_tags) (*ti)->Deallocate(ti, (unsigned char *)found_tags);
    free(objects);
    free(tags);
}

JNIEXPORT void JNICALL JNI_METHOD(closeReferenceScan0)(JNIEnv *env, jclass type, jlong handle) {
    (void)env; (void)type;
    release_scan((Scan *)(intptr_t)handle);
}

