#!/bin/bash
# CodeNest git hook dispatcher, installed by the app under every hook name in
# /usr/local/share/codenest/git-hooks (core.hooksPath in /etc/gitconfig).
#
# 1. pre-commit, when the work tree cannot keep the executable bit (phone
#    storage): every staged file that starts with "#!" is marked executable in
#    git (mode 100755), so scripts pushed to GitHub run as ./script on Linux and
#    macOS. Turn it off for a repository with: git config codenest.autoExec false
# 2. Then the repository's own hook (.git/hooks/<name>) runs, as git would have
#    run it without core.hooksPath. On phone storage, where nothing can be
#    executable, it runs through the interpreter named on its "#!" line.
#
# A repository or user setting of core.hooksPath (husky, for example) replaces
# this one, and git then runs those hooks directly.

name=${0##*/}
log() { [ -n "$CODENEST_GIT_DEBUG" ] && echo "⚙️ [codenest git-hook $name]: $*" >&2; }
log "started in $PWD"

common=$(git rev-parse --git-common-dir 2>/dev/null) || exit 0

# Can files in this repository keep the executable bit? (checked once)
exec_bits=
exec_bits_work() {
    if [ -z "$exec_bits" ]; then
        exec_bits=no
        if [ "$(git config --bool core.fileMode)" != false ]; then
            local probe
            if probe=$(mktemp "$common/codenest-probe.XXXXXX" 2>/dev/null); then
                chmod 755 "$probe" 2>/dev/null
                [ -x "$probe" ] && exec_bits=yes
                rm -f "$probe"
            else
                exec_bits=yes
            fi
        fi
        log "executable bits work here: $exec_bits"
    fi
    [ "$exec_bits" = yes ]
}

mark_scripts_executable() {
    local meta path mode blob status marked=0
    while IFS= read -r -d '' meta && IFS= read -r -d '' path; do
        # meta: ":<old mode> <new mode> <old blob> <new blob> <status>"
        set -- $meta
        mode=$2 blob=$4
        [ "$mode" = 100644 ] || continue
        if [ "$(git cat-file blob "$blob" 2>/dev/null | head -c 2)" = '#!' ]; then
            if git update-index --chmod=+x -- "$path"; then
                echo "CodeNest: $path is a script, marked executable in git" >&2
                marked=$((marked + 1))
            else
                echo "CodeNest: could not mark $path executable in git" >&2
            fi
        fi
    done < <(git diff --cached --raw -z --no-renames --no-abbrev --diff-filter=AM)
    log "marked $marked file(s) executable"
}

if [ "$name" = pre-commit ] && [ "$(git config --bool codenest.autoExec)" != false ]; then
    if exec_bits_work; then
        log "this work tree keeps executable bits, nothing to mark"
    else
        mark_scripts_executable
    fi
fi

hook="$common/hooks/$name"
[ -f "$hook" ] || exit 0
if [ -x "$hook" ] && exec_bits_work; then
    log "running $hook"
    exec "$hook" "$@"
fi
if exec_bits_work; then
    # Not executable on a normal disk: git would have ignored it too.
    log "$hook is not executable, ignored"
    exit 0
fi
IFS= read -r first < "$hook"
first=${first%$'\r'}
case $first in
    '#!'*)
        log "running $hook through ${first#\#!}"
        # Split "#!/usr/bin/env bash" into the interpreter and its argument.
        exec ${first#\#!} "$hook" "$@"
        ;;
    *)
        log "running $hook through sh"
        exec sh "$hook" "$@"
        ;;
esac
