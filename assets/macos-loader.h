/* SPDX-License-Identifier: MIT */
/* Keep a self-contained Emacs from overriding Apple's image codecs with
   incompatible Homebrew libraries. Re-exec before initializing the GUI:
   merely unsetting variables would leave the old libraries mapped. */
#ifndef EMACS_MAC_BUILD_LOADER_H
#define EMACS_MAC_BUILD_LOADER_H

#include <crt_externs.h>
#include <mach-o/dyld.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int
macos_loader_search_override_p (const char *entry)
{
  static const char *const names[] = {
    "DYLD_LIBRARY_PATH=",
    "DYLD_FRAMEWORK_PATH=",
    "DYLD_FALLBACK_LIBRARY_PATH=",
    "DYLD_FALLBACK_FRAMEWORK_PATH=",
    "DYLD_VERSIONED_LIBRARY_PATH=",
    "DYLD_VERSIONED_FRAMEWORK_PATH="
  };
  for (size_t i = 0; i < sizeof names / sizeof names[0]; i++)
    if (strncmp (entry, names[i], strlen (names[i])) == 0)
      return 1;
  return 0;
}

static void
macos_clean_loader_environment (char **argv)
{
  char **environment = *_NSGetEnviron ();
  size_t count = 0;
  int overridden = 0;
  for (; environment[count]; count++)
    if (macos_loader_search_override_p (environment[count]))
      overridden = 1;
  if (!overridden)
    return;

  char **clean = calloc (count + 1, sizeof *clean);
  if (!clean)
    {
      perror ("Emacs: allocating startup environment");
      exit (127);
    }
  size_t next = 0;
  for (size_t i = 0; i < count; i++)
    if (!macos_loader_search_override_p (environment[i]))
      clean[next++] = environment[i];

  uint32_t size = 0;
  _NSGetExecutablePath (NULL, &size);
  char *executable = malloc (size);
  if (!executable || _NSGetExecutablePath (executable, &size) != 0)
    {
      fputs ("Emacs: cannot resolve executable for clean startup\n", stderr);
      exit (127);
    }
  execve (executable, argv, clean);
  perror ("Emacs: restarting without loader overrides");
  exit (127);
}

#endif
