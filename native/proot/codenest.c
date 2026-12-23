/* CodeNest: instant links for projects in the phone's storage.
 *
 * Projects live in /sdcard/CodeNest/projects/<name> (phone storage; older
 * ones in /sdcard/CodeNest/<agent>/projects/<name>),
 * which cannot hold symlinks or executable files.  This hook, called by
 * translate_path() before each guest path is canonicalized, adds proot
 * bindings on the fly, so that no restart is needed:
 *
 *  - Project kept in "root" (app-private storage): when the directory
 *    $CODENEST_ROOT_PROJECTS/<group>/<name> exists (<group> is
 *    "projects", or the agent of an older project), the whole project path
 *    is bound to it.  The project keeps the same path inside Linux.
 *
 *  - Heavy folder of a phone project (node_modules, .venv, ...; the list is
 *    $CODENEST_HEAVY, ':'-separated): bound to
 *    $CODENEST_SHADOW/<group>/<name>/<folder>, created on first use, with an
 *    empty placeholder folder in the phone project so that it is listed.
 *
 * The bindings are normal proot bindings: getcwd(), /proc/self/cwd, etc.
 * report the guest path, and children inherit them.  Each process adds the
 * same bindings by itself (the rule is deterministic), so processes that
 * started before a project was created still agree with the new ones.
 *
 *  - Heavy folder of any other folder of the phone's storage (with
 *    $CODENEST_STORAGE_GUEST=/sdcard and $CODENEST_STORAGE_HOST): bound to
 *    $CODENEST_SHADOW/ext/<path>/<folder>, by the same rules.
 *
 * Everything is driven by environment variables of proot itself (not of the
 * guest).  Without CODENEST_GUEST_ROOT this file does nothing.
 */

#include <string.h>    /* str*(3), */
#include <stdlib.h>    /* getenv(3), realpath(3), */
#include <stdio.h>     /* snprintf(3), */
#include <stdbool.h>   /* bool, */
#include <errno.h>     /* E*, */
#include <limits.h>    /* PATH_MAX, */
#include <time.h>      /* clock_gettime(2), */
#include <sys/stat.h>  /* stat(2), mkdir(2), */
#include <unistd.h>    /* rmdir(2), */

#include "path/binding.h"
#include "path/codenest.h"
#include "tracee/tracee.h"
#include "cli/note.h"

static struct {
	bool loaded;
	bool enabled;
	char guest_root[PATH_MAX];  /* /sdcard/CodeNest */
	char phone_root[PATH_MAX];  /* /storage/emulated/0/CodeNest */
	char shadow[PATH_MAX];      /* .../files/userhome/.codenest/shadow */
	char root_projects[PATH_MAX]; /* .../files/userhome/.codenest/root */
	char heavy[512];            /* node_modules:.venv:... */
	size_t guest_root_length;
	/* Any other folder of the phone's storage (optional): */
	bool storage_enabled;
	char storage_guest[PATH_MAX]; /* /sdcard */
	char storage_host[PATH_MAX];  /* /storage/emulated/0 */
	size_t storage_guest_length;
} config;

static void load_config(void)
{
	const char *guest_root = getenv("CODENEST_GUEST_ROOT");
	const char *phone_root = getenv("CODENEST_PHONE_ROOT");
	const char *shadow = getenv("CODENEST_SHADOW");
	const char *root_projects = getenv("CODENEST_ROOT_PROJECTS");
	const char *heavy = getenv("CODENEST_HEAVY");

	config.loaded = true;
	if (guest_root == NULL || phone_root == NULL || shadow == NULL
	    || root_projects == NULL || heavy == NULL)
		return;

	if (strlen(guest_root) >= PATH_MAX || strlen(heavy) >= sizeof(config.heavy))
		return;

	/* The host sides must be canonical, as the other bindings are.  */
	if (realpath(phone_root, config.phone_root) == NULL
	    || realpath(shadow, config.shadow) == NULL
	    || realpath(root_projects, config.root_projects) == NULL)
		return;

	strcpy(config.guest_root, guest_root);
	strcpy(config.heavy, heavy);
	config.guest_root_length = strlen(config.guest_root);
	config.enabled = true;

	{
		const char *storage_guest = getenv("CODENEST_STORAGE_GUEST");
		const char *storage_host = getenv("CODENEST_STORAGE_HOST");
		if (storage_guest != NULL && storage_host != NULL
		    && strlen(storage_guest) > 1 && strlen(storage_guest) < PATH_MAX
		    && realpath(storage_host, config.storage_host) != NULL) {
			strcpy(config.storage_guest, storage_guest);
			config.storage_guest_length = strlen(storage_guest);
			config.storage_enabled = true;
		}
	}
}

