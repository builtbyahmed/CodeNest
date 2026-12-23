#!/bin/bash
# codenest - manage CodeNest projects (installed by the CodeNest app at every
# start; edits here are overwritten).
#
# Projects:  /sdcard/CodeNest/projects/<name>           (phone storage, shared by both agents)
#            /sdcard/CodeNest/<agent>/projects/<name>   (older per-agent projects)
# Root:      /root/.codenest/root/<group>/<name>         (whole project in app storage)
# Shadow:    /root/.codenest/shadow/<group>/<name>/<dir> (heavy folders of phone projects)
# <group> is "projects" for shared projects, or the agent of an older project.
# In this script AGENT holds the group.
#
# CodeNest's proot links a project kept in root, and the heavy folders of phone
# projects, at their usual paths on the fly; nothing has to be restarted for that.

set -u
VERSION=2
G=/sdcard/CodeNest
PRIV=/root/.codenest
SHADOW=$PRIV/shadow
ROOTP=$PRIV/root
HEAVY=(node_modules .venv venv target .gradle .next .nuxt)
AGENTS=(projects claude antigravity) # project groups
NOTE=CodeNest-links.md
IN_ROOT_NOTE=CodeNest-in-root.md
BACKUP_NAME=CodeNest-backup.tar.gz

log()  { [ "${QUIET:-0}" = 1 ] || echo "$@"; }
info() { log "⚙️  $*"; }
ok()   { log "✅ $*"; }
warn() { echo "⚠️  $*" >&2; }
die()  { echo "🛑 $*" >&2; exit 1; }

usage() {
  cat <<'EOF'
codenest - CodeNest projects on an Android phone

  codenest status [project]          where the project is, linked folders, sizes
  codenest list                      all projects and their location
  codenest new <name> [--root]      create a project in CodeNest/projects
                                     (--root: keep it all in app storage)
  codenest move root [project]       keep the whole project in app storage ("root")
  codenest move phone [project]      bring it back to the phone's storage
  codenest notes [project|--all]     rewrite CodeNest-links.md (+ requirements.txt from a venv)
  codenest backup [project]          pack the app-storage part into one .tar.gz on the phone
  codenest restore [project]         unpack that backup again (e.g. after reinstalling)
  codenest export [project] [--no-backup]
                                     code + recipe as a .tar.gz in /sdcard/CodeNest/exports
  codenest relink                    restart the editor (re-reads all links)
  codenest help

[project] is a name ("my site"), "<group>/<name>" (group: projects, claude,
antigravity), or omitted inside a project folder. Names can use any letters,
spaces and symbols that a folder name can, except / \ : * ? " < > |

Phone storage: no symlinks, no executable files (run "bash x.sh"), case-insensitive
names. node_modules, .venv, venv, target, .gradle, .next, .nuxt are stored in app
storage automatically. A project that needs full Linux behaviour: codenest move root.
EOF
}

# ---- project helpers -------------------------------------------------------

is_agent() { [ "$1" = projects ] || [ "$1" = claude ] || [ "$1" = antigravity ]; }
group_dir() { if [ "$1" = projects ]; then echo "$G/projects"; else echo "$G/$1/projects"; fi; }
in_root()  { [ -d "$ROOTP/$1/$2" ]; }
location() { if in_root "$1" "$2"; then echo root; else echo phone; fi; }

