/* Isolated JVMTI environment per scan. No JNI handles live in the native graph. */
#include "com_Harbinger_Spore_Core_agents_JVMTIPointerUtil.h"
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
#define EDGE_PAGES 1024
#define MAX_RESULTS 16384
#define MAX_LOCATIONS 65536
#define MAX_TARGETS 262144

enum { STORAGE = 1, LINK = 2, ARRAY = 4, BACKING = 8, SEEN = 16, TARGET = 32, LEAF = 64 };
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
    jvmtiEnv *ti;
    Node *nodes[NODE_PAGES];
    Edge *edges[EDGE_PAGES];
    Holder *holders[EDGE_PAGES];
    uint32_t *queue;
    uint32_t count, edge_count, holder_count, capacity, tail, cursor, current_edge, duplicates, calls;
    jlong bytes, micros;
    int incomplete;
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
        (*vm)->GetEnv(vm, (void **)&ti, JVMTI_VERSION_1_2) != JNI_OK || !ti) return NULL;
    request.can_tag_objects = 1;
    if (!(*ti)->GetPotentialCapabilities(ti, &potential) && potential.can_tag_objects &&
        !(*ti)->AddCapabilities(ti, &request) && !(*ti)->GetCapabilities(ti, &active) &&
        active.can_tag_objects) return ti;
    (*ti)->DisposeEnvironment(ti);
    return NULL;
}

JNIEXPORT jboolean JNICALL JNI_METHOD(canScanHeapReferences0)(JNIEnv *env, jclass type) {
    (void)type;
    jvmtiEnv *ti = open_environment(env);
    if (!ti) return JNI_FALSE;
    (*ti)->DisposeEnvironment(ti);
    return JNI_TRUE;
}

static void release_scan(Scan *s) {
    if (!s) return;
    if (s->ti) (*s->ti)->DisposeEnvironment(s->ti);
    for (unsigned i = 0; i < NODE_PAGES && s->nodes[i]; i++) free(s->nodes[i]);
    for (unsigned i = 0; i < EDGE_PAGES && s->edges[i]; i++) free(s->edges[i]);
    for (unsigned i = 0; i < EDGE_PAGES && s->holders[i]; i++) free(s->holders[i]);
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
    uint32_t id = (uint32_t)*tag;
    if (id) return id;
    id = ++s->count;
    unsigned page = id >> PAGE_BITS;
    if (page >= NODE_PAGES) return 0;
    if (!s->nodes[page]) {
        s->nodes[page] = calloc(PAGE_SIZE_ITEMS, sizeof(Node));
        if (!s->nodes[page]) return 0;
        s->bytes += PAGE_SIZE_ITEMS * sizeof(Node);
    }
    *tag |= id;
    node(s, id)->flags = flags;
    return id;
}

/* Keep all holders of containers, but only structural links on the way to a member.
   Continue through arbitrary business objects, even when the edge itself can be discarded. */
static jint JNICALL record_reference(jvmtiHeapReferenceKind kind,
        const jvmtiHeapReferenceInfo *info, jlong class_tag, jlong parent_class_tag,
        jlong size, jlong *tag, jlong *parent_tag, jint length, void *context) {
    (void)size; (void)length;
    if (TYPE(class_tag) == LEAF && !*tag) return 0;
    if (!parent_tag || !info || (kind != JVMTI_HEAP_REFERENCE_FIELD &&
        kind != JVMTI_HEAP_REFERENCE_STATIC_FIELD &&
        kind != JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT)) return JVMTI_VISIT_OBJECTS;
    Scan *s = context;
    unsigned child = TYPE(class_tag), parent = TYPE(parent_class_tag);
    if (child == LEAF) child = 0; /* explicitly tagged scalar target */
    if (kind == JVMTI_HEAP_REFERENCE_STATIC_FIELD) parent = 0;
    if (!(child & STORAGE)) {
        if (!parent || (!child && (!*tag || !(node(s, (uint32_t)*tag)->flags & TARGET))))
            return JVMTI_VISIT_OBJECTS;
    }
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
        h->index = kind == JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT ? info->array.index :
            kind == JVMTI_HEAP_REFERENCE_STATIC_FIELD ? ~info->field.index : info->field.index;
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
        if ((child & ARRAY) && (parent & (STORAGE | LINK))) dest->flags |= BACKING;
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

/* Type metadata only. No static field enumeration, class-name heuristics or Java callbacks. */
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
    const char *types[] = {"java/util/Collection", "java/util/Map", "[Ljava/lang/Object;",
        "java/util/Map$Entry", "java/util/LinkedList$Node",
        "java/util/concurrent/ConcurrentLinkedQueue$Node",
        "java/util/concurrent/ConcurrentLinkedDeque$Node", "java/util/concurrent/LinkedBlockingQueue$Node"};
    jclass classes[sizeof(types)/sizeof(types[0])];
    for (unsigned i = 0; i < sizeof(types)/sizeof(types[0]); i++) {
        classes[i] = (*env)->FindClass(env, types[i]);
        if (!classes[i]) return 0;
    }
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
        if (category) {
            jlong tag = (jlong)category << 32;
            if (!identify(s, &tag, category << 8) || (*ti)->SetTag(ti, c, tag)) ok = 0;
        }
        (*env)->DeleteLocalRef(env, c);
        if (!ok) break;
    }
    (*ti)->Deallocate(ti, (unsigned char *)loaded);
    return ok;
}