/* Is @name (of @length bytes) one of the ':'-separated heavy folders?  */
static bool is_heavy(const char *name, size_t length)
{
	const char *item = config.heavy;
	while (*item != '\0') {
		const char *end = strchr(item, ':');
		size_t item_length = end != NULL ? (size_t) (end - item) : strlen(item);
		if (item_length == length && strncmp(item, name, length) == 0)
			return true;
		if (end == NULL)
			break;
		item = end + 1;
	}
	return false;
}

static bool is_directory(const char *path)
{
	struct stat statl;
	return stat(path, &statl) == 0 && S_ISDIR(statl.st_mode);
}

/* mkdir -p @path (only below @base, which must already exist).  */
static void make_directories(const char *base, char path[PATH_MAX])
{
	size_t base_length = strlen(base);
	char *cursor;

	for (cursor = path + base_length + 1; *cursor != '\0'; cursor++) {
		if (*cursor != '/')
			continue;
		*cursor = '\0';
		(void) mkdir(path, 0700);
		*cursor = '/';
	}
	(void) mkdir(path, 0700);
}

/* Bind @host to @guest in @tracee unless @guest is already bound exactly.  */
static void ensure_binding(Tracee *tracee, const char *host, const char *guest)
{
	const Binding *binding = get_binding(tracee, GUEST, guest);

	if (binding != NULL && strcmp(binding->guest.path, guest) == 0)
		return;

	if (insort_binding3(tracee, tracee->fs, host, guest) == NULL)
		note(tracee, WARNING, INTERNAL, "codenest: can't bind %s to %s", host, guest);
	else
		VERBOSE(tracee, 1, "codenest: bound %s -> %s", guest, host);
}

/* Removes the bindings of every heavy folder of the project @guest (a project
 * that has just moved to root keeps them in itself).  */
static void drop_heavy_bindings(Tracee *tracee, const char *guest)
{
	char path[PATH_MAX];
	const char *item = config.heavy;

	while (*item != '\0') {
		const char *end = strchr(item, ':');
		int length = end != NULL ? (int) (end - item) : (int) strlen(item);
		int status = snprintf(path, PATH_MAX, "%s/%.*s", guest, length, item);
		if (status > 0 && status < PATH_MAX) {
			Binding *binding = get_binding(tracee, GUEST, path);
			if (binding != NULL && strcmp(binding->guest.path, path) == 0
			    && strncmp(binding->host.path, config.shadow, strlen(config.shadow)) == 0)
				free_binding(tracee, binding);
		}
		if (end == NULL)
			break;
		item = end + 1;
	}
}

/* Lexically simple path: no "//", "/./" or "/../" component.  */
static bool is_simple(const char *path)
{
	return strstr(path, "//") == NULL && strstr(path, "/./") == NULL
		&& strstr(path, "/../") == NULL;
}

/* A short cache of "is this project kept in root?" answers, so that the
 * many lookups of a busy command (npm install...) stat(2) only once.  */
static struct {
	char project[PATH_MAX];
	bool in_root;
	struct timespec when;
} last;

static bool project_in_root(const char *root_path)
{
	struct timespec now;
	clock_gettime(CLOCK_MONOTONIC, &now);

	if (strcmp(last.project, root_path) == 0
	    && now.tv_sec - last.when.tv_sec < 2)
		return last.in_root;

	strcpy(last.project, root_path);
	last.in_root = is_directory(root_path);
	last.when = now;
	return last.in_root;
}

/* Binds the heavy folder @guest to @host (in app storage); @placeholder is
 * the same folder in the phone's storage.  proot refuses mkdir(2) on a
 * binding whose host path is missing, so a folder is bound only once it
 * exists:
 *  - in app storage already: bind it;
 *  - only as an empty folder in the phone's storage (just made by mkdir, or
 *    left by "rm -rf"): move it to app storage;
 *  - not at all, or with files in the phone's storage (e.g. copied from a
 *    PC): leave the phone storage alone.
 * The empty placeholder keeps the folder listed in the Files app; mere
 * lookups ("is there a .venv?") create nothing.  */