# Sets AGENT and NAME from "$1" (name, agent/name, or empty = current folder).
resolve() {
  local arg="${1:-}" rel a n matches=()
  if [ -z "$arg" ]; then
    case "$PWD/" in
      "$G"/projects/*/*)
        rel="${PWD#"$G"/projects/}"; AGENT=projects; NAME="${rel%%/*}"
        [ -n "$NAME" ] && return 0 ;;
      "$G"/*/projects/*/*)
        rel="${PWD#"$G"/}"; AGENT="${rel%%/*}"; rel="${rel#*/projects/}"; NAME="${rel%%/*}"
        is_agent "$AGENT" && [ -n "$NAME" ] && return 0 ;;
    esac
    die "not inside a project; give its name (codenest list)"
  fi
  if [[ "$arg" == */* ]]; then
    AGENT="${arg%%/*}"; NAME="${arg#*/}"
    is_agent "$AGENT" || die "unknown group '$AGENT' (projects, claude or antigravity)"
    [ -d "$(group_dir "$AGENT")/$NAME" ] || in_root "$AGENT" "$NAME" || die "no project $AGENT/$NAME"
    return 0
  fi
  for a in "${AGENTS[@]}"; do
    { [ -d "$(group_dir "$a")/$arg" ] || in_root "$a" "$arg"; } && matches+=("$a")
  done
  [ ${#matches[@]} -eq 0 ] && die "no project named '$arg' (codenest list)"
  [ ${#matches[@]} -gt 1 ] && die "'$arg' exists in more than one group; use projects/$arg, claude/$arg or antigravity/$arg"
  AGENT="${matches[0]}"; NAME="$arg"
}

project_path() { echo "$(group_dir "$AGENT")/$NAME"; }
human() { du -sh "$1" 2>/dev/null | cut -f1; }

# Any folder name the phone's storage accepts: any letters (Arabic too),
# digits, spaces and symbols, except / \ : * ? " < > | and control characters.
check_name() {
  local n="$1"
  [ -n "$n" ] || die "the project needs a name"
  [[ "$n" == .* ]] && die "a project name cannot start with '.' (that would hide it)"
  [[ "$n" =~ [/\\:*?\"\<\>|] ]] && die "a project name cannot contain / \\ : * ? \" < > |"
  [ "$(printf %s "$n" | LC_ALL=C tr -d '\001-\037\177')" = "$n" ] || die "a project name cannot contain control characters"
  [[ "$n" =~ ^[[:space:]]|[[:space:]]$ ]] && die "a project name cannot start or end with a space"
  [ "$(printf %s "$n" | wc -c)" -le 200 ] || die "the project name is too long"
}

request_restart() {
  mkdir -p "$PRIV/requests"
  date +%s > "$PRIV/requests/restart"
  ok "the editor restarts in a few seconds (open terminals and agent chats reconnect)"
}

# Writes requirements.txt from a venv when the project has no Python recipe.
freeze_python() {
  local dir="$1" v
  for v in .venv venv; do
    [ -x "$dir/$v/bin/python" ] || continue
    if [ ! -e "$dir/requirements.txt" ] && [ ! -e "$dir/pyproject.toml" ] \
       && [ ! -e "$dir/Pipfile" ] && [ ! -e "$dir/setup.py" ]; then
      if "$dir/$v/bin/python" -m pip freeze --exclude-editable > "$dir/requirements.txt.tmp" 2>/dev/null \
         && [ -s "$dir/requirements.txt.tmp" ]; then
        mv "$dir/requirements.txt.tmp" "$dir/requirements.txt"
        info "$NAME: wrote requirements.txt from $v"
      else
        rm -f "$dir/requirements.txt.tmp"
      fi
    fi
    return 0
  done
}

recipe() { # $1 = project dir, $2 = heavy folder
  local d="$1"
  case "$2" in
    node_modules)
      if   [ -e "$d/pnpm-lock.yaml" ]; then echo "pnpm install"
      elif [ -e "$d/yarn.lock" ]; then echo "yarn install"
      elif [ -e "$d/package-lock.json" ]; then echo "npm ci"
      else echo "npm install"; fi ;;
    .venv|venv)
      if   [ -e "$d/uv.lock" ]; then echo "uv sync"
      elif [ -e "$d/poetry.lock" ]; then echo "poetry install"
      elif [ -e "$d/requirements.txt" ]; then echo "python3 -m venv $2 && $2/bin/pip install -r requirements.txt"
      elif [ -e "$d/pyproject.toml" ]; then echo "python3 -m venv $2 && $2/bin/pip install -e ."
      else echo "python3 -m venv $2  (no requirements.txt yet: run codenest notes)"; fi ;;
    target)
      if [ -e "$d/Cargo.toml" ]; then echo "cargo build"
      elif [ -e "$d/pom.xml" ]; then echo "mvn package"
      else echo "rebuild the project"; fi ;;
    .gradle) echo "bash gradlew build" ;;
    .next|.nuxt) echo "npm run build" ;;
  esac
}

write_note() { # AGENT NAME set
  local dir n size lines="" any=0 where
  dir="$(project_path)"
  if in_root "$AGENT" "$NAME"; then
    where="root (app storage): the whole project"
  else
    where="phone storage; the folders below are in app storage"
  fi
  freeze_python "$dir"
  for n in "${HEAVY[@]}"; do
    if in_root "$AGENT" "$NAME"; then
      [ -d "$dir/$n" ] || continue
    else
      [ -d "$SHADOW/$AGENT/$NAME/$n" ] && [ -n "$(ls -A "$SHADOW/$AGENT/$NAME/$n" 2>/dev/null)" ] || continue
    fi
    any=1
    size="$(human "$dir/$n")"
    lines+="| \`$n\` | ${size:-?} | \`$(recipe "$dir" "$n")\` |"$'\n'
  done
  {
    echo "# CodeNest links - $NAME"
    echo
    echo "Written by \`codenest notes\` on $(date '+%Y-%m-%d %H:%M'). Safe to delete; it is rewritten."
    echo
    echo "- Path inside CodeNest: \`$(project_path)\`"
    echo "- Stored in: $where"
    echo
    if [ $any = 1 ]; then
      echo "These folders are stored in CodeNest's app storage, not in the phone's"
      echo "storage. They are lost if the app is uninstalled without keeping its data."
      echo "Recreate them with the command shown (or \`codenest restore\` from a backup):"
      echo
      echo "| Folder | Size | Recreate with |"
      echo "|---|---|---|"
      printf '%s' "$lines"
    else
      echo "No dependency/build folders yet."
    fi
    echo
    if [ -e "$dir/$BACKUP_NAME" ]; then
      echo "Backup: \`$BACKUP_NAME\` ($(human "$dir/$BACKUP_NAME"), $(date -r "$dir/$BACKUP_NAME" '+%Y-%m-%d %H:%M')): \`codenest restore\`."
    else
      echo "No backup yet: \`codenest backup\` packs these folders into one file here."
    fi
    echo
  } > "$dir/$NOTE.tmp" && mv -f "$dir/$NOTE.tmp" "$dir/$NOTE"
}

all_projects() { # prints group/name for every project (phone or root), one per line
  local a p
  for a in "${AGENTS[@]}"; do
    for p in "$(group_dir "$a")"/*/; do
      [ -d "$p" ] || continue
      p="${p%/}"; p="${p##*/}"
      [[ "$p" == .* ]] && continue
      echo "$a/$p"
    done
    for p in "$ROOTP/$a"/*/; do
      [ -d "$p" ] || continue
      p="${p%/}"; echo "$a/${p##*/}"
    done
  done | sort -u
}