JNIEXPORT jlong JNICALL JNI_METHOD(beginReferenceScan0)(JNIEnv *env, jclass type, jobjectArray targets) {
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
    if (!prepare_types(env, s)) goto failed;
    for (jint i = 0; i < length; i++) {
        jobject obj = (*env)->GetObjectArrayElement(env, targets, i);
        jlong tag = 0;
        if (!obj || (*ti)->GetTag(ti, obj, &tag)) goto failed;
        if (!tag) {
            uint32_t id = identify(s, &tag, TARGET);
            if (!id || (*ti)->SetTag(ti, obj, tag)) goto failed;
            if (!enqueue(s, id)) goto failed;
        } else if (!(node(s, (uint32_t)tag)->flags & TARGET)) goto failed;
        (*env)->DeleteLocalRef(env, obj);
    }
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
            fail(env, "Incomplete JVMTI scan: analysis queue allocation failed");
            return JNI_FALSE;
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

static jobject resolve_field(JNIEnv *env, jvmtiEnv *ti, jobject owner, jint index) {
    jboolean stat = index < 0;
    if (stat) index = ~index;
    jclass lineage[TYPE_LIMIT];
    Interfaces seen = {0};
    int depth = 0;
    jclass c = stat ? (jclass)owner : (*env)->GetObjectClass(env, owner);
    while (c) {
        if (depth == TYPE_LIMIT || !count_interfaces(env, ti, c, &seen)) return NULL;
        lineage[depth++] = c;
        c = (*env)->GetSuperclass(env, c);
    }
    index -= seen.fields;
    while (depth && index >= 0) {
        c = lineage[--depth];
        jint count;
        jfieldID *fields;
        if ((*ti)->GetClassFields(ti, c, &count, &fields)) return NULL;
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

static int select_object(Scan *s, uint32_t id, jlong *tags, jint *count) {
    Node *n = node(s, id);
    if (n->slot) return 1;
    if (*count >= MAX_RESULTS) return 0;
    tags[*count] = ((jlong)(n->flags >> 8) << 32) | id;
    n->slot = ++*count;
    return 1;
}

static int select_results(Scan *s, jlong *tags, jint *count) {
    unsigned locations = 0;
    for (uint32_t k = 0; k < s->tail; k++) {
        uint32_t i = s->queue[k];
        Node *n = node(s, i);
        if (!(n->flags & STORAGE)) continue;
        if (!select_object(s, i, tags, count)) return 0;
        for (uint32_t j = n->first; j; j = holder(s, j)->next) {
            uint32_t parent = holder(s, j)->parent;
            if (++locations > MAX_LOCATIONS) return 0;
            if (!(node(s, parent)->flags & (LINK | BACKING)) &&
                !select_object(s, parent, tags, count)) return 0;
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
                if (++pairs > MAX_LOCATIONS) {
                    fail(env, "Incomplete JVMTI scan: shared array limit");
                    return;
                }
                (*env)->CallVoidMethod(env, batch, share, first, storage);
                if ((*env)->ExceptionCheck(env)) return;
            }
        }
    }
}

JNIEXPORT void JNICALL JNI_METHOD(readReferenceBatch0)(JNIEnv *env, jclass type, jlong handle,
        jobject batch, jlongArray metrics) {
    (void)type;
    Scan *s = (Scan *)(intptr_t)handle;
    jvmtiEnv *ti = s->ti;
    jlong *tags = calloc(MAX_RESULTS, sizeof(jlong));
    jobject *objects = calloc(MAX_RESULTS + 1, sizeof(jobject));
    jlong *found_tags = NULL;
    jobject *found = NULL;
    jint count = 0, actual = 0;
    if (!tags || !objects || !select_results(s, tags, &count)) {
        fail(env, "Incomplete JVMTI scan: result, location or memory limit");
        goto done;
    }
    jclass batch_type = (*env)->GetObjectClass(env, batch);
    jmethodID add = (*env)->GetMethodID(env, batch_type, "add",
        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/reflect/Field;I)V");
    if (!add) goto done;
    jmethodID share = (*env)->GetMethodID(env, batch_type, "share", "(Ljava/lang/Object;Ljava/lang/Object;)V");
    if (!share) goto done;
    if (count) {
        if ((*env)->EnsureLocalCapacity(env, count + 16) < 0) {
            fail(env, "Incomplete JVMTI scan: JNI local reference limit");
            goto done;
        }
        if ((*ti)->GetObjectsWithTags(ti, count, tags, &actual, &found, &found_tags)) {
            fail(env, "Incomplete JVMTI scan: GetObjectsWithTags failed");
            goto done;
        }
        for (jint i = 0; i < actual; i++)
            objects[node(s, (uint32_t)found_tags[i])->slot] = found[i];
        deliver(env, s, batch, add, share, objects);
    }
    jlong data[] = {s->micros, s->bytes + MAX_RESULTS * sizeof(jlong) +
        (MAX_RESULTS + 1) * sizeof(jobject) + actual * (sizeof(jobject) + sizeof(jlong)),
        s->count, s->edge_count + s->holder_count, s->duplicates, s->calls};
    if (!(*env)->ExceptionCheck(env)) (*env)->SetLongArrayRegion(env, metrics, 0, 6, data);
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

