#ifndef CODENEST_H
#define CODENEST_H

#include "tracee/tracee.h"

/* Adds the CodeNest bindings @path needs (see codenest.c).  @path is an
 * absolute guest path, before canonicalization.  */
extern void codenest_autobind(Tracee *tracee, const char *path);

#endif /* CODENEST_H */