# Sum of the sizes of regular files, and their count, under $1 except heavy folders.
fingerprint() {
  local prune=() n
  for n in "${HEAVY[@]}"; do prune+=(-name "$n" -o); done
  find "$1" \( "${prune[@]}" -false \) -prune -o -type f ! -name "$NOTE" ! -name "$IN_ROOT_NOTE" -printf '%s\n' 2>/dev/null \
    | awk '{s+=$1; c++} END {printf "%d files, %d bytes", c, s}'
}

copy_code() { # src dst : copies everything but the heavy folders
  local src="$1" dst="$2" n excl=()
  for n in "${HEAVY[@]}"; do excl+=(--exclude="./$n"); done
  mkdir -p "$dst"
  (cd "$src" && tar -cf - "${excl[@]}" --exclude="./$IN_ROOT_NOTE" .) | (cd "$dst" && tar -xf - --no-same-owner --no-same-permissions)
}

wait_cache() { sleep 3; } # proot caches "is it in root?" for 2 s

# ---- commands --------------------------------------------------------------

cmd_list() {
  local item a n
  while IFS= read -r item; do
    [ -n "$item" ] || continue
    a="${item%%/*}"; n="${item#*/}"
    if in_root "$a" "$n"; then echo "⚡ root   $item"; else echo "📱 phone  $item"; fi
  done < <(all_projects)
}