static void bind_heavy(Tracee *tracee, const char *guest, char placeholder[PATH_MAX], char host[PATH_MAX])
{
	char *slash;

	if (!is_directory(host)) {
		Binding *binding = get_binding(tracee, GUEST, guest);
		if (binding != NULL && strcmp(binding->guest.path, guest) == 0)
			free_binding(tracee, binding); /* its folder was removed */

		if (!is_directory(placeholder) || rmdir(placeholder) < 0)
			return;
		(void) mkdir(placeholder, 0770);

		slash = strrchr(host, '/');
		*slash = '\0';
		if (!is_directory(host))
			make_directories(config.shadow, host);
		*slash = '/';
		if (mkdir(host, 0700) < 0 && !is_directory(host))
			return;
		VERBOSE(tracee, 1, "codenest: %s moved to app storage", guest);
	} else if (!is_directory(placeholder)) {
		(void) mkdir(placeholder, 0770);
	}

	ensure_binding(tracee, host, guest);
}

/* Outside CodeNest projects a heavy folder is linked only where it belongs to
 * a project of its kind (an empty "target" folder in Documents stays put):
 * node_modules, .next, .nuxt need package.json; target needs Cargo.toml or
 * pom.xml; .gradle a Gradle build; venv and .venv are always linked.  */
static bool parent_wants(const char *parent, const char *heavy, size_t length)
{
	static const char *const node[] = { "package.json", NULL };
	static const char *const build[] = { "Cargo.toml", "pom.xml", NULL };
	static const char *const gradle[] = { "build.gradle", "build.gradle.kts", "settings.gradle",
					      "settings.gradle.kts", "gradlew", NULL };
	const char *const *markers;
	char path[PATH_MAX];
	struct stat statl;

	if ((length == 12 && strncmp(heavy, "node_modules", 12) == 0)
	    || (length == 5 && (strncmp(heavy, ".next", 5) == 0 || strncmp(heavy, ".nuxt", 5) == 0)))
		markers = node;
	else if (length == 6 && strncmp(heavy, "target", 6) == 0)
		markers = build;
	else if (length == 7 && strncmp(heavy, ".gradle", 7) == 0)
		markers = gradle;
	else
		return true;

	for (; *markers != NULL; markers++) {
		int status = snprintf(path, PATH_MAX, "%s/%s", parent, *markers);
		if (status > 0 && status < PATH_MAX && stat(path, &statl) == 0)
			return true;
	}
	return false;
}

/* Heavy folders of any other folder of the phone's storage:
 * /sdcard/<dir>/<heavy>[/...] is bound to $CODENEST_SHADOW/ext/<dir>/<heavy>,
 * with the same rules as for CodeNest projects (first heavy component only;
 * Android/ is left alone).  */
static void storage_autobind(Tracee *tracee, const char *path)
{
	char guest[PATH_MAX];
	char host[PATH_MAX];
	char placeholder[PATH_MAX];
	const char *relative, *component, *end;
	size_t parent_length, heavy_length;
	int status;

	if (!config.storage_enabled
	    || strncmp(path, config.storage_guest, config.storage_guest_length) != 0
	    || path[config.storage_guest_length] != '/')
		return;

	relative = path + config.storage_guest_length + 1;
	if (relative[0] == '.' || strncmp(relative, "Android/", 8) == 0 || !is_simple(path))
		return; /* hidden top-level folders and app data stay as they are */

	/* The first heavy component, below at least one folder.  */
	component = relative;
	while (true) {
		end = strchr(component, '/');
		heavy_length = end != NULL ? (size_t) (end - component) : strlen(component);
		if (component != relative && heavy_length > 0 && is_heavy(component, heavy_length))
			break;
		if (end == NULL)
			return;
		component = end + 1;
	}
	parent_length = (size_t) (component - relative) - 1;

	status = snprintf(guest, PATH_MAX, "%s/%.*s", config.storage_guest,
			(int) (parent_length + 1 + heavy_length), relative);
	if (status < 0 || status >= PATH_MAX)
		return;
	status = snprintf(host, PATH_MAX, "%s/ext/%.*s", config.shadow,
			(int) (parent_length + 1 + heavy_length), relative);
	if (status < 0 || status >= PATH_MAX)
		return;

	/* Not linked yet: only below a folder of the phone's storage that is
	 * a project of the right kind (the checks are skipped once linked).  */
	{
		const Binding *binding = get_binding(tracee, GUEST, guest);
		if (binding == NULL || strcmp(binding->guest.path, guest) != 0) {
			status = snprintf(placeholder, PATH_MAX, "%s/%.*s", config.storage_host,
					(int) parent_length, relative);
			if (status < 0 || status >= PATH_MAX || !is_directory(placeholder)
			    || !parent_wants(placeholder, component, heavy_length))
				return;
		}
	}

	status = snprintf(placeholder, PATH_MAX, "%s/%.*s", config.storage_host,
			(int) (parent_length + 1 + heavy_length), relative);
	if (status < 0 || status >= PATH_MAX)
		return;

	bind_heavy(tracee, guest, placeholder, host);
}

