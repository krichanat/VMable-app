/*
 * The files that a sandboxed program may use, as links. This takes the place of document-portal-fuse.c in xdg-desktop-portal's
 * xdg-document-portal (LGPL-2.1-or-later, like this file): that one is a file system, which takes FUSE, and no Android app has it.
 *
 * $XDG_RUNTIME_DIR/doc is an ordinary directory here:
 *   doc/ID/NAME              what the host sees
 *   doc/by-app/APP/ID/NAME   what the program APP sees: Flatpak puts this directory into its sandbox
 *   doc/by-app/APP/.folders/ID   the same again for folders, so that vmrun can tell the program where in its sandbox it is in one
 * NAME leads to "/././path/of/the/file". That "/././" makes vmrun show the file itself in a sandbox, although its place cannot be seen from
 * there, and turn the replacing or deleting of NAME into that of the file. Outside of a sandbox it is a link like any other.
 *
 * What the file system enforces and this does not: a document that was given for reading only can also be written.
 */
#include "config.h"

#include <errno.h>
#include <sys/stat.h>
#include <unistd.h>

#include "document-portal-fuse.h"
#include "document-store.h"
#include "../vmrun/box.h"

static char *mountpoint;
static char *by_app;

/* Links are deleted here and never followed: what they lead to is the user's. */
static void
clear (const char *dir)
{
  g_autoptr(GDir) d = g_dir_open (dir, 0, NULL);
  const char *name;

  while (d && (name = g_dir_read_name (d)))
    {
      g_autofree char *at = g_build_filename (dir, name, NULL);
      unlink (at);
    }
  rmdir (dir);
}

/* A document was made, given to a program (or to the host: NULL), taken from it, or deleted. */
void
xdp_fuse_invalidate_doc_app (const char *doc_id, const char *opt_app_id)
{
  g_autoptr(PermissionDbEntry) entry = xdp_lookup_doc (doc_id);
  g_autofree char *dir = opt_app_id ? g_build_filename (by_app, opt_app_id, doc_id, NULL) : g_build_filename (mountpoint, doc_id, NULL);
  g_autofree char *folders = g_build_filename (by_app, opt_app_id ?: "", BOX_FOLDERS, NULL);
  g_autofree char *folder = g_build_filename (folders, doc_id, NULL);

  if (entry && (!opt_app_id || document_entry_has_permissions_by_app_id (entry, opt_app_id, DOCUMENT_PERMISSION_FLAGS_READ)))
    {
      g_autofree char *name = document_entry_dup_basename (entry);
      g_autofree char *at = g_build_filename (dir, name, NULL);
      g_autofree char *to = g_strconcat ("/./.", document_entry_get_path (entry), NULL);

      if (g_mkdir_with_parents (dir, 0700) || (symlink (to, at) && errno != EEXIST))
        g_warning ("%s: %s", at, g_strerror (errno));
      if (opt_app_id && document_entry_get_flags (entry) & DOCUMENT_ENTRY_FLAG_DIRECTORY && !g_mkdir_with_parents (folders, 0700))
        symlink (to, folder);
    }
  else
    {
      unlink (folder);
      clear (dir);
    }
}

/* Brings what is left in dir from last time in line with the database. */
static void
look_through (const char *dir, const char *opt_app_id)
{
  g_autoptr(GDir) d = g_dir_open (dir, 0, NULL);
  const char *name;

  while (d && (name = g_dir_read_name (d)))
    if (opt_app_id || strcmp (name, "by-app"))
      xdp_fuse_invalidate_doc_app (name, opt_app_id);
}

gboolean
xdp_fuse_init (GError **error)
{
  g_auto(GStrv) docs = xdp_list_docs ();
  g_autoptr(GDir) apps = NULL;
  const char *app;

  mountpoint = g_build_filename (g_get_user_runtime_dir (), "doc", NULL);
  by_app = g_build_filename (mountpoint, "by-app", NULL);
  if (g_mkdir_with_parents (by_app, 0700))
    {
      g_set_error (error, G_IO_ERROR, g_io_error_from_errno (errno), "%s: %s", by_app, g_strerror (errno));
      return FALSE;
    }

  look_through (mountpoint, NULL);
  apps = g_dir_open (by_app, 0, NULL);
  while (apps && (app = g_dir_read_name (apps)))
    {
      g_autofree char *dir = g_build_filename (by_app, app, NULL);
      look_through (dir, app);
    }

  for (int i = 0; docs[i]; i++)
    {
      g_autoptr(PermissionDbEntry) entry = xdp_lookup_doc (docs[i]);
      g_autofree const char **its_apps = permission_db_entry_list_apps (entry);

      xdp_fuse_invalidate_doc_app (docs[i], NULL);
      for (int k = 0; its_apps[k]; k++)
        xdp_fuse_invalidate_doc_app (docs[i], its_apps[k]);
    }
  return TRUE;
}

const char *
xdp_fuse_get_mountpoint (void)
{
  return mountpoint;
}

/* Never asked: a document's file is the file itself, so nobody can come with one of "our" file system. */
char *
xdp_fuse_lookup_id_for_inode (ino_t inode, gboolean directory, char **real_path_out)
{
  return NULL;
}

void
xdp_fuse_exit (void)
{
}