cmd_status() {
  resolve "${1:-}"
  local dir n s
  dir="$(project_path)"
  echo "Project:   $AGENT/$NAME"
  echo "Path:      $dir"
  if in_root "$AGENT" "$NAME"; then
    echo "Location:  ⚡ root (app storage) - full Linux behaviour"
    echo "Size:      $(human "$ROOTP/$AGENT/$NAME")"
  else
    echo "Location:  📱 phone storage (visible in the Files app)"
    for n in "${HEAVY[@]}"; do
      s="$SHADOW/$AGENT/$NAME/$n"
      [ -d "$s" ] && [ -n "$(ls -A "$s" 2>/dev/null)" ] && echo "Linked:    $n -> app storage ($(human "$s"))"
    done
  fi
  [ -e "$dir/$BACKUP_NAME" ] && echo "Backup:    $BACKUP_NAME ($(human "$dir/$BACKUP_NAME"))"
  QUIET=1 write_note
}

cmd_notes() {
  local item
  if [ "${1:-}" = "--all" ]; then
    while IFS= read -r item; do
      [ -n "$item" ] || continue
      AGENT="${item%%/*}"; NAME="${item#*/}"
      write_note || warn "notes failed for $item"
    done < <(all_projects)
    ok "notes written for all projects"
  else
    resolve "${1:-}"; write_note; ok "wrote $(project_path)/$NOTE"
  fi
}

cmd_new() {
  local name="" agent=projects root=0
  while [ $# -gt 0 ]; do
    case "$1" in
      --agent) agent="${2:-}"; shift ;;
      --root) root=1 ;;
      -*) die "unknown option $1" ;;
      *) name="$1" ;;
    esac
    shift
  done
  [ -n "$name" ] || die "usage: codenest new <name> [--root]"
  check_name "$name"; is_agent "$agent" || die "--agent must be projects, claude or antigravity"
  AGENT="$agent"; NAME="$name"
  [ -e "$(project_path)" ] && [ -n "$(ls -A "$(project_path)" 2>/dev/null)" ] && die "a project named '$name' already exists"
  in_root "$agent" "$name" && die "a project named '$name' already exists (in root)"
  mkdir -p "$(project_path)" || die "cannot create the project folder"
  if [ $root = 1 ]; then
    write_in_root_note
    mkdir -p "$ROOTP/$agent/$name"
    wait_cache
    ok "created $agent/$name in ⚡ root: $(project_path)"
  else
    ok "created $agent/$name in 📱 phone storage: $(project_path)"
  fi
  write_note
}

write_in_root_note() {
  cat > "$(project_path)/$IN_ROOT_NOTE" <<EOF
# $NAME is kept in root

This project is stored in CodeNest's private storage ("root"), not here. Inside
CodeNest (editor, terminal, Claude, Antigravity) it is still at:

    $(project_path)

- Copy the code here or to a PC:  codenest export "$NAME"
- Bring the project back here:    codenest move phone "$NAME"
- Back it up before uninstalling: codenest backup "$NAME"
EOF
}