void codenest_autobind(Tracee *tracee, const char *path)
{
	char guest[PATH_MAX];
	char host[PATH_MAX];
	const char *agent, *name, *rest, *end;
	size_t agent_length, folder_length, name_length, heavy_length;
	int status;

	if (!config.loaded)
		load_config();
	if (!config.enabled || tracee == NULL || tracee->fs == NULL)
		return;

	/* <guest_root>/[<agent>/]projects/<name>[/<heavy>[/...]]  */
	if (strncmp(path, config.guest_root, config.guest_root_length) != 0
	    || (path[config.guest_root_length] != '/' && path[config.guest_root_length] != '\0')) {
		storage_autobind(tracee, path);
		return;
	}
	if (path[config.guest_root_length] != '/')
		return;

	/* Shared projects: <guest_root>/projects/<name> (group "projects");
	 * older per-agent ones: <guest_root>/<agent>/projects/<name>.  */
	agent = path + config.guest_root_length + 1;
	if (strncmp(agent, "projects/", 9) == 0) {
		agent_length = 8;
		folder_length = 8;
		name = agent + 9;
	} else {
		end = strchr(agent, '/');
		if (end == NULL)
			return;
		agent_length = end - agent;
		if (!(   (agent_length == 6 && strncmp(agent, "claude", 6) == 0)
		      || (agent_length == 11 && strncmp(agent, "antigravity", 11) == 0)))
			return;
		if (strncmp(end, "/projects/", 10) != 0)
			return;
		folder_length = agent_length + 9;
		name = end + 10;
	}
	end = strchr(name, '/');
	name_length = end != NULL ? (size_t) (end - name) : strlen(name);
	if (name_length == 0 || name[0] == '.' || !is_simple(path))
		return;

	status = snprintf(guest, PATH_MAX, "%s/%.*s/%.*s", config.guest_root,
			(int) folder_length, agent, (int) name_length, name);
	if (status < 0 || status >= PATH_MAX)
		return;

	/* Whole project kept in root?  This also follows "codenest move":
	 * a project moved to root drops its heavy-folder bindings, one moved
	 * back to the phone drops its root binding.  */
	status = snprintf(host, PATH_MAX, "%s/%.*s/%.*s", config.root_projects,
			(int) agent_length, agent, (int) name_length, name);
	if (status < 0 || status >= PATH_MAX)
		return;
	{
		Binding *binding = get_binding(tracee, GUEST, guest);
		bool exact = binding != NULL && strcmp(binding->guest.path, guest) == 0;

		if (project_in_root(host)) {
			if (exact && strcmp(binding->host.path, host) == 0)
				return;
			if (exact)
				free_binding(tracee, binding);
			drop_heavy_bindings(tracee, guest);
			ensure_binding(tracee, host, guest);
			return;
		}

		if (exact && strncmp(binding->host.path, config.root_projects,
				strlen(config.root_projects)) == 0) {
			VERBOSE(tracee, 1, "codenest: %s left root", guest);
			free_binding(tracee, binding);
		}
	}

	/* A heavy folder of a phone project?  */
	if (end == NULL)
		return;
	rest = end + 1;
	end = strchr(rest, '/');
	heavy_length = end != NULL ? (size_t) (end - rest) : strlen(rest);
	if (heavy_length == 0 || !is_heavy(rest, heavy_length))
		return;

	/* Only for projects that exist in the phone's storage.  */
	status = snprintf(host, PATH_MAX, "%s/%.*s/%.*s", config.phone_root,
			(int) folder_length, agent, (int) name_length, name);
	if (status < 0 || status >= PATH_MAX || !is_directory(host))
		return;

	{
		char placeholder[PATH_MAX];
		status = snprintf(placeholder, PATH_MAX, "%s/%.*s/%.*s/%.*s", config.phone_root,
				(int) folder_length, agent, (int) name_length, name,
				(int) heavy_length, rest);
		if (status < 0 || status >= PATH_MAX)
			return;
		status = snprintf(guest, PATH_MAX, "%s/%.*s/%.*s/%.*s", config.guest_root,
				(int) folder_length, agent, (int) name_length, name,
				(int) heavy_length, rest);
		if (status < 0 || status >= PATH_MAX)
			return;
		status = snprintf(host, PATH_MAX, "%s/%.*s/%.*s/%.*s", config.shadow,
				(int) agent_length, agent, (int) name_length, name,
				(int) heavy_length, rest);
		if (status < 0 || status >= PATH_MAX)
			return;
		bind_heavy(tracee, guest, placeholder, host);
	}
}