cmd_move() {
  local to="${1:-}"; shift || true
  case "$to" in root|phone) ;; *) die "usage: codenest move root|phone [project]" ;; esac
  resolve "${1:-}"
  local dir before after n stage
  dir="$(project_path)"
  case "$PWD/" in "$dir"/*) cd "$G" || exit 1 ;; esac

  if [ "$to" = root ]; then
    in_root "$AGENT" "$NAME" && die "$AGENT/$NAME is already in root"
    stage="$PRIV/.incoming/$AGENT/$NAME"
    rm -rf "$stage"; mkdir -p "$stage"
    info "copying the code of $AGENT/$NAME into app storage..."
    before="$(fingerprint "$dir")"
    copy_code "$dir" "$stage" || die "copy failed; nothing was changed"
    after="$(fingerprint "$stage")"
    [ "$before" = "$after" ] || { rm -rf "$stage"; die "copy check failed ($before vs $after); nothing was changed"; }
    for n in "${HEAVY[@]}"; do
      if [ -d "$SHADOW/$AGENT/$NAME/$n" ]; then
        mv "$SHADOW/$AGENT/$NAME/$n" "$stage/$n" || die "could not move $n; the phone copy is untouched"
      fi
    done
    rmdir "$SHADOW/$AGENT/$NAME" 2>/dev/null
    info "verified ($after); removing the phone copy..."
    (cd "$dir" && find . -mindepth 1 -maxdepth 1 ! -name "$NOTE" -exec rm -rf {} + )
    write_in_root_note
    rm -f "$dir/$NOTE"
    mkdir -p "$ROOTP/$AGENT"
    mv "$stage" "$ROOTP/$AGENT/$NAME" || die "final step failed: the project is in $stage"
    rmdir -p "$PRIV/.incoming/$AGENT" 2>/dev/null
    wait_cache
    ok "$AGENT/$NAME is now in ⚡ root, same path: $dir"
  else
    in_root "$AGENT" "$NAME" || die "$AGENT/$NAME is already in the phone's storage"
    local src="$PRIV/.outgoing/$AGENT/$NAME" bad
    # Phone storage limits: refuse what would break.
    bad="$(cd "$ROOTP/$AGENT/$NAME" && find . \( -name node_modules -o -name .venv -o -name venv -o -name target -o -name .gradle -o -name .next -o -name .nuxt \) -prune -o -type l -print | head -5)"
    [ -n "$bad" ] && [ "${FORCE:-0}" != 1 ] && die "the project has symlinks, which phone storage cannot hold:
$bad
(keep it in root, or run with FORCE=1 to copy the files they point to)"
    bad="$(cd "$ROOTP/$AGENT/$NAME" && find . \( -name node_modules -o -name .venv -o -name venv \) -prune -o -print | awk '{print tolower($0)}' | sort | uniq -d | head -5)"
    [ -n "$bad" ] && die "names that differ only by case cannot live in phone storage:
$bad"
    mkdir -p "$PRIV/.outgoing/$AGENT"
    mv "$ROOTP/$AGENT/$NAME" "$src" || die "could not start the move"
    wait_cache
    info "copying $AGENT/$NAME into the phone's storage..."
    before="$(fingerprint "$src")"
    rm -f "$dir/$IN_ROOT_NOTE"
    if [ "${FORCE:-0}" = 1 ]; then
      (cd "$src" && tar -chf - $(printf -- '--exclude=./%s ' "${HEAVY[@]}") .) | (cd "$dir" && tar -xf - --no-same-owner --no-same-permissions)
    else
      copy_code "$src" "$dir"
    fi
    after="$(fingerprint "$dir")"
    if [ "$before" != "$after" ] && [ "${FORCE:-0}" != 1 ]; then
      mv "$src" "$ROOTP/$AGENT/$NAME"; write_in_root_note
      die "copy check failed ($before vs $after); the project stays in root"
    fi
    for n in "${HEAVY[@]}"; do
      if [ -d "$src/$n" ]; then
        mkdir -p "$SHADOW/$AGENT/$NAME"; rm -rf "$SHADOW/$AGENT/$NAME/$n"
        mv "$src/$n" "$SHADOW/$AGENT/$NAME/$n"
        mkdir -p "$dir/$n"
      fi
    done
    rm -rf "$src"; rmdir -p "$PRIV/.outgoing/$AGENT" 2>/dev/null
    ok "$AGENT/$NAME is now in 📱 phone storage, same path: $dir"
  fi
  write_note
  echo "Open terminals and agents follow the move by themselves; if one still shows"
  echo "the old files, run: codenest relink   (restarts the editor)"
}

cmd_backup() {
  resolve "${1:-}"
  local dir out n list=()
  dir="$(project_path)"
  if in_root "$AGENT" "$NAME"; then
    mkdir -p "$G/backups/$AGENT"
    out="$G/backups/$AGENT/$NAME.tar.gz"
    info "packing the whole project (it is in root) into $out ..."
    tar -czf "$out.tmp" -C "$ROOTP/$AGENT" "$NAME" || { rm -f "$out.tmp"; die "backup failed"; }
  else
    out="$dir/$BACKUP_NAME"
    for n in "${HEAVY[@]}"; do
      [ -n "$(ls -A "$SHADOW/$AGENT/$NAME/$n" 2>/dev/null)" ] && list+=("$n")
    done
    [ ${#list[@]} -eq 0 ] && die "nothing to back up: no linked folders"
    info "packing ${list[*]} into $out ..."
    tar -czf "$out.tmp" -C "$SHADOW/$AGENT/$NAME" "${list[@]}" || { rm -f "$out.tmp"; die "backup failed"; }
  fi
  mv -f "$out.tmp" "$out"
  ok "backup: $out ($(human "$out"))"
  in_root "$AGENT" "$NAME" || write_note
}

cmd_restore() {
  resolve "${1:-}"
  local dir in
  dir="$(project_path)"
  if in_root "$AGENT" "$NAME"; then
    die "$AGENT/$NAME is in root; its backup is $G/backups/$AGENT/$NAME.tar.gz (unpack with: tar -xzf <file> -C $ROOTP/$AGENT)"
  fi
  in="$dir/$BACKUP_NAME"
  if [ ! -e "$in" ] && [ -e "$G/backups/$AGENT/$NAME.tar.gz" ]; then
    mkdir -p "$ROOTP/$AGENT"
    info "restoring the whole project into root from $G/backups/$AGENT/$NAME.tar.gz ..."
    tar -xzf "$G/backups/$AGENT/$NAME.tar.gz" -C "$ROOTP/$AGENT" || die "restore failed"
    write_in_root_note; wait_cache
    ok "restored $AGENT/$NAME in ⚡ root"
    return
  fi
  [ -e "$in" ] || die "no backup found ($in)"
  mkdir -p "$SHADOW/$AGENT/$NAME"
  info "unpacking $in ..."
  tar -xzf "$in" -C "$SHADOW/$AGENT/$NAME" || die "restore failed"
  ok "restored the linked folders of $AGENT/$NAME"
  write_note
}

cmd_export() {
  local arg="" backup=1
  while [ $# -gt 0 ]; do
    case "$1" in --no-backup) backup=0 ;; *) arg="$1" ;; esac
    shift
  done
  resolve "$arg"
  local dir out n excl=()
  dir="$(project_path)"
  write_note
  [ $backup = 1 ] && { cmd_backup "$AGENT/$NAME" || warn "backup skipped"; }
  mkdir -p "$G/exports"
  out="$G/exports/$NAME-$(date +%Y%m%d-%H%M).tar.gz"
  for n in "${HEAVY[@]}"; do excl+=(--exclude="./$n"); done
  info "exporting the code (without the folders listed in $NOTE) ..."
  (cd "$dir" && tar -czf "$out" "${excl[@]}" --exclude="./$BACKUP_NAME" --exclude="./$IN_ROOT_NOTE" .) || die "export failed"
  ok "export: $out ($(human "$out"))"
  echo "On a PC: tar -xzf $(basename "$out")  then run the commands in $NOTE"
}

case "${1:-help}" in
  status)  shift; cmd_status "$@" ;;
  list|ls) cmd_list ;;
  new)     shift; cmd_new "$@" ;;
  move|mv) shift; cmd_move "$@" ;;
  notes)   shift; cmd_notes "$@" ;;
  backup)  shift; cmd_backup "$@" ;;
  restore) shift; cmd_restore "$@" ;;
  export)  shift; cmd_export "$@" ;;
  relink|restart) request_restart ;;
  version) echo "codenest $VERSION" ;;
  help|-h|--help) usage ;;
  *) usage; exit 1 ;;
esac
